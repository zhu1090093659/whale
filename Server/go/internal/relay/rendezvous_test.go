package relay

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

type rvKeyPair struct {
	priv         *ecdsa.PrivateKey
	hostIdentity string
	publicB64    string
}

func newRVKey(t *testing.T) *rvKeyPair {
	t.Helper()
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate p256 key: %v", err)
	}
	spki, err := x509.MarshalPKIXPublicKey(&priv.PublicKey)
	if err != nil {
		t.Fatalf("marshal spki: %v", err)
	}
	sum := sha256.Sum256(spki)
	return &rvKeyPair{
		priv:         priv,
		hostIdentity: base64.RawURLEncoding.EncodeToString(sum[:]),
		publicB64:    base64.RawURLEncoding.EncodeToString(spki),
	}
}

func rvRandB64(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return base64.RawURLEncoding.EncodeToString(b)
}

// Fields are in exact JCS alphabetical order so encoding/json produces RFC 8785
// bytes independently of the server's jcsMarshal implementation.
type testBundlePayload struct {
	BootID        string           `json:"bootId"`
	Candidates    []map[string]any `json:"candidates"`
	Capabilities  []string         `json:"capabilities"`
	ExpiresAt     int64            `json:"expiresAt"`
	Extra         string           `json:"extra,omitempty"`
	Generation    int64            `json:"generation"`
	HostIdentity  string           `json:"hostIdentity"`
	HostPublicKey string           `json:"hostPublicKey"`
	IssuedAt      int64            `json:"issuedAt"`
	Nonce         string           `json:"nonce"`
	Version       int              `json:"version"`
}

func defaultLanCandidate() map[string]any {
	return map[string]any{
		"candidateId":   "lan-cand-0001",
		"candidateType": "host",
		"addressFamily": "ipv4",
		"transport":     "tcp",
		"carrier":       "websocket",
		"tcpMode":       "passive",
		"tier":          0,
		"origin":        "ws://192.168.31.220:50813",
	}
}

func defaultRelayCandidate() map[string]any {
	return map[string]any{
		"candidateId":   "relay-cand-0001",
		"candidateType": "relay",
		"addressFamily": "any",
		"transport":     "tcp",
		"carrier":       "websocket",
		"tcpMode":       "passive",
		"tier":          3,
		"origin":        "wss://0123456789abcdef.relay.test:443",
	}
}

// signBundleMap signs an arbitrary map using server JCS (used only for negative tests).
func signBundleMap(t *testing.T, priv *ecdsa.PrivateKey, m map[string]any) map[string]any {
	t.Helper()
	jcsBytes, err := jcsMarshal(m)
	if err != nil {
		t.Fatalf("jcs marshal for test sign: %v", err)
	}
	input := append([]byte(rendezvousSigningPrefix), jcsBytes...)
	digest := sha256.Sum256(input)
	r, s, err := ecdsa.Sign(rand.Reader, priv, digest[:])
	if err != nil {
		t.Fatalf("ecdsa sign: %v", err)
	}
	rawSig := make([]byte, 64)
	r.FillBytes(rawSig[:32])
	s.FillBytes(rawSig[32:])
	out := map[string]any{}
	for k, v := range m {
		out[k] = v
	}
	out["sig"] = base64.RawURLEncoding.EncodeToString(rawSig)
	return out
}

// signedPayloadBytes signs via encoding/json over alphabetically ordered struct fields
// (independent of jcsMarshal) and injects non-canonical whitespace before sending.
func signedPayloadBytes(t *testing.T, kp *rvKeyPair, p testBundlePayload) []byte {
	t.Helper()
	unsignedJSON, err := json.Marshal(p)
	if err != nil {
		t.Fatalf("marshal unsigned struct: %v", err)
	}
	input := append([]byte("WhaleTransportBundleV1\n"), unsignedJSON...)
	digest := sha256.Sum256(input)
	r, s, err := ecdsa.Sign(rand.Reader, kp.priv, digest[:])
	if err != nil {
		t.Fatalf("sign: %v", err)
	}
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	s.FillBytes(sig[32:])
	type signedType struct {
		BootID        string           `json:"bootId"`
		Candidates    []map[string]any `json:"candidates"`
		Capabilities  []string         `json:"capabilities"`
		ExpiresAt     int64            `json:"expiresAt"`
		Extra         string           `json:"extra,omitempty"`
		Generation    int64            `json:"generation"`
		HostIdentity  string           `json:"hostIdentity"`
		HostPublicKey string           `json:"hostPublicKey"`
		IssuedAt      int64            `json:"issuedAt"`
		Nonce         string           `json:"nonce"`
		Sig           string           `json:"sig"`
		Version       int              `json:"version"`
	}
	signed, err := json.Marshal(signedType{
		p.BootID, p.Candidates, p.Capabilities, p.ExpiresAt, p.Extra, p.Generation,
		p.HostIdentity, p.HostPublicKey, p.IssuedAt, p.Nonce,
		base64.RawURLEncoding.EncodeToString(sig), p.Version,
	})
	if err != nil {
		t.Fatalf("marshal signed struct: %v", err)
	}
	var pretty bytes.Buffer
	if err := json.Indent(&pretty, signed, "", "  "); err != nil {
		t.Fatalf("indent: %v", err)
	}
	return pretty.Bytes()
}

func defaultPayload(kp *rvKeyPair, nowMs, generation int64, bootID string) testBundlePayload {
	return testBundlePayload{
		BootID:        bootID,
		Capabilities:  []string{capabilityP2PV1},
		Candidates:    []map[string]any{defaultLanCandidate(), defaultRelayCandidate()},
		ExpiresAt:     nowMs + 60_000,
		Generation:    generation,
		HostIdentity:  kp.hostIdentity,
		HostPublicKey: kp.publicB64,
		IssuedAt:      nowMs,
		Nonce:         rvRandB64(16),
		Version:       1,
	}
}

func freezeServerClock(h *harness) func(time.Duration) {
	cur := time.UnixMilli(1_798_185_600_000)
	mu := &sync.Mutex{}
	h.app.now = func() time.Time {
		mu.Lock()
		defer mu.Unlock()
		return cur
	}
	return func(d time.Duration) {
		mu.Lock()
		cur = cur.Add(d)
		mu.Unlock()
	}
}

func nowMsOf(h *harness) int64 { return h.app.now().UnixMilli() }

func putRV(h *harness, pathID, leaseID, secret string, body []byte, extra map[string]string) callResult {
	hdr := map[string]string{}
	if leaseID != "" {
		hdr["X-Relay-Lease-Id"] = leaseID
	}
	if secret != "" {
		hdr["Authorization"] = "Bearer " + secret
	}
	for k, v := range extra {
		hdr[k] = v
	}
	return h.call(http.MethodPut, rendezvousBundlePrefix+pathID, callOptions{body: string(body), header: hdr})
}

func getRV(h *harness, path string, header map[string]string) callResult {
	return h.call(http.MethodGet, path, callOptions{header: header})
}

func bearer(s string) map[string]string { return map[string]string{"Authorization": "Bearer " + s} }

