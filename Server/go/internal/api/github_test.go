package api

import (
	"net/http"
	"strings"
	"testing"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/store"
)

func providersOf(t *testing.T, st *store.Store, userID string) []string {
	t.Helper()
	rows, err := st.DB().Query("SELECT provider FROM identities WHERE user_id = ? ORDER BY provider", userID)
	if err != nil {
		t.Fatalf("query identities: %v", err)
	}
	defer rows.Close()
	var out []string
	for rows.Next() {
		var p string
		if err := rows.Scan(&p); err != nil {
			t.Fatalf("scan identity: %v", err)
		}
		out = append(out, p)
	}
	return out
}

func githubSignIn(h *harness, code string) callResult {
	return h.call(http.MethodPost, "/v1/auth/github", callOptions{json: map[string]any{"code": code, "redirectUri": testRedirectURI}})
}

func linkGithub(h *harness, token, code string) callResult {
	return h.call(http.MethodPost, "/v1/auth/link", callOptions{token: token, json: map[string]any{"provider": "github", "code": code, "redirectUri": testRedirectURI}})
}

func TestGithubFirstLoginCreatesUser(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	h.github.grant("gh-code-first", githubPerson{ID: 4242, Login: "octocat", Name: "Mona", Emails: []githubEmail{{Email: "octocat@example.test", Primary: true, Verified: true}}}, testRedirectURI)
	res := githubSignIn(h, "gh-code-first")
	h.expectStatus(res, http.StatusOK, "github login")
	u := res.body["user"].(map[string]any)
	if strings.Join(keysOf(res.body), ",") != "entitlement,expiresAt,identities,pairingVault,sessionToken,user" ||
		u["email"] != "octocat@example.test" || u["emailIsPrivate"] != false || u["displayName"] != "Mona" {
		t.Fatalf("bad github login: %v", res.body)
	}
	h.wantRows(1, "SELECT count(*) FROM identities WHERE provider = 'github' AND subject = '4242' AND user_id = ?", userIDOf(t, res.body))
	ex, ok := h.github.lastExchange()
	if !ok || ex.RedirectURI != testRedirectURI || ex.ClientID != "test-client-id" {
		t.Fatalf("bad exchange: ok=%v %+v", ok, ex)
	}
}

func TestGithubPKCEVerifierIsForwardedAndValidated(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	verifier := "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~"
	h.github.grant("gh-code-pkce", githubPerson{ID: 4243, Login: "pkce", Name: "PKCE"}, testRedirectURI)
	res := h.call(http.MethodPost, "/v1/auth/github", callOptions{json: map[string]any{"code": "gh-code-pkce", "redirectUri": testRedirectURI, "code_verifier": verifier}})
	h.expectStatus(res, http.StatusOK, "pkce login")
	exchange, ok := h.github.lastExchange()
	if !ok || exchange.CodeVerifier != verifier {
		t.Fatalf("PKCE verifier not forwarded: %+v", exchange)
	}
	for _, bad := range []any{"short", strings.Repeat("a", 129), "invalid space value that is deliberately long enough to fail PKCE validation", 42.0} {
		res := h.call(http.MethodPost, "/v1/auth/github", callOptions{json: map[string]any{"code": "unused", "redirectUri": testRedirectURI, "code_verifier": bad}})
		h.expectError(res, http.StatusBadRequest, "invalid_request", "bad verifier")
	}
}

func TestGithubIdentityReuse(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	p := githubPerson{ID: 5151, Login: "mona", Name: "Mona", Emails: []githubEmail{{Email: "mona@example.test", Primary: true, Verified: true}}}
	h.github.grant("gh-code-a", p, testRedirectURI)
	first := githubSignIn(h, "gh-code-a")
	h.github.grant("gh-code-b", p, testRedirectURI)
	second := githubSignIn(h, "gh-code-b")
	h.expectStatus(first, http.StatusOK, "1st")
	h.expectStatus(second, http.StatusOK, "2nd")
	if userIDOf(t, first.body) != userIDOf(t, second.body) {
		t.Fatal("must reuse user")
	}
	h.wantRows(1, "SELECT count(*) FROM users")
	h.wantRows(1, "SELECT count(*) FROM identities")
}

