package api

import (
	"fmt"
	"math"
	"net/http"
	"strings"
	"testing"
	"time"

	"dsh/accountservice/internal/store"
)

const (
	testVaultCiphertext = "5Y2A3w+1sQ=="
	testVaultNonce      = "AAECAwQFBgcICQoL"
	testVaultKeyID      = "A1B2C3D4"
)

func vaultPayload() map[string]any {
	return map[string]any{"ciphertext": testVaultCiphertext, "nonce": testVaultNonce, "keyId": testVaultKeyID}
}

func vaultHostPayload(hostID, ct string) map[string]any {
	return map[string]any{"hostId": hostID, "ciphertext": ct, "nonce": testVaultNonce, "keyId": testVaultKeyID}
}

func fetchHostVaults(t *testing.T, h *harness, token string) []map[string]any {
	t.Helper()
	res := h.call(http.MethodGet, "/v1/pairing/vaults", callOptions{token: token})
	h.expectStatus(res, http.StatusOK, "list vaults")
	raw, ok := res.body["vaults"].([]any)
	h.check(strings.Join(keysOf(res.body), ",") == "vaults" && ok, "bad list: %v", res.body)
	out := make([]map[string]any, len(raw))
	for i, item := range raw {
		e, ok := item.(map[string]any)
		_, tsOK := e["updatedAt"].(float64)
		h.check(ok && strings.Join(keysOf(e), ",") == "ciphertext,hostId,keyId,nonce,updatedAt" && tsOK, "entry %d: %v", i, item)
		out[i] = e
	}
	return out
}

func TestPairingVaultLegacyAndAuth(t *testing.T) {
	t.Parallel()
	t.Run("roundtrip overwrite and isolation", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		alice, u := h.signedInUser("vault-roundtrip")
		bob, _ := h.signedInUser("vault-bob")
		put := h.call(http.MethodPost, "/v1/pairing/vault", callOptions{token: alice, json: vaultPayload()})
		h.expectStatus(put, http.StatusNoContent, "put")
		h.check(len(put.raw) == 0, "204 non-empty")
		get := h.call(http.MethodGet, "/v1/pairing/vault", callOptions{token: alice})
		h.expectStatus(get, http.StatusOK, "get")
		ts, ok := get.body["updatedAt"].(float64)
		h.check(strings.Join(keysOf(get.body), ",") == "ciphertext,keyId,nonce,updatedAt" && get.body["ciphertext"] == testVaultCiphertext &&
			get.body["nonce"] == testVaultNonce && get.body["keyId"] == strings.ToLower(testVaultKeyID) && ok && math.Abs(ts-float64(time.Now().Unix())) <= 5, "get: %v", get.body)
		me := h.call(http.MethodGet, "/v1/me", callOptions{token: alice})
		pv, pvOK := me.body["pairingVault"].(map[string]any)
		h.check(pvOK && strings.Join(keysOf(pv), ",") == "updatedAt" && pv["updatedAt"] == ts, "me vault: %v", me.body["pairingVault"])
		h.wantRows(1, "SELECT count(*) FROM pairing_vaults WHERE user_id = ?", u["id"])

		h.expectError(h.call(http.MethodGet, "/v1/pairing/vault", callOptions{token: bob}), http.StatusNotFound, "not_found", "bob")
		h.expectStatus(h.call(http.MethodPost, "/v1/pairing/vault", callOptions{token: alice, json: map[string]any{"ciphertext": "Zm9vYmFy", "nonce": testVaultNonce, "keyId": "abcdef01"}}), http.StatusNoContent, "overwrite")
		h.wantRows(1, "SELECT count(*) FROM pairing_vaults")
		v2 := h.call(http.MethodGet, "/v1/pairing/vault", callOptions{token: alice})
		h.check(v2.body["ciphertext"] == "Zm9vYmFy" && v2.body["keyId"] == "abcdef01", "overwrite: %v", v2.body)
	})
	t.Run("validation size limit and auth", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		for _, opts := range []callOptions{{}, {json: vaultPayload()}} {
			h.expectError(h.call(http.MethodGet, "/v1/pairing/vault", opts), http.StatusUnauthorized, "unauthorized", "anon get")
			h.expectError(h.call(http.MethodPost, "/v1/pairing/vault", opts), http.StatusUnauthorized, "unauthorized", "anon post")
		}
		for _, r := range []struct{ m, p string }{{http.MethodPost, "/v1/pairing/vaults"}, {http.MethodGet, "/v1/pairing/vaults"}, {http.MethodDelete, "/v1/pairing/vaults/host-a"}} {
			h.expectError(h.call(r.m, r.p, callOptions{json: vaultHostPayload("host-a", testVaultCiphertext)}), http.StatusUnauthorized, "unauthorized", r.m+" "+r.p)
		}
		tok, _ := h.signedInUser("vault-shape")
		h.expectError(h.call(http.MethodPut, "/v1/pairing/vault", callOptions{token: tok, json: vaultPayload()}), http.StatusNotFound, "not_found", "PUT")
		for _, p := range []map[string]any{
			{}, {"ciphertext": "", "nonce": testVaultNonce, "keyId": testVaultKeyID},
			{"ciphertext": testVaultCiphertext, "nonce": "", "keyId": testVaultKeyID}, {"ciphertext": testVaultCiphertext, "nonce": testVaultNonce, "keyId": ""},
			{"ciphertext": testVaultCiphertext, "nonce": "AAEC", "keyId": testVaultKeyID}, {"ciphertext": testVaultCiphertext, "nonce": "not base64 at all!", "keyId": testVaultKeyID},
			{"ciphertext": testVaultCiphertext, "nonce": testVaultNonce, "keyId": "zz"}, {"ciphertext": testVaultCiphertext, "nonce": testVaultNonce, "keyId": "A1B2C3D"},
			{"ciphertext": 42.0, "nonce": testVaultNonce, "keyId": testVaultKeyID},
		} {
			h.expectError(h.call(http.MethodPost, "/v1/pairing/vault", callOptions{token: tok, json: p}), http.StatusBadRequest, "invalid_request", "shape")
		}
		big := vaultPayload()
		big["ciphertext"] = strings.Repeat("A", 64*1024+4)
		h.expectError(h.call(http.MethodPost, "/v1/pairing/vault", callOptions{token: tok, json: big}), http.StatusRequestEntityTooLarge, "payload_too_large", "64KiB")
		h.wantRows(0, "SELECT count(*) FROM pairing_vaults")
	})
}

