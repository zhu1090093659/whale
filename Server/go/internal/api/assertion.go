package api

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"math/big"
	"net/http"
	"net/url"
	"strings"
)

const (
	AssertionAudience = "dsh-team-hub"
	AssertionTTL      = 300
)

type publicJWK struct {
	Kty string `json:"kty"`
	Crv string `json:"crv"`
	Kid string `json:"kid"`
	Alg string `json:"alg"`
	X   string `json:"x"`
	Y   string `json:"y"`
}

type jwksDocument struct {
	Keys []publicJWK `json:"keys"`
}

type assertionKey struct {
	kid     string
	private *ecdsa.PrivateKey
	public  publicJWK
}

type privateJWK struct {
	Kty string `json:"kty"`
	Crv string `json:"crv"`
	X   string `json:"x"`
	Y   string `json:"y"`
	D   string `json:"d"`
	Kid string `json:"kid"`
}

func readPrivateJWK(raw string) (privateJWK, bool) {
	trimmed := strings.TrimSpace(raw)
	var p privateJWK
	if trimmed == "" || json.Unmarshal([]byte(trimmed), &p) != nil || p.Kty != "EC" || p.Crv != "P-256" || p.X == "" || p.Y == "" || p.D == "" || p.Kid == "" {
		return privateJWK{}, false
	}
	return p, true
}

func InspectAssertionKey(raw string) (status, kid, reason string) {
	if strings.TrimSpace(raw) == "" {
		return "absent", "", "ACCOUNT_ASSERTION_KEY_JWK is not set; the JWKS route and POST /v1/auth/assertion answer 503"
	}
	p, ok := readPrivateJWK(raw)
	if !ok {
		return "invalid", "", "ACCOUNT_ASSERTION_KEY_JWK must be an EC P-256 private JWK with kid/x/y/d; the JWKS route and POST /v1/auth/assertion answer 503"
	}
	return "configured", p.Kid, ""
}

func (s *Server) requireAssertionKey() (*assertionKey, error) {
	jwk, ok := readPrivateJWK(s.cfg.AssertionKeyJWK)
	if !ok {
		return nil, apiError(http.StatusServiceUnavailable, "not_configured")
	}
	privBytes, err := decodeBase64URL(jwk.D)
	if err != nil {
		return nil, apiError(http.StatusServiceUnavailable, "not_configured")
	}
	curve := elliptic.P256()
	d := new(big.Int).SetBytes(privBytes)
	if d.Sign() == 0 || d.Cmp(curve.Params().N) >= 0 {
		return nil, apiError(http.StatusServiceUnavailable, "not_configured")
	}
	x, y := curve.ScalarBaseMult(privBytes)
	if !pointMatches(jwk.X, x) || !pointMatches(jwk.Y, y) {
		return nil, apiError(http.StatusServiceUnavailable, "not_configured")
	}
	return &assertionKey{
		kid:     jwk.Kid,
		private: &ecdsa.PrivateKey{PublicKey: ecdsa.PublicKey{Curve: curve, X: x, Y: y}, D: d},
		public:  publicJWK{Kty: "EC", Crv: "P-256", Kid: jwk.Kid, Alg: "ES256", X: jwk.X, Y: jwk.Y},
	}, nil
}

func pointMatches(encoded string, expected *big.Int) bool {
	b, err := decodeBase64URL(encoded)
	return err == nil && new(big.Int).SetBytes(b).Cmp(expected) == 0
}

func publicJWKS(key *assertionKey) jwksDocument { return jwksDocument{Keys: []publicJWK{key.public}} }

type assertionHeader struct {
	Alg string `json:"alg"`
	Typ string `json:"typ"`
	Kid string `json:"kid"`
}

type assertionClaims struct {
	Iss  string  `json:"iss"`
	Aud  string  `json:"aud"`
	Sub  string  `json:"sub"`
	Name *string `json:"name"`
	Iat  int64   `json:"iat"`
	Exp  int64   `json:"exp"`
	Jti  string  `json:"jti"`
}

type assertionResponse struct {
	Assertion string `json:"assertion"`
	ExpiresAt int64  `json:"expiresAt"`
}

func issueAssertion(key *assertionKey, issuer, subject string, name *string, now int64) (string, int64, error) {
	var jti [16]byte
	if _, err := rand.Read(jti[:]); err != nil {
		return "", 0, err
	}
	claims := assertionClaims{
		Iss: issuer, Aud: AssertionAudience, Sub: subject, Name: name,
		Iat: now, Exp: now + AssertionTTL, Jti: base64.RawURLEncoding.EncodeToString(jti[:]),
	}
	tok, err := signES256JWT(key.private, assertionHeader{Alg: "ES256", Typ: "JWT", Kid: key.kid}, claims)
	return tok, claims.Exp, err
}

func (s *Server) assertionIssuer(r *http.Request) (string, error) {
	if s.cfg.AccountServiceOrigin == nil {
		scheme := "http"
		if r.TLS != nil {
			scheme = "https"
		}
		return scheme + "://" + r.Host, nil
	}
	u, err := url.Parse(strings.TrimSpace(*s.cfg.AccountServiceOrigin))
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || (u.Path != "" && u.Path != "/") || u.RawQuery != "" || u.Fragment != "" || u.User != nil || u.Host == "" {
		return "", apiError(http.StatusServiceUnavailable, "not_configured")
	}
	return u.Scheme + "://" + u.Host, nil
}