func TestGithubVerifiedEmailConflictRequiresLink(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	h.expectStatus(h.signInApple("apple-owner", map[string]any{"email": "shared@example.test"}), http.StatusOK, "apple")
	h.github.grant("gh-code-shared", githubPerson{ID: 6161, Login: "twin", Name: "Twin", Emails: []githubEmail{{Email: "Shared@Example.test", Primary: true, Verified: true}}}, testRedirectURI)
	h.expectError(githubSignIn(h, "gh-code-shared"), http.StatusConflict, "link_required", "conflict")
	h.wantRows(1, "SELECT count(*) FROM users")
	h.wantRows(0, "SELECT count(*) FROM identities WHERE provider = 'github'")
}

func TestGithubUnverifiedEmailDoesNotDeduplicate(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	owner := h.signInApple("apple-owner-2", map[string]any{"email": "unverified@example.test"})
	h.expectStatus(owner, http.StatusOK, "apple")
	h.github.grant("gh-code-unverified", githubPerson{ID: 7171, Login: "newcomer", Emails: []githubEmail{{Email: "unverified@example.test", Primary: true, Verified: false}}}, testRedirectURI)
	res := githubSignIn(h, "gh-code-unverified")
	h.expectStatus(res, http.StatusOK, "github")
	u := res.body["user"].(map[string]any)
	if u["id"] == owner.body["user"].(map[string]any)["id"] || u["email"] != nil || u["displayName"] != "newcomer" {
		t.Fatalf("bad unverified signup: %v", u)
	}
	h.wantRows(2, "SELECT count(*) FROM users")
}

func TestGithubNotConfigured(t *testing.T) {
	t.Parallel()
	h := newHarness(t, func(cfg *config.Config) { cfg.Github = nil })
	h.expectError(githubSignIn(h, "any-code"), http.StatusServiceUnavailable, "not_configured", "no github")
	h.wantRows(0, "SELECT count(*) FROM users")
	h.expectStatus(h.signInApple("apple-still-works", map[string]any{"nonce": "nonce-apple-still-works"}), http.StatusOK, "apple ok")
}

func TestGithubRejectsReusedCode(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	h.github.grant("gh-code-once", githubPerson{ID: 8080, Login: "once", Name: "Once"}, testRedirectURI)
	h.expectStatus(githubSignIn(h, "gh-code-once"), http.StatusOK, "1st")
	h.expectError(githubSignIn(h, "gh-code-once"), http.StatusUnauthorized, "unauthorized", "replay")
	h.wantRows(1, "SELECT count(*) FROM users")
}

func TestLinkGithubKeepsAccountData(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	owner := h.signInApple("apple-link-owner", map[string]any{"email": "link-owner@example.test"})
	h.expectStatus(owner, http.StatusOK, "apple")
	tok, ownerID := owner.body["sessionToken"].(string), userIDOf(t, owner.body)

	h.github.grant("gh-code-link", githubPerson{ID: 8181, Login: "linked", Name: "Linked", Emails: []githubEmail{{Email: "linked@example.test", Primary: true, Verified: true}}}, testRedirectURI)
	linked := linkGithub(h, tok, "gh-code-link")
	h.expectStatus(linked, http.StatusOK, "link")
	u := linked.body["user"].(map[string]any)
	if strings.Join(keysOf(linked.body), ",") != "entitlement,pairingVault,user" || u["id"] != ownerID || u["email"] != "link-owner@example.test" ||
		strings.Join(providersOf(t, h.store, ownerID), ",") != "apple,github" {
		t.Fatalf("bad link result: %v", linked.body)
	}
	h.github.grant("gh-code-link-2", githubPerson{ID: 8181, Login: "linked", Name: "Linked"}, testRedirectURI)
	reused := githubSignIn(h, "gh-code-link-2")
	h.expectStatus(reused, http.StatusOK, "re-login via github")
	if userIDOf(t, reused.body) != ownerID {
		t.Fatal("must resolve to linked user")
	}
}

