package api

import (
	"bytes"
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"io"
	"math/big"
	"net/http"
	"net/http/httptest"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/obs"
	"dsh/accountservice/internal/store"
)

const (
	testBundleID      = "test.whale.app"
	testMigrationsDir = "../../../migrations"
	testRedirectURI   = "https://account.example.test/v1/auth/github/callback"
	testAssertionKid  = "account-assertion-test"
	testServiceOrigin = "https://account.example.test"
)

type harness struct {
	t            *testing.T
	cfg          *config.Config
	store        *store.Store
	app          *Server
	server       *httptest.Server
	apple        *appleFixture
	github       *githubFixture
	applied      []string
	databasePath string
}

func newHarness(t *testing.T, mutate func(*config.Config)) *harness {
	t.Helper()
	apple, github := newAppleFixture(t), newGithubFixture(t)
	cfg := &config.Config{
		DatabasePath: ":memory:", AppleBundleID: testBundleID, Port: 0, Host: "127.0.0.1",
		AppleJWKSURL: apple.jwksURL(), GithubTokenURL: github.tokenURL(), GithubUserURL: github.userURL(), GithubEmailsURL: github.emailsURL(),
		AllowAppStoreSandbox: true,
		Github:               &config.Github{ClientID: "test-client-id", ClientSecret: "test-client-secret"},
	}
	if mutate != nil {
		mutate(cfg)
	}
	st, err := store.Open(cfg.DatabasePath)
	if err != nil {
		t.Fatalf("open db: %v", err)
	}
	applied, err := store.Migrate(context.Background(), st.DB(), testMigrationsDir)
	if err != nil {
		_ = st.Close()
		t.Fatalf("migrate: %v", err)
	}
	handler := New(cfg, st, obs.New(io.Discard, io.Discard))
	h := &harness{
		t: t, cfg: cfg, store: st, app: handler, server: httptest.NewServer(handler),
		apple: apple, github: github, applied: applied, databasePath: cfg.DatabasePath,
	}
	t.Cleanup(func() { h.server.Close(); _ = st.Close() })
	return h
}

type callOptions struct {
	token     string
	authorize *string
	json      any
	raw       *string
	headers   map[string]string
}

type callResult struct {
	status int
	header http.Header
	raw    []byte
	body   map[string]any
}