func TestJCSConformanceVectors(t *testing.T) {
	cases := []struct{ in, want string }{
		{`{"1":"one","0":"zero","10":"ten"}`, `{"0":"zero","1":"one","10":"ten"}`},
		{`{"b": 1, "a": {"d": true, "c": null}}`, `{"a":{"c":null,"d":true},"b":1}`},
		{`{"<>&":"\u2028\u2029/é"}`, "{\"<>&\":\"" + string(rune(0x2028)) + string(rune(0x2029)) + `/é"}`},
		{`{"s":"\u000b\u001f\b\f\n\r\t\\\""}`, `{"s":"\u000b\u001f\b\f\n\r\t\\\""}`},
		{`{"\u20ac":"Euro Sign","":"Empty","a":"Letter"}`, `{"":"Empty","a":"Letter","` + string(rune(0x20AC)) + `":"Euro Sign"}`},
	}
	for _, tc := range cases {
		dec := json.NewDecoder(strings.NewReader(tc.in))
		dec.UseNumber()
		var v any
		if err := dec.Decode(&v); err != nil {
			t.Fatalf("decode %s: %v", tc.in, err)
		}
		got, err := jcsMarshal(v)
		if err != nil || string(got) != tc.want {
			t.Fatalf("jcs(%s) = %s, %v; want %s", tc.in, got, err, tc.want)
		}
	}
	utf16Keys, err := jcsMarshal(map[string]any{"\uFB01": 1, "\U0001F600": 2})
	wantOrder := "{\"" + string(rune(0x1F600)) + "\":2,\"" + string(rune(0xFB01)) + "\":1}"
	if err != nil || string(utf16Keys) != wantOrder {
		t.Fatalf("utf16 key sort = %s err=%v want %s", utf16Keys, err, wantOrder)
	}
	for _, bad := range []string{"1.5", "1e2", "9007199254740992", "-9007199254740992"} {
		if _, err := jcsMarshal(json.Number(bad)); err == nil {
			t.Fatalf("expected non-safe number %s rejected", bad)
		}
	}
}

func TestRendezvousPublishAndFetchHappyPath(t *testing.T) {
	h := newHarness(t, nil)
	freezeServerClock(h)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	nowMs := nowMsOf(h)
	bootID := rvRandB64(16)
	raw1 := signedPayloadBytes(t, kp, defaultPayload(kp, nowMs, 12, bootID))

	res := putRV(h, kp.hostIdentity, testID, testSecret, raw1, nil)
	h.expectStatus(res, http.StatusOK, "publish 1")
	h.check(res.body["ok"] == true && res.body["hostIdentity"] == kp.hostIdentity, "unexpected publish resp: %s", res.raw)
	h.check(res.body["generation"].(float64) == 12 && res.body["expiresAt"].(float64) == float64(nowMs+60_000), "bad gen/exp: %s", res.raw)
	readToken, ok := res.body["readToken"].(string)
	h.check(ok && len(readToken) == 43, "expected generated 43-char readToken: %s", res.raw)
	h.check(strings.Contains(res.header.Get("Cache-Control"), "no-store"), "expected no-store cache header")

	// Plaintext read token is never retained in server memory.
	h.app.rendezvous.mu.Lock()
	stored := h.app.rendezvous.entries[kp.hostIdentity]
	matchHash := stored != nil && stored.readTokenSHA256 == [32]byte(sha256.Sum256([]byte(readToken)))
	h.app.rendezvous.mu.Unlock()
	h.check(matchHash, "read token hash mismatch")

	fetch := getRV(h, rendezvousBundlePrefix+kp.hostIdentity, bearer(readToken))
	h.expectStatus(fetch, http.StatusOK, "fetch")
	bundleObj, ok := fetch.body["bundle"].(map[string]any)
	h.check(ok, "missing bundle in GET: %s", fetch.raw)

	// Verify the returned bundle's signature independently against the host public key.
	sigBytes, err := base64.RawURLEncoding.DecodeString(bundleObj["sig"].(string))
	if err != nil || len(sigBytes) != 64 {
		t.Fatalf("bad returned sig len: %d %v", len(sigBytes), err)
	}
	roundTrip, _ := json.Marshal(bundleObj)
	unsignedMap := map[string]any{}
	decU := json.NewDecoder(bytes.NewReader(roundTrip))
	decU.UseNumber()
	_ = decU.Decode(&unsignedMap)
	delete(unsignedMap, "sig")
	unsignedJCS, err := jcsMarshal(unsignedMap)
	if err != nil {
		t.Fatalf("jcs unsigned: %v", err)
	}
	dig := sha256.Sum256(append([]byte("WhaleTransportBundleV1\n"), unsignedJCS...))
	spkiDER, _ := base64.RawURLEncoding.DecodeString(kp.publicB64)
	pkParsed, _ := x509.ParsePKIXPublicKey(spkiDER)
	pk := pkParsed.(*ecdsa.PublicKey)
	h.check(ecdsa.Verify(pk, dig[:], new(big.Int).SetBytes(sigBytes[:32]), new(big.Int).SetBytes(sigBytes[32:])), "independent ecdsa.Verify failed on returned bundle")

	remarshaled, err := json.Marshal(bundleObj)
	if err != nil {
		t.Fatalf("marshal returned bundle: %v", err)
	}
	parsed, rvErr := parseAndVerifyBundle(remarshaled, kp.hostIdentity, nowMs)
	h.check(rvErr == nil && parsed != nil, "returned bundle failed re-verification: %+v", rvErr)

	obs, ok := fetch.body["observed"].(map[string]any)
	h.check(ok && obs["ip"] != "" && obs["port"].(float64) > 0, "missing observed peer info: %s", fetch.raw)
	_, hasObsInBundle := bundleObj["observed"]
	h.check(!hasObsInBundle, "observed must never be injected into signed bundle")
	cands := bundleObj["candidates"].([]any)
	h.check(len(cands) == 2 && cands[0].(map[string]any)["origin"] == "ws://192.168.31.220:50813", "candidates altered: %v", cands)

	// Refresh generation+1 keeps the read token valid and never re-emits plaintext token.
	p2 := defaultPayload(kp, nowMs+1000, 13, bootID)
	res2 := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p2), nil)
	h.expectStatus(res2, http.StatusOK, "publish 2")
	_, leaked := res2.body["readToken"]
	h.check(!leaked, "refresh must not re-emit plaintext readToken: %s", res2.raw)
	fetch2 := getRV(h, rendezvousBundlePrefix+kp.hostIdentity, bearer(readToken))
	h.expectStatus(fetch2, http.StatusOK, "fetch after refresh")
	h.check(fetch2.body["bundle"].(map[string]any)["generation"].(float64) == 13, "expected generation 13")
}

