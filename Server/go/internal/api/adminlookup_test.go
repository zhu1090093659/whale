package api

import (
	"net/http"
	"testing"

	"dsh/accountservice/internal/config"
)

func adminLookup(t *testing.T, h *harness, body any, token string) callResult {
	t.Helper()
	hdr := map[string]string{}
	if token != "" {
		hdr["x-admin-token"] = token
	}
	return h.call(http.MethodPost, adminLookupPath, callOptions{json: body, headers: hdr})
}

func TestAdminLookupFindsUserByEmail(t *testing.T) {
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	signIn := h.signInApple("lookup-hit", map[string]any{"email": "Lookup.Hit@Example.test"})
	h.expectStatus(signIn, http.StatusOK, "signIn")
	uid := userIDOf(t, signIn.body)

	hit := adminLookup(t, h, map[string]any{"email": "  LOOKUP.HIT@example.test  "}, testAdminToken)
	h.expectStatus(hit, http.StatusOK, "lookup")
	if keys := keysOf(hit.body); hit.body["user_id"] != uid || hit.body["email"] != "lookup.hit@example.test" || len(keys) != 2 || keys[0] != "email" || keys[1] != "user_id" {
		t.Fatalf("bad lookup: %v", hit.body)
	}
	viaQuery := h.call(http.MethodPost, adminLookupPath+"?token="+testAdminToken, callOptions{json: map[string]any{"email": "lookup.hit@example.test"}})
	h.expectStatus(viaQuery, http.StatusOK, "query token")
	if viaQuery.body["user_id"] != uid {
		t.Fatalf("wrong user_id: %v", viaQuery.body)
	}
	h.wantRows(2, "SELECT count(*) FROM audit_log WHERE action = ? AND actor = 'admin-token' AND subject = ?", adminLookupAction, uid)
	h.wantRows(2, "SELECT count(*) FROM audit_log WHERE action = ? AND detail = 'email=l***@example.test'", adminLookupAction)
	h.wantRows(0, "SELECT count(*) FROM audit_log WHERE action = ? AND detail LIKE '%lookup.hit@example.test%'", adminLookupAction)
}

func TestAdminLookupUnknownEmail(t *testing.T) {
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	h.signedInUser("lookup-miss")
	h.expectError(adminLookup(t, h, map[string]any{"email": "absent@example.test"}, testAdminToken), http.StatusNotFound, "user_not_found", "miss")
	h.wantRows(1, "SELECT count(*) FROM audit_log WHERE action = ? AND subject IS NULL AND detail = 'email=a***@example.test'", adminLookupAction)
}

func TestAdminLookupRequiresAdminToken(t *testing.T) {
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	h.signedInUser("lookup-token")
	for _, tok := range []string{"", "wrong-admin-token"} {
		h.expectError(adminLookup(t, h, map[string]any{"email": "token@example.test"}, tok), http.StatusUnauthorized, "unauthorized", tok)
	}
	h.expectError(h.call(http.MethodGet, adminLookupPath, callOptions{headers: map[string]string{"x-admin-token": testAdminToken}}), http.StatusMethodNotAllowed, "method_not_allowed", "GET")
	unconf := newHarness(t, nil)
	unconf.expectError(adminLookup(t, unconf, map[string]any{"email": "token@example.test"}, testAdminToken), http.StatusUnauthorized, "unauthorized", "unconfigured")
	h.wantRows(0, "SELECT count(*) FROM audit_log WHERE action = ?", adminLookupAction)
}

func TestAdminLookupRejectsInvalidEmail(t *testing.T) {
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	for _, body := range []any{
		map[string]any{}, map[string]any{"email": 42}, map[string]any{"email": "   "},
		map[string]any{"email": "not-an-email"}, map[string]any{"email": "@example.test"},
		map[string]any{"email": "a@"}, map[string]any{"email": "a@b@example.test"}, map[string]any{"email": "a b@example.test"},
	} {
		h.expectError(adminLookup(t, h, body, testAdminToken), http.StatusBadRequest, "invalid_request", "bad email")
	}
	h.expectError(h.call(http.MethodPost, adminLookupPath, callOptions{headers: map[string]string{"x-admin-token": testAdminToken}, raw: stringPointer("{not json")}), http.StatusBadRequest, "invalid_json", "bad json")
	h.wantRows(0, "SELECT count(*) FROM audit_log WHERE action = ?", adminLookupAction)
}