func (h *harness) call(method, path string, opts callOptions) callResult {
	h.t.Helper()
	var body io.Reader
	ct := ""
	switch {
	case opts.json != nil:
		payload, err := json.Marshal(opts.json)
		if err != nil {
			h.t.Fatalf("marshal body: %v", err)
		}
		body, ct = bytes.NewReader(payload), "application/json"
	case opts.raw != nil:
		body, ct = strings.NewReader(*opts.raw), "application/json"
	}
	req, err := http.NewRequest(method, h.server.URL+path, body)
	if err != nil {
		h.t.Fatalf("new request: %v", err)
	}
	if ct != "" {
		req.Header.Set("content-type", ct)
	}
	for k, v := range opts.headers {
		req.Header.Set(k, v)
	}
	if opts.authorize != nil {
		req.Header.Set("authorization", *opts.authorize)
	} else if opts.token != "" {
		req.Header.Set("authorization", "Bearer "+opts.token)
	}
	resp, err := h.server.Client().Do(req)
	if err != nil {
		h.t.Fatalf("do %s %s: %v", method, path, err)
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err != nil {
		h.t.Fatalf("read response: %v", err)
	}
	res := callResult{status: resp.StatusCode, header: resp.Header, raw: raw, body: map[string]any{}}
	if len(raw) > 0 {
		var decoded map[string]any
		if json.Unmarshal(raw, &decoded) == nil {
			res.body = decoded
		}
	}
	return res
}

func (h *harness) expectStatus(res callResult, want int, label string) {
	h.t.Helper()
	if res.status != want {
		h.t.Fatalf("%s: status=%d want=%d body=%s", label, res.status, want, string(res.raw))
	}
}

func (h *harness) expectError(res callResult, wantStatus int, wantCode, label string) {
	h.t.Helper()
	h.expectStatus(res, wantStatus, label)
	if code, _ := res.body["error"].(string); code != wantCode {
		h.t.Fatalf("%s: error=%q want=%q body=%s", label, code, wantCode, string(res.raw))
	}
}

func (h *harness) signInApple(sub string, overrides map[string]any) callResult {
	h.t.Helper()
	nonce := "nonce-" + sub
	claims := appleClaims(map[string]any{"sub": sub, "nonce": nonce})
	for k, v := range overrides {
		claims[k] = v
	}
	return h.call(http.MethodPost, "/v1/auth/apple", callOptions{json: map[string]any{
		"identityToken": h.apple.sign(h.t, claims, nil), "nonce": nonce,
	}})
}

func (h *harness) signedInUser(sub string) (string, map[string]any) {
	h.t.Helper()
	res := h.signInApple(sub, map[string]any{"email": sub + "@example.test"})
	h.expectStatus(res, http.StatusOK, "Apple signIn "+sub)
	tok, _ := res.body["sessionToken"].(string)
	user, _ := res.body["user"].(map[string]any)
	if tok == "" || user == nil {
		h.t.Fatalf("missing sessionToken/user: %s", string(res.raw))
	}
	return tok, user
}

func (h *harness) execSQL(query string, args ...any) {
	h.t.Helper()
	if _, err := h.store.DB().Exec(query, args...); err != nil {
		h.t.Fatalf("exec %q: %v", query, err)
	}
}

func (h *harness) check(cond bool, format string, args ...any) {
	h.t.Helper()
	if !cond {
		h.t.Fatalf(format, args...)
	}
}

func (h *harness) must(err error, label string) {
	h.t.Helper()
	if err != nil {
		h.t.Fatalf("%s: %v", label, err)
	}
}

func (h *harness) wantRows(want int, query string, args ...any) {
	h.t.Helper()
	if got := countRows(h.t, h.store, query, args...); got != want {
		h.t.Fatalf("query %q: count=%d want=%d", query, got, want)
	}
}

func countRows(t *testing.T, st *store.Store, query string, args ...any) int {
	t.Helper()
	var n int
	if err := st.DB().QueryRow(query, args...).Scan(&n); err != nil {
		t.Fatalf("count %q: %v", query, err)
	}
	return n
}

func keysOf(body map[string]any) []string {
	out := make([]string, 0, len(body))
	for k := range body {
		out = append(out, k)
	}
	sort.Strings(out)
	return out
}

func userIDOf(t *testing.T, body map[string]any) string {
	t.Helper()
	u, _ := body["user"].(map[string]any)
	id, _ := u["id"].(string)
	if id == "" {
		t.Fatalf("missing user.id: %v", body)
	}
	return id
}

func writeTestJSON(w http.ResponseWriter, body any) { writeTestJSONStatus(w, http.StatusOK, body) }
func writeTestJSONStatus(w http.ResponseWriter, status int, body any) {
	payload, err := json.Marshal(body)
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write(payload)
}

type appleFixture struct {
	key    *rsa.PrivateKey
	kid    string
	server *httptest.Server
	mu     sync.Mutex
	hits   int
}

var (
	sharedAppleRSAOnce sync.Once
	sharedAppleRSAKey  *rsa.PrivateKey
	sharedAppleRSAErr  error
)

func cachedAppleRSAKey(t *testing.T) *rsa.PrivateKey {
	t.Helper()
	sharedAppleRSAOnce.Do(func() { sharedAppleRSAKey, sharedAppleRSAErr = rsa.GenerateKey(rand.Reader, 2048) })
	if sharedAppleRSAErr != nil {
		t.Fatalf("gen RSA key: %v", sharedAppleRSAErr)
	}
	return sharedAppleRSAKey
}

func newAppleFixture(t *testing.T) *appleFixture {
	t.Helper()
	key := cachedAppleRSAKey(t)
	f := &appleFixture{key: key, kid: "test-key"}
	mux := http.NewServeMux()
	mux.HandleFunc("/auth/keys", func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		f.hits++
		kid := f.kid
		f.mu.Unlock()
		writeTestJSON(w, map[string]any{"keys": []any{map[string]any{
			"kty": "RSA", "alg": "RS256", "use": "sig", "kid": kid,
			"n": base64.RawURLEncoding.EncodeToString(key.N.Bytes()),
			"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(key.E)).Bytes()),
		}}})
	})
	f.server = httptest.NewServer(mux)
	t.Cleanup(f.server.Close)
	return f
}