func TestRendezvousPublisherLeaseAuth(t *testing.T) {
	h := newHarness(t, nil)
	freezeServerClock(h)
	h.claimOK(testID, testSecret)
	h.claimOK(secondID, otherSecret)
	kp := newRVKey(t)
	body := signedPayloadBytes(t, kp, defaultPayload(kp, nowMsOf(h), 1, rvRandB64(16)))
	path := rendezvousBundlePrefix + kp.hostIdentity

	h.expectError(putRV(h, kp.hostIdentity, "", "", body, nil), http.StatusForbidden, errorCodeAuthFailed, "no lease creds")
	h.expectError(putRV(h, kp.hostIdentity, testID, otherSecret, body, nil), http.StatusForbidden, errorCodeAuthFailed, "wrong secret")
	h.expectError(putRV(h, kp.hostIdentity, "aaaaaaaaaaaaaaaa", testSecret, body, nil), http.StatusForbidden, errorCodeAuthFailed, "unclaimed lease")
	h.expectError(putRV(h, kp.hostIdentity, secondID, testSecret, body, nil), http.StatusForbidden, errorCodeAuthFailed, "mismatched lease secret")

	res := putRV(h, kp.hostIdentity, testID, testSecret, body, nil)
	h.expectStatus(res, http.StatusOK, "lease 1 publish")
	readToken := res.body["readToken"].(string)

	// Another valid lease cannot hijack a hostIdentity bound to an active lease.
	h.expectError(putRV(h, kp.hostIdentity, secondID, otherSecret, body, nil), http.StatusForbidden, "lease-mismatch", "cross-lease overwrite")

	// Lease secret itself is not a read credential.
	h.expectError(getRV(h, path, bearer(testSecret)), http.StatusUnauthorized, errorCodeAuthFailed, "lease secret as read token")
	h.expectError(getRV(h, path+"?token="+readToken, nil), http.StatusUnauthorized, errorCodeAuthFailed, "query token rejected")
	h.expectError(getRV(h, path, nil), http.StatusUnauthorized, errorCodeAuthFailed, "missing read token")
	h.expectError(getRV(h, path, bearer(rvRandB64(32))), http.StatusUnauthorized, errorCodeAuthFailed, "wrong read token")

	// Release revokes rendezvous state for that lease and blocks further PUTs.
	rel := h.call(http.MethodPost, releasePath, callOptions{body: map[string]any{"id": testID, "secret": testSecret}})
	h.expectStatus(rel, http.StatusOK, "release")
	h.expectError(getRV(h, path, bearer(readToken)), http.StatusNotFound, "bundle-unavailable", "fetch after release")
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, body, nil), http.StatusForbidden, errorCodeLeaseStale, "publish after release")

	// Stale lease (>24h without re-claim) cannot publish.
	h.claimOK(testID, testSecret)
	adv := freezeServerClock(h)
	adv(time.Duration(ClaimTTL) + time.Hour)
	freshBody := signedPayloadBytes(t, kp, defaultPayload(kp, nowMsOf(h), 2, rvRandB64(16)))
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, freshBody, nil), http.StatusForbidden, errorCodeLeaseStale, "stale lease publish")
}

func TestRendezvousReadTokenRotationAndExpiry(t *testing.T) {
	h := newHarness(t, nil)
	advance := freezeServerClock(h)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	customToken := rvRandB64(24)
	boot := rvRandB64(16)
	p1 := defaultPayload(kp, nowMsOf(h), 1, boot)
	res := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p1), map[string]string{"X-Rendezvous-Read-Token": customToken})
	h.expectStatus(res, http.StatusOK, "publish custom token")
	h.check(res.body["readToken"] == customToken, "custom token echoed")
	path := rendezvousBundlePrefix + kp.hostIdentity
	h.expectStatus(getRV(h, path, bearer(customToken)), http.StatusOK, "custom token fetch")

	// Rotate with a new header token: old one stops working immediately.
	newToken := rvRandB64(24)
	p2 := defaultPayload(kp, nowMsOf(h)+1000, 2, boot)
	rot := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p2), map[string]string{"X-Rendezvous-Read-Token": newToken})
	h.expectStatus(rot, http.StatusOK, "rotate token")
	h.expectError(getRV(h, path, bearer(customToken)), http.StatusUnauthorized, errorCodeAuthFailed, "old token after rotation")
	h.expectStatus(getRV(h, path, bearer(newToken)), http.StatusOK, "new token after rotation")

	// Weak custom tokens (too short or invalid base64url length) rejected.
	p3 := defaultPayload(kp, nowMsOf(h)+2000, 3, boot)
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p3), map[string]string{"X-Rendezvous-Read-Token": "short"}), http.StatusBadRequest, errorCodeInvalidParams, "short token")
	p4 := defaultPayload(kp, nowMsOf(h)+3000, 4, boot)
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p4), map[string]string{"X-Rendezvous-Read-Token": strings.Repeat("A", 33)}), http.StatusBadRequest, errorCodeInvalidParams, "bad base64 length token")

	// Force read token expiry while keeping the bundle valid: GET fails 401.
	h.app.rendezvous.mu.Lock()
	h.app.rendezvous.entries[kp.hostIdentity].readTokenExpiresAt = nowMsOf(h) + 500
	h.app.rendezvous.mu.Unlock()
	advance(600 * time.Millisecond)
	h.expectError(getRV(h, path, bearer(newToken)), http.StatusUnauthorized, errorCodeAuthFailed, "expired read token")
}

func TestRendezvousBundleExpiryAndTimeWindow(t *testing.T) {
	h := newHarness(t, nil)
	advance := freezeServerClock(h)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	nowMs := nowMsOf(h)
	boot := rvRandB64(16)
	path := rendezvousBundlePrefix + kp.hostIdentity

	expired := defaultPayload(kp, nowMs-61_000, 1, boot)
	expired.ExpiresAt = nowMs - 1
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, expired), nil), http.StatusBadRequest, "bundle-expired", "already expired")

	tooLong := defaultPayload(kp, nowMs, 1, boot)
	tooLong.ExpiresAt = nowMs + maxRendezvousWindowMs + 1
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, tooLong), nil), http.StatusBadRequest, "invalid-bundle", "window too long")

	future := defaultPayload(kp, nowMs+rendezvousSkewMs+1, 1, boot)
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, future), nil), http.StatusBadRequest, "invalid-bundle", "issuedAt beyond skew")

	skewOK := defaultPayload(kp, nowMs+rendezvousSkewMs, 1, boot)
	skewOK.ExpiresAt = nowMs + rendezvousSkewMs + 30_000
	res := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, skewOK), nil)
	h.expectStatus(res, http.StatusOK, "within 30s skew")
	token := res.body["readToken"].(string)

	advance(time.Duration(rendezvousSkewMs+30_001) * time.Millisecond)
	h.expectError(getRV(h, path, bearer(token)), http.StatusNotFound, "bundle-unavailable", "expired bundle unreadable")
}

