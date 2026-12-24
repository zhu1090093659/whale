package api

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	cryptorand "crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"encoding/pem"
	"io"
	"math/rand/v2"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
	"unicode/utf16"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/netutil"
)

// PF-14: UTF-16 oracle equivalence across random ASCII, 2B/3B BMP, 4B astral emoji, invalid UTF-8, and chunk boundaries.
func TestPropertyPF14_UTF16OracleAndChunkBoundaries(t *testing.T) {
	t.Parallel()
	rng := rand.New(rand.NewPCG(1401, 1402))
	alphabet := []string{
		"a", "Z", "0", " ", "{", "}", "\"", "é", "ü", "Ω", "д", "中", "文", "测", "试", "€", "\ufffd",
		"😀", "🚀", "🧪", "𝄞", "\x80", "\xc0", "\xe0", "\xe0\x80", "\xed\xa0\x80", "\xf0\x9f", "\xf0\x9f\x98", "\xff",
	}
	chunkSizes := []int{1, 2, 3, 4, 7, 13, 64, readJSONChunkBytes}

	for trial := 0; trial < 300; trial++ {
		var buf bytes.Buffer
		for i, n := 0, rng.IntN(80); i < n; i++ {
			buf.WriteString(alphabet[rng.IntN(len(alphabet))])
		}
		raw := buf.Bytes()
		oracle := len(utf16.Encode([]rune(string(raw))))
		for _, limit := range []int{0, 1, oracle - 1, oracle, oracle + 1} {
			if limit < 0 {
				continue
			}
			want := oracle > limit
			if got := utf16UnitsExceed(raw, limit); got != want {
				t.Fatalf("trial %d limit=%d: got=%v want=%v (units=%d)", trial, limit, got, want, oracle)
			}
			cs, counter, exceeded := chunkSizes[rng.IntN(len(chunkSizes))], utf16Counter{limit: limit}, false
			for off := 0; off < len(raw); off += cs {
				if counter.feed(raw[off:min(off+cs, len(raw))]) {
					exceeded = true
					break
				}
			}
			if !exceeded && counter.finish() {
				exceeded = true
			}
			if exceeded != want {
				t.Fatalf("trial %d chunk=%d limit=%d: streaming=%v want=%v", trial, cs, limit, exceeded, want)
			}
		}
	}
}

// PF-15: api.clientIP == netutil.ClientIP, auth precedes rate limit, monotonic fixed-window across NTP rollback.
func TestPropertyPF15_ClientIPMatchesSharedAndAuthBeforeRateLimitAndMonotonicWindow(t *testing.T) {
	t.Parallel()
	rng := rand.New(rand.NewPCG(1503, 1504))
	remotes := []string{"127.0.0.1:4010", "127.0.0.5:80", "[::1]:4010", "[::ffff:127.0.0.1]:9000", "203.0.113.9:4010", "[2001:db8::5]:443", ""}
	for i := 0; i < 200; i++ {
		req := &http.Request{RemoteAddr: remotes[rng.IntN(len(remotes))], Header: http.Header{}}
		if rng.IntN(2) == 0 {
			req.Header.Set("X-Real-IP", "198.51.100."+itoaForTest(rng.IntN(250)))
		}
		if rng.IntN(2) == 0 {
			req.Header.Set("X-Forwarded-For", "10.0.0."+itoaForTest(rng.IntN(250))+", 203.0.113."+itoaForTest(rng.IntN(250)))
		}
		if rng.IntN(2) == 0 {
			req.Header.Set("CF-Connecting-IP", "192.0.2."+itoaForTest(rng.IntN(250)))
		}
		if got, want := clientIP(req), netutil.ClientIP(req); got != want {
			t.Fatalf("clientIP=%q != netutil.ClientIP=%q", got, want)
		}
	}

	h := newHarness(t, nil)
	tok, _ := h.signedInUser("pf15-user")
	for i := 0; i < tokenPerToken+10; i++ {
		h.expectError(h.call(http.MethodGet, "/v1/me", callOptions{token: "invalid-token-" + itoaForTest(i)}), http.StatusUnauthorized, "unauthorized", "invalid")
	}
	h.expectStatus(h.call(http.MethodGet, "/v1/me", callOptions{token: tok}), http.StatusOK, "valid untouched")

	nowSec := int64(1_700_000_000)
	lim := newMemoryRateLimiter(func() time.Time { return time.Unix(nowSec, 0) })
	for i := 0; i < 5; i++ {
		if ok, err := lim.take("mono", 5, 60); err != nil || !ok {
			t.Fatalf("take %d failed: %v %v", i+1, ok, err)
		}
	}
	if ok, _ := lim.take("mono", 5, 60); ok {
		t.Fatal("6th take must deny")
	}
	for _, delta := range []int64{-1, -60, -3600, -86400} {
		nowSec = 1_700_000_000 + delta
		if ok, _ := lim.take("mono", 5, 60); ok {
			t.Fatalf("backward jump %d reset window", delta)
		}
	}
	nowSec = 1_700_000_060
	if ok, _ := lim.take("mono", 5, 60); !ok {
		t.Fatal("next window must allow")
	}
}