func TestLinkIdentityTaken(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	attackerTok, _ := h.signedInUser("apple-attacker")
	victimTok, victim := h.signedInUser("apple-victim")
	h.github.grant("gh-code-victim", githubPerson{ID: 9191, Login: "victim", Name: "Victim"}, testRedirectURI)
	h.expectStatus(linkGithub(h, victimTok, "gh-code-victim"), http.StatusOK, "victim link")
	h.github.grant("gh-code-steal", githubPerson{ID: 9191, Login: "victim", Name: "Victim"}, testRedirectURI)
	h.expectError(linkGithub(h, attackerTok, "gh-code-steal"), http.StatusConflict, "identity_taken", "steal")
	h.wantRows(1, "SELECT count(*) FROM identities WHERE subject = '9191' AND user_id = ?", victim["id"])
}

func TestLinkProviderAlreadyLinked(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, owner := h.signedInUser("apple-pa")
	h.github.grant("gh-code-pa-1", githubPerson{ID: 1111, Login: "one", Name: "One"}, testRedirectURI)
	h.expectStatus(linkGithub(h, tok, "gh-code-pa-1"), http.StatusOK, "1st link")
	h.github.grant("gh-code-pa-2", githubPerson{ID: 2222, Login: "two", Name: "Two"}, testRedirectURI)
	h.expectError(linkGithub(h, tok, "gh-code-pa-2"), http.StatusConflict, "provider_already_linked", "2nd link")
	h.wantRows(2, "SELECT count(*) FROM identities WHERE user_id = ?", owner["id"])
}

func TestLinkUnknownProviderAndAnonymous(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, _ := h.signedInUser("apple-provider")
	h.expectError(h.call(http.MethodPost, "/v1/auth/link", callOptions{token: tok, json: map[string]any{"provider": "twitter"}}), http.StatusBadRequest, "invalid_request", "unknown")
	h.expectError(h.call(http.MethodPost, "/v1/auth/link", callOptions{json: map[string]any{"provider": "apple"}}), http.StatusUnauthorized, "unauthorized", "anon")
}

func TestUnlinkLastIdentity(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, user := h.signedInUser("apple-last")
	h.expectError(h.call(http.MethodDelete, "/v1/auth/link/apple", callOptions{token: tok}), http.StatusConflict, "last_identity", "last")
	h.wantRows(1, "SELECT count(*) FROM identities WHERE user_id = ?", user["id"])
}

func TestUnlinkNotBoundProvider(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, _ := h.signedInUser("apple-missing")
	h.expectError(h.call(http.MethodDelete, "/v1/auth/link/github", callOptions{token: tok}), http.StatusNotFound, "not_found", "unbound")
}

func TestUnlinkSucceedsAndDropsIdentity(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	tok, owner := h.signedInUser("apple-unlink")
	h.github.grant("gh-code-unlink", githubPerson{ID: 3333, Login: "gone", Name: "Gone"}, testRedirectURI)
	h.expectStatus(linkGithub(h, tok, "gh-code-unlink"), http.StatusOK, "link github")

	unlinked := h.call(http.MethodDelete, "/v1/auth/link/apple", callOptions{token: tok})
	h.expectStatus(unlinked, http.StatusOK, "unlink apple")
	if strings.Join(keysOf(unlinked.body), ",") != "entitlement,pairingVault,user" ||
		userIDOf(t, unlinked.body) != owner["id"] || strings.Join(providersOf(t, h.store, owner["id"].(string)), ",") != "github" {
		t.Fatalf("bad unlink: %v", unlinked.body)
	}
	relogin := h.signInApple("apple-unlink", map[string]any{"nonce": "nonce-apple-unlink"})
	h.expectStatus(relogin, http.StatusOK, "relogin")
	if userIDOf(t, relogin.body) == owner["id"] {
		t.Fatal("relogin after unlink must create new user")
	}
	h.wantRows(2, "SELECT count(*) FROM users")
}