func TestRendezvousSignatureAndIdentityChecks(t *testing.T) {
	h := newHarness(t, nil)
	freezeServerClock(h)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	otherKP := newRVKey(t)
	nowMs := nowMsOf(h)
	boot := rvRandB64(16)

	bodyOtherPath := signedPayloadBytes(t, kp, defaultPayload(kp, nowMs, 1, boot))
	h.expectError(putRV(h, otherKP.hostIdentity, testID, testSecret, bodyOtherPath, nil), http.StatusBadRequest, "invalid-bundle", "path identity mismatch")

	// Tampered candidate after signing -> bad signature.
	p := defaultPayload(kp, nowMs, 1, boot)
	signed := signBundleMap(t, kp.priv, payloadToMap(p))
	signed["candidates"].([]any)[0].(map[string]any)["origin"] = "ws://192.168.31.99:50813"
	tamperedRaw, _ := json.Marshal(signed)
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, tamperedRaw, nil), http.StatusForbidden, "bad-signature", "tampered candidate")

	// Tampered generation after signing -> bad signature.
	signedGen := signBundleMap(t, kp.priv, payloadToMap(p))
	signedGen["generation"] = 99
	tamperedGenRaw, _ := json.Marshal(signedGen)
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, tamperedGenRaw, nil), http.StatusForbidden, "bad-signature", "tampered generation")

	// Signature length != 64 bytes.
	shortSig, _ := json.Marshal(map[string]any{
		"version": 1, "hostIdentity": kp.hostIdentity, "hostPublicKey": kp.publicB64,
		"bootId": boot, "generation": 1, "issuedAt": nowMs, "expiresAt": nowMs + 60_000,
		"capabilities": []string{capabilityP2PV1}, "candidates": []any{}, "nonce": rvRandB64(16),
		"sig": base64.RawURLEncoding.EncodeToString(make([]byte, 63)),
	})
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, shortSig, nil), http.StatusForbidden, "bad-signature", "63-byte sig")

	// hostPublicKey hash does not match hostIdentity.
	pMismatch := defaultPayload(kp, nowMs, 1, boot)
	pMismatch.HostPublicKey = otherKP.publicB64
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, pMismatch), nil), http.StatusBadRequest, "invalid-bundle", "spki hash mismatch")

	// Non-P256 public key (P-384) rejected.
	priv384, err := ecdsa.GenerateKey(elliptic.P384(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	spki384, _ := x509.MarshalPKIXPublicKey(&priv384.PublicKey)
	h384 := sha256.Sum256(spki384)
	id384 := base64.RawURLEncoding.EncodeToString(h384[:])
	p384 := defaultPayload(kp, nowMs, 1, boot)
	p384.HostIdentity = id384
	p384.HostPublicKey = base64.RawURLEncoding.EncodeToString(spki384)
	h.expectError(putRV(h, id384, testID, testSecret, signedPayloadBytes(t, kp, p384), nil), http.StatusBadRequest, "invalid-bundle", "p384 key rejected")

	// Unknown top-level signed field is ignored and covered by JCS signature.
	pExtra := defaultPayload(kp, nowMs, 1, boot)
	pExtra.Extra = "signed-unknown-metadata"
	res := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, pExtra), nil)
	h.expectStatus(res, http.StatusOK, "extra signed field accepted")
}

func payloadToMap(p testBundlePayload) map[string]any {
	raw, _ := json.Marshal(p)
	m := map[string]any{}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	_ = dec.Decode(&m)
	return m
}

func TestRendezvousGenerationReplayAndEquivocation(t *testing.T) {
	h := newHarness(t, nil)
	freezeServerClock(h)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	nowMs := nowMsOf(h)
	boot := rvRandB64(16)
	path := rendezvousBundlePrefix + kp.hostIdentity

	p5 := defaultPayload(kp, nowMs, 5, boot)
	res := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p5), nil)
	h.expectStatus(res, http.StatusOK, "gen 5")
	readToken := res.body["readToken"].(string)

	conflict := defaultPayload(kp, nowMs, 5, boot)
	conflict.Candidates = []map[string]any{defaultRelayCandidate()}
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, conflict), nil), http.StatusConflict, "equivocation", "same gen diff content")
	p5otherNonce := p5
	p5otherNonce.Nonce = rvRandB64(16)
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p5otherNonce), nil), http.StatusConflict, "equivocation", "same gen different nonce")

	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, nowMs, 4, boot)), nil), http.StatusConflict, "generation-rollback", "rollback")
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, nowMs, 0, boot)), nil), http.StatusBadRequest, "invalid-bundle", "gen 0")

	replayPayload := defaultPayload(kp, nowMs, 6, boot)
	replayPayload.Nonce = p5.Nonce
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, replayPayload), nil), http.StatusConflict, "nonce-replayed", "reused nonce")

	// Idempotent resend of identical unsigned bundle (fresh randomized ECDSA sig) returns 200.
	idem := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p5), nil)
	h.expectStatus(idem, http.StatusOK, "idempotent resend")
	h.check(idem.body["generation"].(float64) == 5, "idempotent generation unchanged")
	g1 := getRV(h, path, bearer(readToken))
	h.check(g1.body["bundle"].(map[string]any)["nonce"] == p5.Nonce, "idempotent resend must not replace stored snapshot")

	// Advancing generation works and keeps read token valid.
	res6 := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, nowMs+2000, 6, boot)), nil)
	h.expectStatus(res6, http.StatusOK, "gen 6 ok")
	h.expectStatus(getRV(h, path, bearer(readToken)), http.StatusOK, "read token survives gen advance")

	// New bootId with generation 1 (reboot) replaces; nonce cache survives boot switch.
	newBoot := rvRandB64(16)
	h.expectStatus(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, nowMs+3000, 1, newBoot)), nil), http.StatusOK, "new bootId gen 1")
	// Cross-boot nonce replay is rejected.
	nShared := rvRandB64(16)
	bA := defaultPayload(kp, nowMs+5000, 2, newBoot)
	bA.Nonce = nShared
	h.expectStatus(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, bA), nil), http.StatusOK, "gen 2 bootA")
	bB := defaultPayload(kp, nowMs+6000, 1, rvRandB64(16))
	bB.Nonce = nShared
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, bB), nil), http.StatusConflict, "nonce-replayed", "cross-boot nonce reuse")
}

func TestRendezvousEnvelopeLimitsAndTLS(t *testing.T) {
	h := newHarness(t, nil)
	freezeServerClock(h)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	nowMs := nowMsOf(h)
	raw := signedPayloadBytes(t, kp, defaultPayload(kp, nowMs, 1, rvRandB64(16)))
	path := rendezvousBundlePrefix + kp.hostIdentity

	m405 := h.call(http.MethodPost, path, callOptions{body: string(raw)})
	h.expectError(m405, http.StatusMethodNotAllowed, "method-not-allowed", "POST method")

	// >32 KiB body (padded with spaces to remain valid JSON).
	big := strings.Repeat(" ", maxRendezvousBodyBytes) + string(raw)
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, []byte(big), nil), http.StatusRequestEntityTooLarge, "body-too-large", "oversize body")

	// Duplicate top-level key rejected (strict parser).
	dup := "{\"version\":1," + string(raw)[1:]
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, []byte(dup), nil), http.StatusBadRequest, "invalid-bundle", "duplicate version key")

	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, []byte{0xff, 0xfe, '{', '}'}, nil), http.StatusBadRequest, "invalid-bundle", "non-utf8")
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, []byte(`[]`), nil), http.StatusBadRequest, "invalid-bundle", "array body")

	compactRaw, err := json.Marshal(defaultPayload(kp, nowMs, 3, rvRandB64(16)))
	if err != nil {
		t.Fatalf("marshal compact bundle: %v", err)
	}
	nestedDup := strings.Replace(string(compactRaw), `"candidateId":"lan-cand-0001"`, `"candidateId":"lan-cand-0001","candidateId":"lan-cand-0001"`, 1)
	h.check(nestedDup != string(compactRaw), "nested duplicate injection did not match candidateId")
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, []byte(nestedDup), nil), http.StatusBadRequest, "invalid-bundle", "duplicate nested candidate key")
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, append(raw, []byte("{}")...), nil), http.StatusBadRequest, "invalid-bundle", "trailing json")

	// Non-loopback cleartext HTTP is refused even with valid lease credentials.
	req := httptest.NewRequest(http.MethodPut, path, bytes.NewReader(raw))
	req.RemoteAddr = "203.0.113.99:4567"
	req.Header.Set("X-Relay-Lease-Id", testID)
	req.Header.Set("Authorization", "Bearer "+testSecret)
	rec := httptest.NewRecorder()
	h.app.ServeHTTP(rec, req)
	if rec.Code != http.StatusForbidden || !strings.Contains(rec.Body.String(), "tls-required") {
		t.Fatalf("expected 403 tls-required, got %d %s", rec.Code, rec.Body.String())
	}

	// TLS-terminating loopback reverse proxy via X-Forwarded-Proto is accepted.
	freshRaw := signedPayloadBytes(t, kp, defaultPayload(kp, nowMs, 2, rvRandB64(16)))
	req2 := httptest.NewRequest(http.MethodPut, path, bytes.NewReader(freshRaw))
	req2.RemoteAddr = "127.0.0.1:4567"
	req2.Header.Set("X-Forwarded-Proto", "https")
	req2.Header.Set("X-Relay-Lease-Id", testID)
	req2.Header.Set("Authorization", "Bearer "+testSecret)
	rec2 := httptest.NewRecorder()
	h.app.ServeHTTP(rec2, req2)
	if rec2.Code != http.StatusOK {
		t.Fatalf("expected proxy https 200, got %d %s", rec2.Code, rec2.Body.String())
	}
}

