package api

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"strings"
	"time"
)

type relayClaims struct {
	UserID, Fingerprint string
	IssuedAt, ExpiresAt int64
}

type hs256Header struct {
	Alg string `json:"alg"`
	Typ string `json:"typ"`
}

type relayTokenPayload struct {
	Sub string `json:"sub"`
	FP  string `json:"fp"`
	Iat int64  `json:"iat"`
	Exp int64  `json:"exp"`
}

func signHS256JWT(secret string, payload any) (string, error) {
	hdr, err := json.Marshal(hs256Header{Alg: "HS256", Typ: "JWT"})
	if err != nil {
		return "", err
	}
	body, err := json.Marshal(payload)
	if err != nil {
		return "", err
	}
	input := base64.RawURLEncoding.EncodeToString(hdr) + "." + base64.RawURLEncoding.EncodeToString(body)
	mac := hmac.New(sha256.New, []byte(secret))
	_, _ = mac.Write([]byte(input))
	return input + "." + base64.RawURLEncoding.EncodeToString(mac.Sum(nil)), nil
}

func verifyHS256JWT(secret, token string, requireTyp bool, dst any) bool {
	if secret == "" || token == "" {
		return false
	}
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return false
	}
	hdrBytes, err := decodeBase64URL(parts[0])
	if err != nil {
		return false
	}
	var hdr hs256Header
	if json.Unmarshal(hdrBytes, &hdr) != nil || hdr.Alg != "HS256" || (requireTyp && hdr.Typ != "JWT") {
		return false
	}
	sig, err := decodeBase64URL(parts[2])
	if err != nil {
		return false
	}
	mac := hmac.New(sha256.New, []byte(secret))
	_, _ = mac.Write([]byte(parts[0] + "." + parts[1]))
	if !hmac.Equal(sig, mac.Sum(nil)) {
		return false
	}
	body, err := decodeBase64URL(parts[1])
	return err == nil && json.Unmarshal(body, dst) == nil
}

func issueRelayToken(secret, userID, fingerprint string, issuedAt, expiresAt int64) (string, error) {
	return signHS256JWT(secret, relayTokenPayload{Sub: userID, FP: fingerprint, Iat: issuedAt, Exp: expiresAt})
}

func verifyRelayToken(secret, token string) (relayClaims, bool) {
	var p relayTokenPayload
	if !verifyHS256JWT(secret, token, false, &p) || p.Sub == "" || p.FP == "" || p.Exp <= time.Now().Unix() {
		return relayClaims{}, false
	}
	return relayClaims{UserID: p.Sub, Fingerprint: p.FP, IssuedAt: p.Iat, ExpiresAt: p.Exp}, true
}