func TestPairingVaultsMultiHost(t *testing.T) {
	t.Parallel()
	t.Run("per-host ordering legacy isolation and idempotent delete", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		tok, user := h.signedInUser("vaults-multi")
		uid := user["id"].(string)
		h.check(len(fetchHostVaults(t, h, tok)) == 0, "empty")
		put := h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: tok, json: vaultHostPayload("host-a", "ct-a-1")})
		h.expectStatus(put, http.StatusNoContent, "host-a")
		h.check(len(put.raw) == 0, "204")
		h.expectStatus(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: tok, json: vaultHostPayload("host-b", "ct-b-1")}), http.StatusNoContent, "host-b")
		h.expectStatus(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: tok, json: vaultHostPayload("host-a", "ct-a-2")}), http.StatusNoContent, "overwrite")
		h.expectStatus(h.call(http.MethodPost, "/v1/pairing/vault", callOptions{token: tok, json: vaultPayload()}), http.StatusNoContent, "legacy")
		for hostID, at := range map[string]int64{"": 1000, "host-b": 3000, "host-a": 2000} {
			h.execSQL("UPDATE pairing_vaults SET updated_at = ? WHERE user_id = ? AND host_id = ?", at, uid, hostID)
		}
		entries := fetchHostVaults(t, h, tok)
		var ord []string
		byHost := map[string]map[string]any{}
		for _, e := range entries {
			ord = append(ord, fmt.Sprintf("%v@%v", e["hostId"], e["updatedAt"]))
			byHost[e["hostId"].(string)] = e
		}
		h.check(strings.Join(ord, ",") == "host-b@3000,host-a@2000,@1000" && byHost["host-a"]["ciphertext"] == "ct-a-2" && byHost["host-a"]["keyId"] == strings.ToLower(testVaultKeyID), "order/data: %v", ord)

		old := h.call(http.MethodGet, "/v1/pairing/vault", callOptions{token: tok})
		h.check(old.status == http.StatusOK && strings.Join(keysOf(old.body), ",") == "ciphertext,keyId,nonce,updatedAt" && old.body["ciphertext"] == testVaultCiphertext, "legacy get")
		h.expectStatus(h.call(http.MethodPost, "/v1/pairing/vault", callOptions{token: tok, json: map[string]any{"ciphertext": "legacy-overwrite-ct", "nonce": testVaultNonce, "keyId": testVaultKeyID}}), http.StatusNoContent, "legacy overwrite")
		h.wantRows(3, "SELECT count(*) FROM pairing_vaults WHERE user_id = ?", uid)

		del := h.call(http.MethodDelete, "/v1/pairing/vaults/host-b", callOptions{token: tok})
		h.expectStatus(del, http.StatusNoContent, "del 1")
		h.check(len(del.raw) == 0, "204")
		h.expectStatus(h.call(http.MethodDelete, "/v1/pairing/vaults/host-b", callOptions{token: tok}), http.StatusNoContent, "del 2")
		h.wantRows(2, "SELECT count(*) FROM pairing_vaults WHERE user_id = ?", uid)
		other, _ := h.signedInUser("vaults-other")
		h.expectStatus(h.call(http.MethodDelete, "/v1/pairing/vaults/host-a", callOptions{token: other}), http.StatusNoContent, "other del")
		h.wantRows(1, "SELECT count(*) FROM pairing_vaults WHERE user_id = ? AND host_id = 'host-a'", uid)

		fresh, _ := h.signedInUser("vaults-legacy-absent")
		h.expectStatus(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: fresh, json: vaultHostPayload("host-only", "ct-only")}), http.StatusNoContent, "host-only")
		h.expectError(h.call(http.MethodGet, "/v1/pairing/vault", callOptions{token: fresh}), http.StatusNotFound, "not_found", "legacy absent")
	})
	t.Run("bad hostId and 16-host limit", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		tok, _ := h.signedInUser("vaults-bad-host")
		for _, id := range []string{"", "has space", "中文主机", "host/one", "host.one", "host$one", strings.Repeat("a", 41)} {
			h.expectError(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: tok, json: vaultHostPayload(id, testVaultCiphertext)}), http.StatusBadRequest, "invalid_request", id)
		}
		for _, p := range []map[string]any{
			{"ciphertext": testVaultCiphertext, "nonce": testVaultNonce, "keyId": testVaultKeyID},
			{"hostId": 42.0, "ciphertext": testVaultCiphertext, "nonce": testVaultNonce, "keyId": testVaultKeyID},
			{"hostId": "host-a", "ciphertext": "", "nonce": testVaultNonce, "keyId": testVaultKeyID},
			{"hostId": "host-a", "ciphertext": testVaultCiphertext, "nonce": "AAEC", "keyId": testVaultKeyID},
			{"hostId": "host-a", "ciphertext": testVaultCiphertext, "nonce": testVaultNonce, "keyId": "zz"},
		} {
			h.expectError(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: tok, json: p}), http.StatusBadRequest, "invalid_request", "payload")
		}
		h.expectError(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: tok, json: vaultHostPayload("host-a", strings.Repeat("A", 64*1024+4))}), http.StatusRequestEntityTooLarge, "payload_too_large", "size")
		h.wantRows(0, "SELECT count(*) FROM pairing_vaults")
		for _, id := range []string{strings.Repeat("a", 40), "host-1_A9"} {
			h.expectStatus(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: tok, json: vaultHostPayload(id, testVaultCiphertext)}), http.StatusNoContent, id)
		}
		h.expectError(h.call(http.MethodDelete, "/v1/pairing/vaults/"+strings.Repeat("a", 41), callOptions{token: tok}), http.StatusBadRequest, "invalid_request", "del long")
		h.expectError(h.call(http.MethodDelete, "/v1/pairing/vaults/host/one", callOptions{token: tok}), http.StatusNotFound, "not_found", "slash")
		h.expectError(h.call(http.MethodPut, "/v1/pairing/vaults", callOptions{token: tok, json: vaultHostPayload("host-a", testVaultCiphertext)}), http.StatusNotFound, "not_found", "PUT")
		h.expectError(h.call(http.MethodPost, "/v1/pairing/vaults/host-a", callOptions{token: tok, json: vaultHostPayload("host-a", testVaultCiphertext)}), http.StatusNotFound, "not_found", "POST host")

		limTok, limUser := h.signedInUser("vaults-limit")
		for i := 1; i <= store.PairingVaultHostLimit; i++ {
			id := fmt.Sprintf("host-%02d", i)
			h.expectStatus(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: limTok, json: vaultHostPayload(id, "ct-"+id)}), http.StatusNoContent, id)
		}
		h.expectError(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: limTok, json: vaultHostPayload("host-17", "ct-17")}), http.StatusConflict, "vault_limit", "17th")
		h.expectStatus(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: limTok, json: vaultHostPayload("host-01", "ct-01-again")}), http.StatusNoContent, "update full")
		h.expectStatus(h.call(http.MethodDelete, "/v1/pairing/vaults/host-02", callOptions{token: limTok}), http.StatusNoContent, "del")
		h.expectStatus(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: limTok, json: vaultHostPayload("host-17", "ct-17")}), http.StatusNoContent, "rejoin")
		h.wantRows(store.PairingVaultHostLimit, "SELECT count(*) FROM pairing_vaults WHERE user_id = ?", limUser["id"])

		legTok, _ := h.signedInUser("vaults-limit-legacy")
		h.expectStatus(h.call(http.MethodPost, "/v1/pairing/vault", callOptions{token: legTok, json: vaultPayload()}), http.StatusNoContent, "legacy slot")
		for i := 1; i < store.PairingVaultHostLimit; i++ {
			id := fmt.Sprintf("host-%02d", i)
			h.expectStatus(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: legTok, json: vaultHostPayload(id, "ct-"+id)}), http.StatusNoContent, id)
		}
		h.expectError(h.call(http.MethodPost, "/v1/pairing/vaults", callOptions{token: legTok, json: vaultHostPayload("host-16", "ct-16")}), http.StatusConflict, "vault_limit", "legacy counts")
	})
}