func TestRendezvousCandidateValidation(t *testing.T) {
	h := newHarness(t, nil)
	freezeServerClock(h)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	boot := rvRandB64(16)

	wanHost := func() map[string]any {
		c := defaultLanCandidate()
		c["addressFamily"] = "ipv4"
		c["tier"] = 1
		c["origin"] = "wss://203.0.113.10:443"
		return c
	}
	quicCand := func() map[string]any {
		return map[string]any{
			"candidateId": "quic-cand-1", "candidateType": "server-reflexive",
			"addressFamily": "ipv4", "transport": "udp", "carrier": "quic",
			"tier": 2, "origin": "wss://203.0.113.10:443",
		}
	}

	type cCase struct {
		name string
		mut  func(c map[string]any)
		base func() map[string]any
		code string
	}
	cases := []cCase{
		{"lan labeled tier1", func(c map[string]any) { c["tier"] = 1 }, defaultLanCandidate, "invalid-candidate"},
		{"public labeled tier0", func(c map[string]any) { c["origin"] = "ws://203.0.113.10:50813"; c["tier"] = 0 }, defaultLanCandidate, "invalid-candidate"},
		{"public plain ws tier1", func(c map[string]any) { c["origin"] = "ws://203.0.113.10:8080"; c["tier"] = 1 }, defaultLanCandidate, "invalid-candidate"},
		{"loopback ipv4 published", func(c map[string]any) { c["origin"] = "ws://127.0.0.1:8080" }, defaultLanCandidate, "invalid-candidate"},
		{"loopback ipv6 published", func(c map[string]any) { c["origin"] = "ws://[::1]:8080"; c["addressFamily"] = "ipv6" }, defaultLanCandidate, "invalid-candidate"},
		{"wildcard 0.0.0.0", func(c map[string]any) { c["origin"] = "ws://0.0.0.0:8080" }, defaultLanCandidate, "invalid-candidate"},
		{"origin has path /ios/v1", func(c map[string]any) { c["origin"] = "ws://192.168.31.220:50813/ios/v1" }, defaultLanCandidate, "invalid-candidate"},
		{"origin trailing slash", func(c map[string]any) { c["origin"] = "ws://192.168.31.220:50813/" }, defaultLanCandidate, "invalid-candidate"},
		{"origin query token", func(c map[string]any) { c["origin"] = "ws://192.168.31.220:50813?token=secret" }, defaultLanCandidate, "invalid-candidate"},
		{"origin fragment", func(c map[string]any) { c["origin"] = "ws://192.168.31.220:50813#frag" }, defaultLanCandidate, "invalid-candidate"},
		{"origin userinfo", func(c map[string]any) { c["origin"] = "ws://u:p@192.168.31.220:50813" }, defaultLanCandidate, "invalid-candidate"},
		{"origin http scheme", func(c map[string]any) { c["origin"] = "http://192.168.31.220:50813" }, defaultLanCandidate, "invalid-candidate"},
		{"origin missing port", func(c map[string]any) { c["origin"] = "ws://192.168.31.220" }, defaultLanCandidate, "invalid-candidate"},
		{"origin port 0", func(c map[string]any) { c["origin"] = "ws://192.168.31.220:0" }, defaultLanCandidate, "invalid-candidate"},
		{"af ipv4 with ipv6 host", func(c map[string]any) { c["origin"] = "ws://[fd00::10]:8080" }, defaultLanCandidate, "invalid-candidate"},
		{"af any with ip literal", func(c map[string]any) { c["addressFamily"] = "any" }, defaultLanCandidate, "invalid-candidate"},
		{"af ipv6 with ipv4 host", func(c map[string]any) { c["addressFamily"] = "ipv6" }, defaultLanCandidate, "invalid-candidate"},
		{"udp websocket invalid", func(c map[string]any) { c["transport"] = "udp"; delete(c, "tcpMode") }, defaultLanCandidate, "invalid-candidate"},
		{"tcp quic invalid", func(c map[string]any) { c["carrier"] = "quic" }, defaultLanCandidate, "invalid-candidate"},
		{"udp quic with tcpMode passive", func(c map[string]any) { c["tcpMode"] = "passive" }, quicCand, "invalid-candidate"},
		{"simultaneous-open has no tier", func(c map[string]any) { c["tcpMode"] = "simultaneous-open" }, wanHost, "invalid-candidate"},
		{"server-reflexive tcp LAN not tier 0", func(c map[string]any) { c["candidateType"] = "server-reflexive" }, defaultLanCandidate, "invalid-candidate"},
		{"multicast ipv4 rejected", func(c map[string]any) { c["origin"] = "wss://224.0.0.1:443"; c["tier"] = 1 }, defaultLanCandidate, "invalid-candidate"},
		{"relay on private literal ip", func(c map[string]any) { c["origin"] = "wss://192.168.31.220:443" }, defaultRelayCandidate, "invalid-candidate"},
		{"candidate expiresAt beyond bundle", func(c map[string]any) { c["expiresAt"] = nowMsOf(h) + 600_000 }, defaultLanCandidate, "invalid-candidate"},
		{"candidateId too long", func(c map[string]any) { c["candidateId"] = strings.Repeat("a", 65) }, defaultLanCandidate, "invalid-candidate"},
		{"candidateId bad chars", func(c map[string]any) { c["candidateId"] = "bad id!" }, defaultLanCandidate, "invalid-candidate"},
	}
	for i, tc := range cases {
		c := tc.base()
		tc.mut(c)
		p := defaultPayload(kp, nowMsOf(h), int64(100+i), boot)
		p.Candidates = []map[string]any{c}
		res := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p), nil)
		h.expectError(res, http.StatusBadRequest, tc.code, tc.name)
	}

	// Duplicate candidateId and conflicting canonical tuple rejected.
	pDupID := defaultPayload(kp, nowMsOf(h), 500, boot)
	c1 := wanHost()
	c1["candidateId"] = pDupID.Candidates[0]["candidateId"].(string)
	pDupID.Candidates = append(pDupID.Candidates, c1)
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, pDupID), nil), http.StatusBadRequest, "invalid-candidate", "duplicate candidateId")

	pConfTuple := defaultPayload(kp, nowMsOf(h), 501, boot)
	cDup := defaultLanCandidate()
	cDup["candidateId"] = "different-id-same-tuple"
	pConfTuple.Candidates = []map[string]any{defaultLanCandidate(), cDup}
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, pConfTuple), nil), http.StatusBadRequest, "invalid-candidate", "conflicting dedup tuple")

	// 33 candidates exceed cap; 32 valid unique candidates accepted.
	pMany := defaultPayload(kp, nowMsOf(h), 502, boot)
	pMany.Candidates = make([]map[string]any, 33)
	for i := range pMany.Candidates {
		cc := defaultLanCandidate()
		cc["candidateId"] = fmt.Sprintf("cand-%d", i)
		cc["origin"] = fmt.Sprintf("ws://192.168.31.%d:50813", i+1)
		pMany.Candidates[i] = cc
	}
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, pMany), nil), http.StatusBadRequest, "too-many-candidates", "33 candidates")
	p32 := defaultPayload(kp, nowMsOf(h), 503, boot)
	p32.Candidates = pMany.Candidates[:32]
	res32 := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p32), nil)
	h.expectStatus(res32, http.StatusOK, "32 candidates ok")

	// Model-reserved tier 2 candidate is stored verbatim (client filters scheduling, not Rendezvous).
	pQUIC := defaultPayload(kp, nowMsOf(h), 504, boot)
	pQUIC.Candidates = []map[string]any{wanHost(), quicCand()}
	qToken := rvRandB64(24)
	resQ := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, pQUIC), map[string]string{"X-Rendezvous-Read-Token": qToken})
	h.expectStatus(resQ, http.StatusOK, "tier 2 model candidate stored")
	gQ := getRV(h, rendezvousBundlePrefix+kp.hostIdentity, bearer(qToken))
	gotCands := gQ.body["bundle"].(map[string]any)["candidates"].([]any)
	h.check(len(gotCands) == 2, "server must not silently drop model candidates from signed array")
}