func (f *appleFixture) jwksURL() string { return f.server.URL + "/auth/keys" }

func (f *appleFixture) sign(t *testing.T, claims, header map[string]any) string {
	t.Helper()
	f.mu.Lock()
	kid := f.kid
	f.mu.Unlock()
	hdr := map[string]any{"alg": "RS256", "kid": kid, "typ": "JWT"}
	for k, v := range header {
		hdr[k] = v
	}
	hb, err1 := json.Marshal(hdr)
	cb, err2 := json.Marshal(claims)
	if err1 != nil || err2 != nil {
		t.Fatalf("marshal JWT: %v / %v", err1, err2)
	}
	input := base64.RawURLEncoding.EncodeToString(hb) + "." + base64.RawURLEncoding.EncodeToString(cb)
	digest := sha256.Sum256([]byte(input))
	sig, err := rsa.SignPKCS1v15(rand.Reader, f.key, crypto.SHA256, digest[:])
	if err != nil {
		t.Fatalf("sign apple JWT: %v", err)
	}
	return input + "." + base64.RawURLEncoding.EncodeToString(sig)
}

func appleClaims(overrides map[string]any) map[string]any {
	now := time.Now().Unix()
	claims := map[string]any{
		"iss": "https://appleid.apple.com", "aud": testBundleID, "sub": "apple-sub-default",
		"iat": now, "exp": now + 3600, "email": "signer@example.test", "email_verified": "true", "is_private_email": "true",
	}
	for k, v := range overrides {
		if v == nil {
			delete(claims, k)
		} else {
			claims[k] = v
		}
	}
	return claims
}

type githubEmail struct {
	Email             string
	Primary, Verified bool
}
type githubPerson struct {
	ID          int64
	Login, Name string
	Emails      []githubEmail
}
type githubExchange struct {
	ClientID     string `json:"client_id"`
	ClientSecret string `json:"client_secret"`
	Code         string `json:"code"`
	RedirectURI  string `json:"redirect_uri"`
	CodeVerifier string `json:"code_verifier"`
}
type githubGrant struct {
	person      githubPerson
	redirectURI string
}
type githubFixture struct {
	server    *httptest.Server
	mu        sync.Mutex
	grants    map[string]githubGrant
	used      map[string]bool
	exchanges []githubExchange
}

func newGithubFixture(t *testing.T) *githubFixture {
	t.Helper()
	f := &githubFixture{grants: map[string]githubGrant{}, used: map[string]bool{}}
	personFor := func(auth string) (githubPerson, bool) {
		f.mu.Lock()
		defer f.mu.Unlock()
		g, ok := f.grants[strings.TrimPrefix(strings.TrimPrefix(auth, "Bearer "), "gho_")]
		return g.person, ok
	}
	mux := http.NewServeMux()
	mux.HandleFunc("/login/oauth/access_token", func(w http.ResponseWriter, r *http.Request) {
		var p githubExchange
		_ = json.NewDecoder(r.Body).Decode(&p)
		f.mu.Lock()
		f.exchanges = append(f.exchanges, p)
		g, ok := f.grants[p.Code]
		usable := ok && !f.used[p.Code] && g.redirectURI == p.RedirectURI
		if usable {
			f.used[p.Code] = true
		}
		f.mu.Unlock()
		if !usable {
			writeTestJSON(w, map[string]any{"error": "bad_verification_code"})
			return
		}
		writeTestJSON(w, map[string]any{"access_token": "gho_" + p.Code, "token_type": "bearer"})
	})
	mux.HandleFunc("/user/emails", func(w http.ResponseWriter, r *http.Request) {
		p, ok := personFor(r.Header.Get("authorization"))
		if !ok {
			writeTestJSONStatus(w, http.StatusUnauthorized, map[string]any{"message": "Bad credentials"})
			return
		}
		list := make([]map[string]any, 0, len(p.Emails))
		for _, e := range p.Emails {
			list = append(list, map[string]any{"email": e.Email, "primary": e.Primary, "verified": e.Verified, "visibility": "private"})
		}
		writeTestJSON(w, list)
	})
	mux.HandleFunc("/user", func(w http.ResponseWriter, r *http.Request) {
		p, ok := personFor(r.Header.Get("authorization"))
		if !ok {
			writeTestJSONStatus(w, http.StatusUnauthorized, map[string]any{"message": "Bad credentials"})
			return
		}
		rec := map[string]any{"id": p.ID, "login": p.Login, "name": nil, "email": nil}
		if p.Name != "" {
			rec["name"] = p.Name
		}
		writeTestJSON(w, rec)
	})
	f.server = httptest.NewServer(mux)
	t.Cleanup(f.server.Close)
	return f
}

