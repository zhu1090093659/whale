package api

import (
	"context"
	"crypto"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"math"
	"math/big"
	"net/http"
	"strings"
	"sync"
	"time"
)

const (
	jwksTTL           = 3600
	jwksForceInterval = 60
	clockSkew         = 300
	minInt64Float     = -9223372036854775808.0
	maxInt64Bound     = 9223372036854775808.0
)

// errJWKSRetryable signals kid miss or RSA signature mismatch (only trigger for forced JWKS refresh, CE-02).
var errJWKSRetryable = errors.New("jwks key or signature mismatch")

type jwk struct {
	Kty string `json:"kty"`
	Kid string `json:"kid"`
	Alg string `json:"alg"`
	Use string `json:"use"`
	N   string `json:"n"`
	E   string `json:"e"`
	Crv string `json:"crv"`
	X   string `json:"x"`
	Y   string `json:"y"`
}

type jwkSet struct {
	Keys []jwk `json:"keys"`
}

type jwksCache struct {
	url           string
	client        *http.Client
	ttl           int64
	forceInterval int64
	now           func() time.Time

	mu         sync.Mutex
	set        *jwkSet
	fetchedAt  int64
	forcedAt   int64
	generation uint64
	fetchMu    sync.Mutex
}

func (c *jwksCache) currentTime() int64 {
	if c.now != nil {
		return c.now().Unix()
	}
	return time.Now().Unix()
}

func (c *jwksCache) fetch(ctx context.Context, force bool) (*jwkSet, error) {
	c.mu.Lock()
	gen := c.generation
	if !force && c.set != nil && c.currentTime()-c.fetchedAt < c.ttl {
		set := c.set
		c.mu.Unlock()
		return set, nil
	}
	c.mu.Unlock()

	c.fetchMu.Lock()
	defer c.fetchMu.Unlock()

	now := c.currentTime()
	c.mu.Lock()
	if (c.generation != gen || (!force && now-c.fetchedAt < c.ttl)) && c.set != nil {
		set := c.set
		c.mu.Unlock()
		return set, nil
	}
	if force {
		if c.set != nil && now-c.forcedAt < c.forceInterval {
			set := c.set
			c.mu.Unlock()
			return set, nil
		}
		c.forcedAt = now
	}
	c.mu.Unlock()

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.url, nil)
	if err != nil {
		return nil, apiError(http.StatusBadGateway, "jwks_unavailable")
	}
	req.Header.Set("accept", "application/json")
	resp, err := c.client.Do(req)
	if err != nil {
		return nil, apiError(http.StatusBadGateway, "jwks_unavailable")
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		return nil, apiError(http.StatusBadGateway, "jwks_unavailable")
	}
	var set jwkSet
	if json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&set) != nil {
		return nil, apiError(http.StatusBadGateway, "jwks_invalid")
	}
	c.mu.Lock()
	c.set, c.fetchedAt = &set, now
	c.generation++
	c.mu.Unlock()
	return &set, nil
}

type decodedJWS struct {
	Header, Claims map[string]any
	SigningInput   string
	Signature      []byte
}

func decodeJWS(token string) (decodedJWS, error) {
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return decodedJWS{}, apiError(http.StatusBadRequest, "malformed_jws")
	}
	hb, err1 := decodeBase64URL(parts[0])
	cb, err2 := decodeBase64URL(parts[1])
	sig, err3 := decodeBase64URL(parts[2])
	var hdr, claims map[string]any
	if err1 != nil || err2 != nil || err3 != nil || json.Unmarshal(hb, &hdr) != nil || json.Unmarshal(cb, &claims) != nil {
		return decodedJWS{}, apiError(http.StatusBadRequest, "malformed_jws")
	}
	return decodedJWS{Header: hdr, Claims: claims, SigningInput: parts[0] + "." + parts[1], Signature: sig}, nil
}

func decodeBase64URL(v string) ([]byte, error) {
	if b, err := base64.RawURLEncoding.DecodeString(v); err == nil {
		return b, nil
	}
	return base64.URLEncoding.DecodeString(v)
}