func TestRendezvousCapabilityHonesty(t *testing.T) {
	h := newHarness(t, nil)
	freezeServerClock(h)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	boot := rvRandB64(16)
	badCaps := [][]string{
		{capabilityP2PV1, "transport.quic.v1"},
		{capabilityP2PV1, "transport.nat-hole-punch.v1"},
		{"frame.deflate.v1"},
		{},
		{capabilityP2PV1, capabilityP2PV1},
	}
	for i, caps := range badCaps {
		p := defaultPayload(kp, nowMsOf(h), int64(i+1), boot)
		p.Capabilities = caps
		res := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p), nil)
		h.expectError(res, http.StatusBadRequest, "invalid-capability", fmt.Sprintf("caps %v", caps))
	}
}

func TestRendezvousRateLimitsAndBoundedStorage(t *testing.T) {
	h := newHarness(t, nil)
	advance := freezeServerClock(h)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	boot := rvRandB64(16)

	// 30 publishes per minute per hostIdentity allowed (independent of claim 6/min limit).
	for g := int64(1); g <= 30; g++ {
		res := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, nowMsOf(h), g, boot)), nil)
		if res.status != http.StatusOK {
			t.Fatalf("publish %d failed: %d %s", g, res.status, res.raw)
		}
	}
	res31 := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, nowMsOf(h), 31, boot)), nil)
	h.expectError(res31, http.StatusTooManyRequests, errorCodeRateLimited, "31st publish limited")
	// Even from a different source IP, per-host limit applies.
	res31OtherIP := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, nowMsOf(h), 32, boot)), map[string]string{"X-Real-IP": "198.51.100.7", "X-Forwarded-Proto": "https"})
	h.expectError(res31OtherIP, http.StatusTooManyRequests, errorCodeRateLimited, "per-host limit across IPs")

	// Window resets after 60s.
	advance(61 * time.Second)
	pAfterWin := defaultPayload(kp, nowMsOf(h), 33, boot)
	resWin := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, pAfterWin), nil)
	h.expectStatus(resWin, http.StatusOK, "window reset")
	readToken := resWin.body["readToken"].(string)

	// Unauthenticated GET flood is rate limited per IP.
	h.app.rendezvous.mu.Lock()
	h.app.rendezvous.getIPLimit = 5
	h.app.rendezvous.mu.Unlock()
	// Fresh IP via X-Real-IP to isolate from earlier requests.
	for i := 0; i < 5; i++ {
		r := h.call(http.MethodGet, rendezvousBundlePrefix+kp.hostIdentity, callOptions{header: map[string]string{"X-Real-IP": "198.51.100.201", "X-Forwarded-Proto": "https", "Authorization": "Bearer wrong"}})
		h.expectError(r, http.StatusUnauthorized, errorCodeAuthFailed, fmt.Sprintf("pre-limit bad token %d", i))
	}
	r6 := h.call(http.MethodGet, rendezvousBundlePrefix+kp.hostIdentity, callOptions{header: map[string]string{"X-Real-IP": "198.51.100.201", "X-Forwarded-Proto": "https", "Authorization": "Bearer " + readToken}})
	h.expectError(r6, http.StatusTooManyRequests, errorCodeRateLimited, "6th IP-limited GET")

	// Bounded capacity: maxEntries evicts expired entries first and refuses unbounded new identities.
	h.app.rendezvous.mu.Lock()
	h.app.rendezvous.maxEntries = 1
	h.app.rendezvous.mu.Unlock()
	otherKey := newRVKey(t)
	pOther := defaultPayload(otherKey, nowMsOf(h), 1, rvRandB64(16))
	rFull := putRV(h, otherKey.hostIdentity, testID, testSecret, signedPayloadBytes(t, otherKey, pOther), map[string]string{"X-Real-IP": "198.51.100.50", "X-Forwarded-Proto": "https"})
	h.expectError(rFull, http.StatusTooManyRequests, errorCodeRateLimited, "full store rejects new identity")
	advance(61 * time.Second)
	// Previous bundle expired; sweep on next publish frees space (rate window also reset).
	pOther2 := defaultPayload(otherKey, nowMsOf(h), 2, rvRandB64(16))
	rSweep := putRV(h, otherKey.hostIdentity, testID, testSecret, signedPayloadBytes(t, otherKey, pOther2), map[string]string{"X-Real-IP": "198.51.100.50", "X-Forwarded-Proto": "https"})
	h.expectStatus(rSweep, http.StatusOK, "expired entry swept to make room")
}

func TestRendezvousCrossLeaseRateLimitIsolation(t *testing.T) {
	h := newHarness(t, nil)
	freezeServerClock(h)
	h.claimOK(testID, testSecret)
	h.claimOK(secondID, otherSecret)
	kp := newRVKey(t)
	boot := rvRandB64(16)
	path := rendezvousBundlePrefix + kp.hostIdentity

	res := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, nowMsOf(h), 1, boot)), nil)
	h.expectStatus(res, http.StatusOK, "initial victim publish")
	readToken := res.body["readToken"].(string)

	h.app.rendezvous.mu.Lock()
	h.app.rendezvous.pubHostLimit = 5
	h.app.rendezvous.getHostLimit = 5
	h.app.rendezvous.mu.Unlock()

	// A different valid lease cannot spend victim's host publish budget with bad bodies
	// or with valid victim-signed bundles (which fail lease binding before quota charge).
	for i := 0; i < 10; i++ {
		bad := putRV(h, kp.hostIdentity, secondID, otherSecret, []byte("{}"), nil)
		h.expectError(bad, http.StatusBadRequest, "invalid-bundle", "cross-lease garbage body")
	}
	for i := 0; i < 6; i++ {
		forged := defaultPayload(kp, nowMsOf(h), int64(100+i), rvRandB64(16))
		own := putRV(h, kp.hostIdentity, secondID, otherSecret, signedPayloadBytes(t, kp, forged), nil)
		h.expectError(own, http.StatusForbidden, "lease-mismatch", "cross-lease valid signature")
	}
	vNext := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, nowMsOf(h), 2, boot)), nil)
	h.expectStatus(vNext, http.StatusOK, "victim publish budget not starved")

	// Wrong-token GETs from other IPs do not consume victim's per-host read budget.
	for i := 0; i < 10; i++ {
		r := getRV(h, path, map[string]string{
			"X-Real-IP":         fmt.Sprintf("198.51.100.%d", 20+i),
			"X-Forwarded-Proto": "https",
			"Authorization":     "Bearer wrong-token",
		})
		h.expectError(r, http.StatusUnauthorized, errorCodeAuthFailed, "wrong token GET")
	}
	okFetch := getRV(h, path, bearer(readToken))
	h.expectStatus(okFetch, http.StatusOK, "victim read budget not starved")
}

