// Package api implements the accountservice HTTP surface.
package api

import (
	"context"
	"crypto/x509"
	"fmt"
	"net/http"
	"regexp"
	"strings"
	"sync"
	"time"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/netutil"
	"dsh/accountservice/internal/obs"
	"dsh/accountservice/internal/store"
)

var (
	unlinkPattern     = regexp.MustCompile("^/v1/auth/link/([a-z]+)$")
	defaultAppleRoots = sync.OnceValue(func() []*x509.Certificate { return appleTrustAnchors(pinnedAppleRoots) })

	errBadReq      = apiError(http.StatusBadRequest, "invalid_request")
	errInvalidJSON = apiError(http.StatusBadRequest, "invalid_json")
	errTooLarge    = apiError(http.StatusRequestEntityTooLarge, "payload_too_large")
	errMalformed   = apiError(http.StatusBadRequest, "malformed_jws")
	errUnauth      = apiError(http.StatusUnauthorized, "unauthorized")
	errNotCfg      = apiError(http.StatusServiceUnavailable, "not_configured")
)

const wellKnownJWKSPath = "/.well-known/jwks.json"

type Server struct {
	cfg                  *config.Config
	store                *store.Store
	log                  *obs.Logger
	apple                *jwksCache
	github               *githubClient
	limiter              *memoryRateLimiter
	appstoreRoots        []*x509.Certificate
	pushClient           *http.Client
	storeClient          *http.Client
	pushMu               sync.Mutex
	providerTokenCache   *providerToken
	fcmMu                sync.Mutex
	fcmTokenCache        *fcmTokenCache
	googlePlayMu         sync.Mutex
	googlePlayTokenCache *fcmTokenCache
	googlePlayJWKSMu     sync.Mutex
	googlePlayJWKS       *jwksCache
}

type providerToken struct {
	key, token string
	at         int64
}

func New(cfg *config.Config, st *store.Store, log *obs.Logger) *Server {
	client := &http.Client{Timeout: 10 * time.Second}
	srv := &Server{
		cfg: cfg, store: st, log: log,
		apple:         &jwksCache{url: cfg.AppleJWKSURL, client: client, ttl: jwksTTL, forceInterval: jwksForceInterval, now: time.Now},
		limiter:       newMemoryRateLimiter(time.Now),
		appstoreRoots: defaultAppleRoots(),
		pushClient:    &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{ForceAttemptHTTP2: true}},
		storeClient:   &http.Client{Timeout: 15 * time.Second},
	}
	if cfg.Github != nil {
		srv.github = &githubClient{
			clientID: cfg.Github.ClientID, clientSecret: cfg.Github.ClientSecret, client: client,
			tokenURL: cfg.GithubTokenURL, userURL: cfg.GithubUserURL, emailsURL: cfg.GithubEmailsURL,
		}
	}
	return srv
}

func (s *Server) fail(w http.ResponseWriter, err error) bool {
	if err == nil {
		return false
	}
	WriteError(w, s.log, err)
	return true
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	defer func() {
		if rec := recover(); rec != nil {
			s.log.Error("panic while serving request", "detail", fmt.Sprint(rec))
			WriteJSON(w, http.StatusInternalServerError, errorBody("internal"))
		}
	}()
	path, method := normalizePath(r.URL.Path), strings.ToUpper(r.Method)
	need := func(want string) bool {
		if method != want {
			methodNotAllowed(w)
			return false
		}
		return true
	}
	switch path {
	case "/healthz":
		if need(http.MethodGet) {
			WriteJSON(w, http.StatusOK, netutil.HealthResponse{OK: true, Rev: s.cfg.BuildRev})
		}
	case "/readyz":
		if need(http.MethodGet) {
			s.handleReadyz(w, r)
		}
	case jwksPath, wellKnownJWKSPath:
		if need(http.MethodGet) {
			if key, err := s.requireAssertionKey(); !s.fail(w, err) {
				WriteJSONWithHeaders(w, http.StatusOK, publicJWKS(key), map[string]string{"cache-control": "public, max-age=300"})
			}
		}
	case "/v1/auth/apple":
		if need(http.MethodPost) {
			s.handleSignIn(w, r, appleIPBucket(r), s.signInWithApple)
		}
	case "/v1/auth/github":
		if need(http.MethodPost) {
			if s.github == nil {
				WriteError(w, s.log, errNotCfg)
				return
			}
			s.handleSignIn(w, r, githubIPBucket(r), s.signInWithGithub)
		}
	case "/v1/auth/providers":
		if need(http.MethodGet) {
			WriteJSON(w, http.StatusOK, authProvidersResponse{Apple: s.cfg.AppleBundleID != "", Github: s.github != nil})
		}
	case "/v1/billing/appstore/notification":
		s.handleAppStoreNotification(w, r)
	case "/v1/billing/googleplay/notification":
		s.handleGooglePlayNotification(w, r)
	case internalRelayGrantPath:
		if need(http.MethodPost) {
			s.handleInternalRelayGrant(w, r)
		}
	default:
		switch {
		case path == "/admin" || strings.HasPrefix(path, "/admin/"):
			s.handleAdmin(w, r, path, method)
		case path == adminLookupPath:
			s.handleAdminUserLookup(w, r, method)
		case path == "/v1/push/devices" || strings.HasPrefix(path, "/v1/push/devices/") || path == "/v1/push/relay" || path == "/v1/push/status":
			s.handlePush(w, r, path, method)
		case strings.HasPrefix(path, "/v1/"):
			s.handleAuthed(w, r, path, method)
		default:
			WriteJSON(w, http.StatusNotFound, errorBody("not_found"))
		}
	}
}