func verifyAppleJWT(token string, set *jwkSet, issuer, audience string) (map[string]any, error) {
	d, err := decodeJWS(token)
	if err != nil {
		return nil, err
	}
	if alg, _ := d.Header["alg"].(string); alg != "RS256" {
		return nil, apiError(http.StatusUnauthorized, "unauthorized")
	}
	kid, _ := d.Header["kid"].(string)
	cands := set.Keys
	if kid != "" {
		cands = nil
		for _, k := range set.Keys {
			if k.Kid == kid {
				cands = append(cands, k)
			}
		}
	}
	if len(cands) == 0 {
		return nil, errJWKSRetryable
	}
	digest := sha256.Sum256([]byte(d.SigningInput))
	verified := false
	for _, k := range cands {
		if pub, err := rsaPublicKeyFromJWK(k); err == nil && rsa.VerifyPKCS1v15(pub, crypto.SHA256, digest[:], d.Signature) == nil {
			verified = true
			break
		}
	}
	if !verified {
		return nil, errJWKSRetryable
	}
	now := time.Now().Unix()
	if iss, _ := d.Claims["iss"].(string); iss != issuer || !audienceMatches(d.Claims["aud"], audience) {
		return nil, apiError(http.StatusUnauthorized, "unauthorized")
	}
	if exp, ok := numericClaim(d.Claims["exp"]); !ok || exp <= now {
		return nil, apiError(http.StatusUnauthorized, "unauthorized")
	}
	if iat, ok := numericClaim(d.Claims["iat"]); ok && iat > now+clockSkew {
		return nil, apiError(http.StatusUnauthorized, "unauthorized")
	}
	if nbf, ok := numericClaim(d.Claims["nbf"]); ok && nbf > now+clockSkew {
		return nil, apiError(http.StatusUnauthorized, "unauthorized")
	}
	return d.Claims, nil
}

func rsaPublicKeyFromJWK(k jwk) (*rsa.PublicKey, error) {
	if k.Kty != "RSA" {
		return nil, errors.New("not an RSA JWK")
	}
	mod, err := decodeBase64URL(k.N)
	if err != nil || len(mod) == 0 {
		return nil, errors.New("bad RSA modulus")
	}
	eb, err := decodeBase64URL(k.E)
	if err != nil || len(eb) == 0 || len(eb) > 4 {
		return nil, errors.New("bad RSA exponent")
	}
	exp := 0
	for _, b := range eb {
		exp = exp<<8 | int(b)
	}
	if exp < 2 {
		return nil, errors.New("bad RSA exponent")
	}
	return &rsa.PublicKey{N: new(big.Int).SetBytes(mod), E: exp}, nil
}

func audienceMatches(v any, audience string) bool {
	if s, ok := v.(string); ok {
		return s == audience
	}
	if list, ok := v.([]any); ok {
		for _, item := range list {
			if s, ok := item.(string); ok && s == audience {
				return true
			}
		}
	}
	return false
}

// numericClaim safely converts finite in-range float64 JSON numbers to int64 (GO-09).
func numericClaim(v any) (int64, bool) {
	n, ok := v.(float64)
	if !ok || math.IsNaN(n) || math.IsInf(n, 0) || n < minInt64Float || n >= maxInt64Bound {
		return 0, false
	}
	return int64(n), true
}

func (s *Server) verifyAppleIdentityToken(ctx context.Context, token, nonce string) (map[string]any, error) {
	claims, err := s.verifyAppleTokenWithJWKS(ctx, token, false)
	if err != nil {
		if !errors.Is(err, errJWKSRetryable) {
			return nil, apiError(http.StatusUnauthorized, "unauthorized")
		}
		if claims, err = s.verifyAppleTokenWithJWKS(ctx, token, true); err != nil {
			return nil, apiError(http.StatusUnauthorized, "unauthorized")
		}
	}
	claimNonce, _ := fieldString(claims, "nonce")
	if claimNonce != nonce && claimNonce != sha256Hex(nonce) {
		return nil, apiError(http.StatusUnauthorized, "unauthorized")
	}
	return claims, nil
}

func (s *Server) verifyAppleTokenWithJWKS(ctx context.Context, token string, force bool) (map[string]any, error) {
	set, err := s.apple.fetch(ctx, force)
	if err != nil {
		return nil, err
	}
	return verifyAppleJWT(token, set, appleIssuer, s.cfg.AppleBundleID)
}
