package api

import (
	"context"
	"errors"
	"net/http"
	"strings"
	"time"

	"dsh/accountservice/internal/netutil"
	"dsh/accountservice/internal/store"
)

const (
	appleIssuer  = "https://appleid.apple.com"
	trialSeconds = 7 * 86400
)

type authedRequest struct {
	User    store.User
	Session store.Session
}

type publicUser struct {
	ID              string  `json:"id"`
	AppAccountToken string  `json:"appAccountToken"`
	Email           *string `json:"email"`
	EmailIsPrivate  bool    `json:"emailIsPrivate"`
	DisplayName     *string `json:"displayName"`
	CreatedAt       int64   `json:"createdAt"`
}

type publicIdentity struct {
	Provider  string `json:"provider"`
	CreatedAt int64  `json:"createdAt"`
}

type publicEntitlement struct {
	Tier        string `json:"tier"`
	Source      string `json:"source"`
	TrialEndsAt *int64 `json:"trialEndsAt"`
	ExpiresAt   *int64 `json:"expiresAt"`
}

type vaultStamp struct {
	UpdatedAt int64 `json:"updatedAt"`
}

type profileResponse struct {
	User         publicUser        `json:"user"`
	Entitlement  publicEntitlement `json:"entitlement"`
	PairingVault *vaultStamp       `json:"pairingVault"`
}

type bootstrapResponse struct {
	SessionToken string            `json:"sessionToken"`
	ExpiresAt    int64             `json:"expiresAt"`
	User         publicUser        `json:"user"`
	Entitlement  publicEntitlement `json:"entitlement"`
	PairingVault *vaultStamp       `json:"pairingVault"`
	Identities   []publicIdentity  `json:"identities"`
}

func (s *Server) verifyAppleBody(ctx context.Context, body map[string]any) (string, map[string]any, error) {
	idToken, hasToken := fieldString(body, "identityToken")
	nonce, hasNonce := fieldString(body, "nonce")
	if !hasToken || !hasNonce || nonce == "" {
		return "", nil, apiError(http.StatusBadRequest, "invalid_request")
	}
	claims, err := s.verifyAppleIdentityToken(ctx, idToken, nonce)
	if err != nil {
		return "", nil, err
	}
	sub, hasSub := fieldString(claims, "sub")
	if !hasSub || sub == "" {
		return "", nil, apiError(http.StatusUnauthorized, "unauthorized")
	}
	return sub, claims, nil
}

func (s *Server) verifyGithubBody(ctx context.Context, body map[string]any) (githubProfile, error) {
	if s.github == nil {
		return githubProfile{}, apiError(http.StatusServiceUnavailable, "not_configured")
	}
	code, _ := fieldString(body, "code")
	redirectURI, _ := fieldString(body, "redirectUri")
	code, redirectURI = strings.TrimSpace(code), strings.TrimSpace(redirectURI)
	if code == "" || redirectURI == "" {
		return githubProfile{}, apiError(http.StatusBadRequest, "invalid_request")
	}
	codeVerifier, err := githubCodeVerifier(body)
	if err != nil {
		return githubProfile{}, err
	}
	return s.github.profileFromCode(ctx, code, redirectURI, codeVerifier)
}

func (s *Server) signInWithApple(ctx context.Context, body map[string]any) (bootstrapResponse, error) {
	sub, claims, err := s.verifyAppleBody(ctx, body)
	if err != nil {
		return bootstrapResponse{}, err
	}
	email := optionalString(claims["email"])
	return s.completeSignIn(ctx, "apple", sub, email, false, store.NewUser{
		Email:          email,
		EmailIsPrivate: applePrivateEmail(claims["is_private_email"]),
	})
}

func (s *Server) signInWithGithub(ctx context.Context, body map[string]any) (bootstrapResponse, error) {
	profile, err := s.verifyGithubBody(ctx, body)
	if err != nil {
		return bootstrapResponse{}, err
	}
	name := profile.Name
	if name == nil {
		name = &profile.Login
	}
	return s.completeSignIn(ctx, "github", profile.Subject, profile.Email, true, store.NewUser{
		Email:       profile.Email,
		DisplayName: name,
	})
}

func (s *Server) completeSignIn(ctx context.Context, provider, sub string, email *string, checkEmailConflict bool, newUser store.NewUser) (bootstrapResponse, error) {
	u, found, err := s.store.FindUserByIdentity(ctx, provider, sub)
	if err != nil {
		return bootstrapResponse{}, err
	}
	if found {
		if u, err = s.store.TouchUser(ctx, u, email); err != nil {
			return bootstrapResponse{}, err
		}
	} else {
		if checkEmailConflict && email != nil {
			if _, owned, err := s.store.FindUserByEmail(ctx, *email); err != nil {
				return bootstrapResponse{}, err
			} else if owned {
				return bootstrapResponse{}, apiError(http.StatusConflict, "link_required")
			}
		}
		if u, err = s.store.InsertUser(ctx, newUser); err != nil {
			return bootstrapResponse{}, err
		}
		if err := s.store.SaveIdentity(ctx, provider, sub, u.ID); err != nil {
			return bootstrapResponse{}, err
		}
	}
	if u.Suspended == 1 {
		return bootstrapResponse{}, apiError(http.StatusForbidden, "suspended")
	}
	return s.startSession(ctx, u)
}

func (s *Server) startSession(ctx context.Context, u store.User) (bootstrapResponse, error) {
	token, expiresAt, err := s.store.CreateSession(ctx, u.ID)
	if err != nil {
		return bootstrapResponse{}, err
	}
	profile, err := s.meResponse(ctx, u.ID)
	if err != nil {
		return bootstrapResponse{}, err
	}
	ids, err := s.identitiesFor(ctx, u.ID)
	if err != nil {
		return bootstrapResponse{}, err
	}
	return bootstrapResponse{
		SessionToken: token, ExpiresAt: expiresAt,
		User: profile.User, Entitlement: profile.Entitlement, PairingVault: profile.PairingVault, Identities: ids,
	}, nil
}