// PF-16: Concurrent JWKS storm <= 1 fetch, x5c depths 0..20 + non-CA rejection, fixed assertionIssuer, non-swallowed DB errors.
func TestPropertyPF16_JWKSStormX5CAssertionIssuerAndWriteErrors(t *testing.T) {
	t.Parallel()
	rng := rand.New(rand.NewPCG(1601, 1602))
	h := newHarness(t, nil)
	h.signedInUser("pf16-warm")
	before := jwksHits(h)
	var wg sync.WaitGroup
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			bad := h.apple.sign(t, appleClaims(map[string]any{"sub": "storm", "nonce": "n"}), map[string]any{"kid": "unknown-kid-" + itoaForTest(i)})
			if st, err := postAppleToken(h, bad, "n"); err != nil || (st != http.StatusUnauthorized && st != http.StatusTooManyRequests) {
				t.Errorf("worker %d: st=%d err=%v", i, st, err)
			}
		}(i)
	}
	wg.Wait()
	if delta := jwksHits(h) - before; delta > 1 {
		t.Fatalf("storm fetched %d times, want <= 1", delta)
	}

	payload := transactionPayload(testPlusProduct, map[string]any{"appAccountToken": "00000000-0000-4000-8000-000000000000"})
	for _, depth := range []int{0, 1, 2, 3, 4, 5, 10, 20} {
		if depth == 0 {
			if _, err := verifySignedPayload(newTestChain(t).signWithX5C(t, payload, []string{}, false), nil); err == nil {
				t.Fatal("empty x5c must fail")
			}
			continue
		}
		chain, x5c := newChainOfDepth(t, depth)
		roots := appleTrustAnchors([]string{base64.StdEncoding.EncodeToString(chain.rootDER)})
		_, err := verifySignedPayload(chain.signWithX5C(t, payload, x5c, false), roots)
		if (depth <= maxChainCertificates) != (err == nil) {
			t.Fatalf("depth %d: err=%v", depth, err)
		}
	}

	rootCert, rootDER, rootKey := mkTestCert(t, 1, "Root", true, x509.KeyUsageCertSign, nil, nil)
	nonCACert, nonCADER, nonCAKey := mkTestCert(t, 2, "NotCA", false, x509.KeyUsageDigitalSignature, rootCert, rootKey)
	_, leafDER, leafKey := mkTestCert(t, 3, "Leaf", false, x509.KeyUsageDigitalSignature, nonCACert, nonCAKey)
	badChain := &testChain{rootDER: rootDER, intermediateDER: nonCADER, leafDER: leafDER, leafKey: leafKey}
	if _, err := verifySignedPayload(badChain.sign(t, payload, jwsOptions{includeRoot: true}), []*x509.Certificate{rootCert}); err == nil {
		t.Fatal("non-CA intermediate must fail")
	}

	fixedOrigin := "https://accounts.whale.fixed"
	aKey := newAssertionKey(t, "pf16-kid")
	hFixed := newHarness(t, func(cfg *config.Config) { cfg.AccountServiceOrigin = &fixedOrigin; cfg.AssertionKeyJWK = aKey.env })
	hosts := []string{"evil.example", "127.0.0.1:9999", "[::1]:8080", "spoof.attacker.test", "accounts.whale.fixed:443"}
	for i := 0; i < 20; i++ {
		req := httptest.NewRequest(http.MethodPost, "/v1/auth/assertion", nil)
		req.Host = hosts[rng.IntN(len(hosts))]
		if iss, err := hFixed.app.assertionIssuer(req); err != nil || iss != fixedOrigin {
			t.Fatalf("Host=%q => iss=%q err=%v", req.Host, iss, err)
		}
	}

	hClosed := newHarness(t, nil)
	tok, _ := hClosed.signedInUser("pf16-closed")
	_ = hClosed.store.Close()
	for _, tc := range []struct {
		m, p string
		b    any
	}{
		{http.MethodPost, "/v1/auth/signout", nil},
		{http.MethodDelete, "/v1/account", nil},
		{http.MethodPost, "/v1/pairing/vault", map[string]any{"ciphertext": "abc", "nonce": "AAAAAAAAAAAAAAAA", "keyId": "deadbeef"}},
	} {
		hClosed.expectStatus(hClosed.call(tc.m, tc.p, callOptions{token: tok, json: tc.b}), http.StatusInternalServerError, tc.m+" "+tc.p)
	}
}