func (s *Server) handleSignIn(w http.ResponseWriter, r *http.Request, bucket string, fn func(context.Context, map[string]any) (bootstrapResponse, error)) {
	if s.fail(w, s.enforceRateLimit(r.Context(), bucket, authPerIP, authWindowSeconds)) {
		return
	}
	body, err := ReadJSON(r)
	if s.fail(w, err) {
		return
	}
	if res, err := fn(r.Context(), body); !s.fail(w, err) {
		WriteJSON(w, http.StatusOK, res)
	}
}

func (s *Server) handleAuthed(w http.ResponseWriter, r *http.Request, path, method string) {
	ctx := r.Context()
	authed, err := s.requireSession(ctx, r)
	if s.fail(w, err) || s.fail(w, s.enforceRateLimit(ctx, tokenBucket(authed.Session.TokenHash), tokenPerToken, tokenWindowSeconds)) {
		return
	}
	if path == vaultsPath || strings.HasPrefix(path, vaultsPath+"/") {
		s.routePairingVaults(w, r, path, method, authed.User.ID)
		return
	}
	switch method + " " + path {
	case "GET /v1/me":
		s.handleMe(w, r, authed)
	case "POST /v1/billing/appstore/sync":
		s.handleAppStoreTransactionSync(w, r, authed)
	case "POST /v1/billing/googleplay/sync":
		s.handleGooglePlaySync(w, r, authed)
	case "POST /v1/auth/assertion":
		s.handleAssertion(w, r, authed)
	case "POST /v1/auth/signout":
		s.writeEmptyOrErr(w, s.store.RevokeSession(ctx, authed.Session.TokenHash))
	case "POST /v1/auth/link":
		body, err := ReadJSON(r)
		if err == nil {
			err = s.linkIdentity(ctx, authed.User.ID, body)
		}
		if !s.fail(w, err) {
			s.writeMeProfile(w, r, authed.User.ID)
		}
	case "DELETE /v1/account":
		s.writeEmptyOrErr(w, s.store.DeleteAccount(ctx, authed.User.ID))
	case "POST /v1/relay/grant":
		s.handleRelayGrant(w, r, authed)
	case "POST /v1/pairing/vault":
		s.uploadVault(w, r, authed.User.ID)
	case "GET /v1/pairing/vault":
		s.readVault(w, r, authed.User.ID)
	default:
		if method == http.MethodDelete {
			if m := unlinkPattern.FindStringSubmatch(path); m != nil {
				if !s.fail(w, s.unlinkIdentity(ctx, authed.User.ID, m[1])) {
					s.writeMeProfile(w, r, authed.User.ID)
				}
				return
			}
		}
		WriteJSON(w, http.StatusNotFound, errorBody("not_found"))
	}
}

func (s *Server) writeEmptyOrErr(w http.ResponseWriter, err error) {
	if !s.fail(w, err) {
		WriteEmpty(w)
	}
}

func (s *Server) writeMeProfile(w http.ResponseWriter, r *http.Request, userID string) {
	if profile, err := s.meResponse(r.Context(), userID); !s.fail(w, err) {
		WriteJSON(w, http.StatusOK, profile)
	}
}

type meEnvelope struct {
	profileResponse
	Identities []publicIdentity `json:"identities"`
}
type authProvidersResponse struct {
	Apple  bool `json:"apple"`
	Github bool `json:"github"`
}
type readyzResponse struct {
	OK bool `json:"ok"`
	DB bool `json:"db"`
}

func (s *Server) handleMe(w http.ResponseWriter, r *http.Request, authed authedRequest) {
	ctx := r.Context()
	ent, found, err := s.store.LoadEntitlement(ctx, authed.User.ID)
	if s.fail(w, err) {
		return
	}
	if needsAppStoreRefresh(ent, found, time.Now().Unix()) {
		s.syncEntitlementFromAppStore(ctx, authed.User.ID)
	}
	profile, err := s.meResponse(ctx, authed.User.ID)
	if s.fail(w, err) {
		return
	}
	if ids, err := s.identitiesFor(ctx, authed.User.ID); !s.fail(w, err) {
		WriteJSON(w, http.StatusOK, meEnvelope{profileResponse: profile, Identities: ids})
	}
}

func (s *Server) handleAssertion(w http.ResponseWriter, r *http.Request, authed authedRequest) {
	key, err := s.requireAssertionKey()
	if s.fail(w, err) {
		return
	}
	issuer, err := s.assertionIssuer(r)
	if s.fail(w, err) {
		return
	}
	if tok, exp, err := issueAssertion(key, issuer, authed.User.ID, authed.User.DisplayName, time.Now().Unix()); !s.fail(w, err) {
		WriteJSON(w, http.StatusOK, assertionResponse{Assertion: tok, ExpiresAt: exp})
	}
}

func (s *Server) handleReadyz(w http.ResponseWriter, r *http.Request) {
	if err := s.store.Ping(r.Context()); err != nil {
		s.log.Error("readiness check failed", "detail", err.Error())
		WriteJSON(w, http.StatusServiceUnavailable, readyzResponse{})
		return
	}
	WriteJSON(w, http.StatusOK, readyzResponse{OK: true, DB: true})
}

func methodNotAllowed(w http.ResponseWriter) {
	WriteJSON(w, http.StatusMethodNotAllowed, errorBody("method_not_allowed"))
}

func normalizePath(path string) string {
	if len(path) > 1 && strings.HasSuffix(path, "/") {
		path = strings.TrimRight(path, "/")
	}
	if path == "" {
		return "/"
	}
	return path
}