func TestRendezvousCoexistsWithRelayBridge(t *testing.T) {
	h := newHarness(t, nil)
	freezeServerClock(h)
	c := h.attachOK(testID, testSecret)
	kp := newRVKey(t)
	res := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, nowMsOf(h), 1, rvRandB64(16))), nil)
	h.expectStatus(res, http.StatusOK, "publish while bridge attached")
	conn, open := h.openSocket(c, downstreamPath)
	defer conn.Close()
	c.sendControl(map[string]any{"t": "ws-close", "id": open.ID})
	// Release must evict both bridge instance and rendezvous bundle.
	putRel := h.call(http.MethodPost, releasePath, callOptions{body: map[string]any{"id": testID, "secret": testSecret}})
	h.expectStatus(putRel, http.StatusOK, "release coexist")
	h.expectError(getRV(h, rendezvousBundlePrefix+kp.hostIdentity, bearer(res.body["readToken"].(string))), http.StatusNotFound, "bundle-unavailable", "evicted on release")
}

func TestRendezvousSameGenerationIdempotencyAndRenewal(t *testing.T) {
	h := newHarness(t, nil)
	advance := freezeServerClock(h)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	boot := rvRandB64(16)
	nowMs := nowMsOf(h)
	path := rendezvousBundlePrefix + kp.hostIdentity

	p1 := defaultPayload(kp, nowMs, 7, boot)
	res1 := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p1), nil)
	h.expectStatus(res1, http.StatusOK, "gen 7 initial")
	readToken := res1.body["readToken"].(string)

	// Exact idempotent resend (fresh ECDSA sig and different whitespace) keeps stored snapshot.
	advance(5 * time.Second)
	idem := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p1), nil)
	h.expectStatus(idem, http.StatusOK, "exact idempotent resend")
	if _, leaked := idem.body["readToken"]; leaked {
		t.Fatalf("idempotent resend must not re-emit plaintext readToken: %s", idem.raw)
	}
	h.check(idem.body["expiresAt"].(float64) == float64(p1.ExpiresAt), "idempotent resend must not change expiresAt: %s", idem.raw)
	g0 := getRV(h, path, bearer(readToken))
	h.expectStatus(g0, http.StatusOK, "fetch after idempotent resend")
	h.check(g0.body["bundle"].(map[string]any)["nonce"] == p1.Nonce && g0.body["bundle"].(map[string]any)["expiresAt"].(float64) == float64(p1.ExpiresAt), "idempotent resend overwrote stored bundle")

	// Same-generation renewal: only expiresAt extends, nonce rotates, readToken rotates.
	advance(5 * time.Second)
	pRenew := p1
	pRenew.Nonce = rvRandB64(16)
	pRenew.ExpiresAt = p1.ExpiresAt + 30_000
	rotToken := rvRandB64(24)
	resRenew := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, pRenew), map[string]string{"X-Rendezvous-Read-Token": rotToken})
	h.expectStatus(resRenew, http.StatusOK, "same-generation renewal")
	h.check(resRenew.body["generation"].(float64) == 7 && resRenew.body["expiresAt"].(float64) == float64(pRenew.ExpiresAt), "renewal returned wrong gen/expiresAt: %s", resRenew.raw)
	h.check(resRenew.body["readToken"] == rotToken, "renewal must echo rotated readToken: %s", resRenew.raw)
	h.expectError(getRV(h, path, bearer(readToken)), http.StatusUnauthorized, errorCodeAuthFailed, "old readToken invalid after renewal rotation")

	g1 := getRV(h, path, bearer(rotToken))
	h.expectStatus(g1, http.StatusOK, "fetch renewed bundle")
	bundle1 := g1.body["bundle"].(map[string]any)
	h.check(bundle1["nonce"] == pRenew.Nonce && bundle1["expiresAt"].(float64) == float64(pRenew.ExpiresAt) && bundle1["issuedAt"].(float64) == float64(p1.IssuedAt), "renewed bundle fields mismatch: %s", g1.raw)
	gotCands := bundle1["candidates"].([]any)
	h.check(len(gotCands) == 2 && gotCands[0].(map[string]any)["origin"] == "ws://192.168.31.220:50813", "renewal altered candidates: %v", gotCands)
	remarshaled, err := json.Marshal(bundle1)
	if err != nil {
		t.Fatalf("marshal renewed bundle: %v", err)
	}
	if _, rvErr := parseAndVerifyBundle(remarshaled, kp.hostIdentity, nowMsOf(h)); rvErr != nil {
		t.Fatalf("renewed bundle failed signature/field verification: %+v", rvErr)
	}

	// Subsequent renewal without custom header keeps current readToken and extends expiresAt.
	advance(5 * time.Second)
	pRenew2 := pRenew
	pRenew2.Nonce = rvRandB64(16)
	pRenew2.ExpiresAt = p1.ExpiresAt + 45_000
	resRenew2 := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, pRenew2), nil)
	h.expectStatus(resRenew2, http.StatusOK, "second renewal")
	if _, leaked := resRenew2.body["readToken"]; leaked {
		t.Fatalf("renewal without custom header must not emit plaintext readToken: %s", resRenew2.raw)
	}
	g2 := getRV(h, path, bearer(rotToken))
	h.expectStatus(g2, http.StatusOK, "fetch second renewal with existing token")
	h.check(g2.body["bundle"].(map[string]any)["expiresAt"].(float64) == float64(pRenew2.ExpiresAt), "second renewal expiresAt mismatch: %s", g2.raw)

	// Higher generation still replaces and lower generation still rolls back.
	res8 := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, nowMsOf(h), 8, boot)), nil)
	h.expectStatus(res8, http.StatusOK, "higher gen replaces after renewal")
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, nowMsOf(h), 7, boot)), nil), http.StatusConflict, "generation-rollback", "rollback after renewal")
}