// PF-17: PEM paste deformations, out-of-order PairingVaultStamp max & null empty vault, and admin cookie roundtrip.
func TestPropertyPF17_PEMDeformationsVaultStampAndAdminCookie(t *testing.T) {
	t.Parallel()
	rng := rand.New(rand.NewPCG(1701, 1702))
	key, _ := ecdsa.GenerateKey(elliptic.P256(), cryptorand.Reader)
	der, _ := x509.MarshalPKCS8PrivateKey(key)
	canonical := string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}))
	rawB64 := base64.StdEncoding.EncodeToString(der)
	for i, sample := range []string{
		canonical, strings.ReplaceAll(canonical, "\n", `\n`), strings.ReplaceAll(canonical, "\n", "\r\n"),
		strings.ReplaceAll(canonical, "\n", `\r\n`), "\"" + strings.ReplaceAll(canonical, "\n", `\n`) + "\"",
		"  \t\n" + canonical + "\n  ", "-----BEGIN PRIVATE KEY-----" + rawB64 + "-----END PRIVATE KEY-----", rawB64,
	} {
		if parsed, err := importP8PrivateKey(sample); err != nil || parsed.D.Cmp(key.D) != 0 {
			t.Fatalf("deformation %d failed: %v", i, err)
		}
	}
	for _, corrupt := range []string{"", "not-base64!!!", "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----"} {
		if _, err := importP8PrivateKey(corrupt); err == nil {
			t.Fatalf("corrupt %q must fail", corrupt)
		}
	}

	h := newHarness(t, nil)
	tok, user := h.signedInUser("pf17-vault")
	uid := user["id"].(string)
	if r := h.call(http.MethodGet, "/v1/me", callOptions{token: tok}); r.body["pairingVault"] != nil {
		t.Fatalf("empty vault must be null: %v", r.body["pairingVault"])
	}
	var maxStamp int64
	for i := 0; i < 12; i++ {
		st := int64(1_700_000_000) + rng.Int64N(100_000)
		maxStamp = max(maxStamp, st)
		h.execSQL("INSERT INTO pairing_vaults (user_id, host_id, ciphertext, nonce, key_id, updated_at) VALUES (?, ?, 'ct', 'AAAAAAAAAAAAAAAA', 'deadbeef', ?)", uid, "host-"+itoaForTest(i), st)
	}
	if got, err := h.store.PairingVaultStamp(context.Background(), uid); err != nil || got == nil || *got != maxStamp {
		t.Fatalf("stamp=%v err=%v want=%d", got, err, maxStamp)
	}
	meFull := h.call(http.MethodGet, "/v1/me", callOptions{token: tok})
	if int64(meFull.body["pairingVault"].(map[string]any)["updatedAt"].(float64)) != maxStamp {
		t.Fatalf("me stamp=%v want=%d", meFull.body["pairingVault"], maxStamp)
	}

	hAdmin := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	_, target := hAdmin.signedInUser("pf17-admin-target")
	tid := target["id"].(string)
	jar, _ := cookiejar.New(nil)
	client := &http.Client{Jar: jar, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	r1, err := client.Get(hAdmin.server.URL + "/admin?token=" + testAdminToken)
	if err != nil || r1.StatusCode != http.StatusOK {
		t.Fatalf("admin login: %v", err)
	}
	_, _ = io.Copy(io.Discard, r1.Body)
	_ = r1.Body.Close()
	req, _ := http.NewRequest(http.MethodPost, hAdmin.server.URL+"/admin/users/"+tid+"/tier", strings.NewReader("tier=pro"))
	req.Header.Set("content-type", "application/x-www-form-urlencoded")
	r2, err := client.Do(req)
	if err != nil || r2.StatusCode != http.StatusSeeOther {
		t.Fatalf("admin cookie POST: %v", err)
	}
	_, _ = io.Copy(io.Discard, r2.Body)
	_ = r2.Body.Close()
	if ent, ok, err := hAdmin.store.LoadEntitlement(context.Background(), tid); err != nil || !ok || ent.Tier != "pro" || ent.Source != "admin" {
		t.Fatalf("entitlement mismatch: %+v %v", ent, err)
	}
}