func (f *githubFixture) tokenURL() string  { return f.server.URL + "/login/oauth/access_token" }
func (f *githubFixture) userURL() string   { return f.server.URL + "/user" }
func (f *githubFixture) emailsURL() string { return f.server.URL + "/user/emails" }
func (f *githubFixture) grant(code string, person githubPerson, redirectURI string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.grants[code] = githubGrant{person: person, redirectURI: redirectURI}
	delete(f.used, code)
}
func (f *githubFixture) lastExchange() (githubExchange, bool) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if len(f.exchanges) == 0 {
		return githubExchange{}, false
	}
	return f.exchanges[len(f.exchanges)-1], true
}

type assertionFixture struct {
	env     string
	public  publicJWK
	private *ecdsa.PrivateKey
}

func newAssertionKey(t *testing.T, kid string) *assertionFixture {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("gen P256: %v", err)
	}
	x, y, d := base64.RawURLEncoding.EncodeToString(key.X.Bytes()), base64.RawURLEncoding.EncodeToString(key.Y.Bytes()), base64.RawURLEncoding.EncodeToString(key.D.Bytes())
	payload, _ := json.Marshal(map[string]string{"kty": "EC", "crv": "P-256", "x": x, "y": y, "d": d, "kid": kid})
	return &assertionFixture{env: string(payload), public: publicJWK{Kty: "EC", Crv: "P-256", Kid: kid, X: x, Y: y}, private: key}
}

func verifyES256Token(t *testing.T, token string, pub *ecdsa.PublicKey) (map[string]any, map[string]any) {
	t.Helper()
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		t.Fatalf("token not 3 parts: %q", token)
	}
	hb, err1 := base64.RawURLEncoding.DecodeString(parts[0])
	cb, err2 := base64.RawURLEncoding.DecodeString(parts[1])
	sig, err3 := base64.RawURLEncoding.DecodeString(parts[2])
	if err1 != nil || err2 != nil || err3 != nil || len(sig) != 64 {
		t.Fatalf("decode ES256 token failed: %v %v %v len=%d", err1, err2, err3, len(sig))
	}
	digest := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if !ecdsa.Verify(pub, digest[:], new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
		t.Fatal("ES256 signature verification failed")
	}
	var hdr, claims map[string]any
	if json.Unmarshal(hb, &hdr) != nil || json.Unmarshal(cb, &claims) != nil {
		t.Fatal("unmarshal ES256 header/claims failed")
	}
	return hdr, claims
}

func verifyAssertion(t *testing.T, assertion string, jwk map[string]any) (map[string]any, map[string]any) {
	t.Helper()
	xs, _ := jwk["x"].(string)
	ys, _ := jwk["y"].(string)
	xb, err1 := base64.RawURLEncoding.DecodeString(xs)
	yb, err2 := base64.RawURLEncoding.DecodeString(ys)
	if err1 != nil || err2 != nil {
		t.Fatalf("decode JWKS x/y: %v %v", err1, err2)
	}
	return verifyES256Token(t, assertion, &ecdsa.PublicKey{Curve: elliptic.P256(), X: new(big.Int).SetBytes(xb), Y: new(big.Int).SetBytes(yb)})
}