func TestRendezvousSameGenerationRenewalRejections(t *testing.T) {
	h := newHarness(t, nil)
	advance := freezeServerClock(h)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	boot := rvRandB64(16)
	nowMs := nowMsOf(h)
	path := rendezvousBundlePrefix + kp.hostIdentity

	p1 := defaultPayload(kp, nowMs, 3, boot)
	e0 := p1.ExpiresAt
	res1 := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p1), nil)
	h.expectStatus(res1, http.StatusOK, "initial gen 3")
	readToken := res1.body["readToken"].(string)

	newRenewal := func() testBundlePayload {
		p := p1
		p.Nonce = rvRandB64(16)
		p.ExpiresAt = e0 + 15_000
		return p
	}

	equivocationCases := []struct {
		name string
		mut  func(*testBundlePayload)
	}{
		{"candidate origin changed", func(p *testBundlePayload) {
			c := defaultLanCandidate()
			c["origin"] = "ws://192.168.31.99:50813"
			p.Candidates = []map[string]any{c, defaultRelayCandidate()}
		}},
		{"candidate set shrunk", func(p *testBundlePayload) {
			p.Candidates = []map[string]any{defaultRelayCandidate()}
		}},
		{"candidate optional expiresAt added", func(p *testBundlePayload) {
			c := defaultLanCandidate()
			c["expiresAt"] = p.ExpiresAt
			p.Candidates = []map[string]any{c, defaultRelayCandidate()}
		}},
		{"capabilities changed", func(p *testBundlePayload) {
			p.Capabilities = []string{capabilityP2PV1, "transport.extra.v1"}
		}},
		{"extra signed field changed", func(p *testBundlePayload) {
			p.Extra = "renewal-changed-extra"
		}},
		{"expiresAt shortened", func(p *testBundlePayload) {
			p.ExpiresAt = e0 - 10_000
		}},
		{"expiresAt unchanged with new nonce", func(p *testBundlePayload) {
			p.ExpiresAt = e0
		}},
	}
	for _, tc := range equivocationCases {
		p := newRenewal()
		tc.mut(&p)
		extra := map[string]string{"X-Rendezvous-Read-Token": rvRandB64(24)}
		h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p), extra), http.StatusConflict, "equivocation", tc.name)
		if custom := extra["X-Rendezvous-Read-Token"]; custom != "" {
			h.expectError(getRV(h, path, bearer(custom)), http.StatusUnauthorized, errorCodeAuthFailed, tc.name+": rejected renewal must not rotate token")
		}
	}

	// Nonce replay on same-generation renewal reusing initial nonce.
	replayOrig := newRenewal()
	replayOrig.Nonce = p1.Nonce
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, replayOrig), nil), http.StatusConflict, "nonce-replayed", "renewal reusing initial nonce")

	// Accept one valid renewal, then replay both current and older nonces.
	validRenew := newRenewal()
	resV := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, validRenew), nil)
	h.expectStatus(resV, http.StatusOK, "valid renewal after rejections")

	replayCurrent := newRenewal()
	replayCurrent.ExpiresAt = e0 + 20_000
	replayCurrent.Nonce = validRenew.Nonce
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, replayCurrent), nil), http.StatusConflict, "nonce-replayed", "renewal reusing current nonce")

	replayOlder := newRenewal()
	replayOlder.ExpiresAt = e0 + 25_000
	replayOlder.Nonce = p1.Nonce
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, replayOlder), nil), http.StatusConflict, "nonce-replayed", "renewal reusing superseded nonce")

	// Stored snapshot and original readToken remain the valid renewal's values.
	g := getRV(h, path, bearer(readToken))
	h.expectStatus(g, http.StatusOK, "original readToken survives rejected renewals")
	got := g.body["bundle"].(map[string]any)
	h.check(got["nonce"] == validRenew.Nonce && got["expiresAt"].(float64) == float64(validRenew.ExpiresAt), "rejected renewals altered stored snapshot: %s", g.raw)

	// Reasonable issuedAt refresh is allowed on same-generation renewal alongside extended expiresAt.
	advance(20 * time.Second)
	pIssued := newRenewal()
	pIssued.IssuedAt = nowMsOf(h)
	pIssued.ExpiresAt = pIssued.IssuedAt + 90_000
	resIssued := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, pIssued), nil)
	h.expectStatus(resIssued, http.StatusOK, "same-generation renewal with refreshed issuedAt")
	gIssued := getRV(h, path, bearer(readToken))
	h.expectStatus(gIssued, http.StatusOK, "fetch bundle after issuedAt refresh")
	gotIssued := gIssued.body["bundle"].(map[string]any)
	h.check(gotIssued["issuedAt"].(float64) == float64(pIssued.IssuedAt) && gotIssued["expiresAt"].(float64) == float64(pIssued.ExpiresAt) && gotIssued["nonce"] == pIssued.Nonce, "refreshed issuedAt bundle not stored: %s", gIssued.raw)

	// Window and skew validation still reject unreasonable issuedAt values.
	pFuture := newRenewal()
	pFuture.IssuedAt = nowMsOf(h) + rendezvousSkewMs + 1
	pFuture.ExpiresAt = pFuture.IssuedAt + 60_000
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, pFuture), nil), http.StatusBadRequest, "invalid-bundle", "refreshed issuedAt beyond skew must fail window check")

	pTooLong := newRenewal()
	pTooLong.IssuedAt = nowMsOf(h)
	pTooLong.ExpiresAt = pTooLong.IssuedAt + maxRendezvousWindowMs + 1
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, pTooLong), nil), http.StatusBadRequest, "invalid-bundle", "window over 120s must fail window check")
}

func TestRendezvousSameGenerationRepeatedIssuedAtRenewals(t *testing.T) {
	h := newHarness(t, nil)
	advance := freezeServerClock(h)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	boot := rvRandB64(16)
	nowMs := nowMsOf(h)
	path := rendezvousBundlePrefix + kp.hostIdentity

	p := defaultPayload(kp, nowMs, 5, boot)
	res0 := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p), nil)
	h.expectStatus(res0, http.StatusOK, "initial gen 5")
	readToken := res0.body["readToken"].(string)

	// Five consecutive same-generation renewals span 200s, well past the initial 60s expiry and
	// the 120s cap measured from the original issuedAt; refreshing issuedAt keeps each window valid.
	prevExpiresAt := p.ExpiresAt
	for i := 1; i <= 5; i++ {
		advance(40 * time.Second)
		curNow := nowMsOf(h)
		next := p
		next.Nonce = rvRandB64(16)
		next.IssuedAt = curNow
		window := int64(90_000)
		if i == 5 {
			window = maxRendezvousWindowMs
		}
		next.ExpiresAt = curNow + window

		var extra map[string]string
		if i == 3 {
			readToken = rvRandB64(24)
			extra = map[string]string{"X-Rendezvous-Read-Token": readToken}
		}
		res := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, next), extra)
		h.expectStatus(res, http.StatusOK, fmt.Sprintf("consecutive same-generation renewal %d", i))
		h.check(res.body["generation"].(float64) == 5 && res.body["expiresAt"].(float64) == float64(next.ExpiresAt), "renewal %d returned wrong gen/expiresAt: %s", i, res.raw)
		if next.ExpiresAt <= prevExpiresAt {
			t.Fatalf("renewal %d did not strictly extend expiresAt: %d -> %d", i, prevExpiresAt, next.ExpiresAt)
		}
		prevExpiresAt = next.ExpiresAt
		p = next

		g := getRV(h, path, bearer(readToken))
		h.expectStatus(g, http.StatusOK, fmt.Sprintf("fetch after consecutive renewal %d", i))
		bundle := g.body["bundle"].(map[string]any)
		h.check(bundle["nonce"] == next.Nonce && bundle["issuedAt"].(float64) == float64(next.IssuedAt) && bundle["expiresAt"].(float64) == float64(next.ExpiresAt), "renewal %d stored unexpected bundle: %s", i, g.raw)
		remarshaled, err := json.Marshal(bundle)
		if err != nil {
			t.Fatalf("marshal renewed bundle %d: %v", i, err)
		}
		if _, rvErr := parseAndVerifyBundle(remarshaled, kp.hostIdentity, nowMsOf(h)); rvErr != nil {
			t.Fatalf("renewal %d failed signature/window verification: %+v", i, rvErr)
		}
	}
}