func (s *Server) linkIdentity(ctx context.Context, userID string, body map[string]any) error {
	provider := asProvider(body["provider"])
	if provider == "" {
		return apiError(http.StatusBadRequest, "invalid_request")
	}
	var subject string
	var err error
	if provider == "apple" {
		subject, _, err = s.verifyAppleBody(ctx, body)
	} else {
		var p githubProfile
		p, err = s.verifyGithubBody(ctx, body)
		subject = p.Subject
	}
	if err != nil {
		return err
	}
	err = s.store.LinkIdentity(ctx, provider, subject, userID)
	switch {
	case errors.Is(err, store.ErrIdentityTaken):
		return apiError(http.StatusConflict, "identity_taken")
	case errors.Is(err, store.ErrProviderAlreadyLinked):
		return apiError(http.StatusConflict, "provider_already_linked")
	default:
		return err
	}
}

func (s *Server) unlinkIdentity(ctx context.Context, userID, providerRaw string) error {
	provider := asProvider(providerRaw)
	if provider == "" {
		return apiError(http.StatusBadRequest, "invalid_request")
	}
	err := s.store.UnlinkIdentity(ctx, userID, provider)
	switch {
	case errors.Is(err, store.ErrIdentityNotFound):
		return apiError(http.StatusNotFound, "not_found")
	case errors.Is(err, store.ErrLastIdentity):
		return apiError(http.StatusConflict, "last_identity")
	default:
		return err
	}
}

func (s *Server) requireSession(ctx context.Context, r *http.Request) (authedRequest, error) {
	token := bearerToken(r)
	if token == "" {
		return authedRequest{}, apiError(http.StatusUnauthorized, "unauthorized")
	}
	sess, found, err := s.store.FindSessionByToken(ctx, token)
	if err != nil {
		return authedRequest{}, err
	}
	now := time.Now().Unix()
	if !found || sess.RevokedAt != nil || sess.ExpiresAt <= now {
		return authedRequest{}, apiError(http.StatusUnauthorized, "unauthorized")
	}
	u, hasUser, err := s.store.FindUserByID(ctx, sess.UserID)
	if err != nil {
		return authedRequest{}, err
	}
	if !hasUser || u.DeletedAt != nil {
		return authedRequest{}, apiError(http.StatusUnauthorized, "unauthorized")
	}
	if u.Suspended == 1 {
		return authedRequest{}, apiError(http.StatusForbidden, "suspended")
	}
	if now-sess.LastSeenAt > store.SessionSlidingThreshold {
		expiresAt := now + store.SessionTTL
		if err := s.store.TouchSessionWindow(ctx, sess.TokenHash, u.ID, now, expiresAt); err != nil {
			return authedRequest{}, err
		}
		sess.LastSeenAt, sess.ExpiresAt = now, expiresAt
	}
	return authedRequest{User: u, Session: sess}, nil
}

func (s *Server) meResponse(ctx context.Context, userID string) (profileResponse, error) {
	u, found, err := s.store.FindUserByID(ctx, userID)
	if err != nil {
		return profileResponse{}, err
	}
	if !found || u.DeletedAt != nil {
		return profileResponse{}, apiError(http.StatusUnauthorized, "unauthorized")
	}
	ent, hasEnt, err := s.store.LoadEntitlement(ctx, userID)
	if err != nil {
		return profileResponse{}, err
	}
	stamp, err := s.store.PairingVaultStamp(ctx, userID)
	if err != nil {
		return profileResponse{}, err
	}
	var pv *vaultStamp
	if stamp != nil {
		pv = &vaultStamp{UpdatedAt: *stamp}
	}
	return profileResponse{
		User:         publicUser{ID: u.ID, AppAccountToken: u.AppAccountToken, Email: u.Email, EmailIsPrivate: u.EmailIsPrivate == 1, DisplayName: u.DisplayName, CreatedAt: u.CreatedAt},
		Entitlement:  publicEntitlementFrom(ent, hasEnt),
		PairingVault: pv,
	}, nil
}

func (s *Server) identitiesFor(ctx context.Context, userID string) ([]publicIdentity, error) {
	rows, err := s.store.ListIdentities(ctx, userID)
	if err != nil {
		return nil, err
	}
	out := make([]publicIdentity, 0, len(rows))
	for _, r := range rows {
		out = append(out, publicIdentity{Provider: r.Provider, CreatedAt: r.CreatedAt})
	}
	return out, nil
}

func publicEntitlementFrom(row store.Entitlement, found bool) publicEntitlement {
	if !found {
		return publicEntitlement{Tier: "free", Source: "none"}
	}
	var trialEndsAt *int64
	if row.TrialConsumedAt != nil {
		if end := *row.TrialConsumedAt + trialSeconds; end > time.Now().Unix() {
			trialEndsAt = &end
		}
	}
	return publicEntitlement{Tier: store.NormalizeTier(row.Tier), Source: row.Source, TrialEndsAt: trialEndsAt, ExpiresAt: row.ExpiresAt}
}

func bearerToken(r *http.Request) string { return netutil.BearerToken(r.Header.Get("authorization")) }
func sha256Hex(v string) string          { return netutil.SHA256Hex(v) }

func asProvider(v any) string {
	if s, ok := v.(string); ok && (s == "apple" || s == "github") {
		return s
	}
	return ""
}

func applePrivateEmail(v any) bool {
	switch t := v.(type) {
	case bool:
		return t
	case string:
		return t == "true"
	default:
		return false
	}
}
