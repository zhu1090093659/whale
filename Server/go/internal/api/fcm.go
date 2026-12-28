package api

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
	"unicode"

	"dsh/accountservice/internal/config"
)

const (
	fcmOAuthScope        = "https://www.googleapis.com/auth/firebase.messaging"
	fcmTokenLifetimeSec  = int64(3600)
	fcmMaxTokenFieldLen  = 4096
	fcmMaxTokenExpirySkw = int64(60)
)

type fcmTokenCache struct {
	key, token string
	expiresAt  time.Time
}

type fcmAndroidConfig struct {
	Priority    string `json:"priority"`
	TimeToLive  string `json:"time_to_live"`
	CollapseKey string `json:"collapse_key,omitempty"`
}

type fcmMessage struct {
	Token   string            `json:"token"`
	Data    map[string]string `json:"data"`
	Android fcmAndroidConfig  `json:"android"`
}

type fcmSendBody struct {
	Message fcmMessage `json:"message"`
}

// pushFCMTokenField validates an opaque FCM registration token: 1..4096 bytes, no whitespace or control characters.
func pushFCMTokenField(v any) (string, error) {
	s, ok := v.(string)
	if !ok || len(s) == 0 || len(s) > fcmMaxTokenFieldLen {
		return "", apiError(http.StatusBadRequest, "invalid_request")
	}
	for _, r := range s {
		if unicode.IsSpace(r) || unicode.IsControl(r) {
			return "", apiError(http.StatusBadRequest, "invalid_request")
		}
	}
	return s, nil
}

// buildFCMMessage builds a data-only FCM HTTP v1 message reusing the fixed alert copy rules.
func buildFCMMessage(deviceToken, event, sessionID string, title, workspace *string, meta pushMetadata) fcmSendBody {
	alert := buildAlertPayload(event, sessionID, title, workspace, meta)
	data := map[string]string{
		"s":     alert.SessionID,
		"st":    alert.Event,
		"url":   alert.URL,
		"title": alert.APS.Alert.Title,
		"body":  alert.APS.Alert.Body,
	}
	if alert.Workspace != nil {
		data["w"] = *alert.Workspace
	}
	if alert.HostTag != "" {
		data["hostTag"] = alert.HostTag
	}
	if alert.ApprovalID != "" {
		data["approvalId"] = alert.ApprovalID
	}
	if alert.QuestionKey != "" {
		data["questionKey"] = alert.QuestionKey
	}
	if alert.APS.Category != "" {
		data["category"] = alert.APS.Category
	}
	collapseSum := sha256Hex(sessionID + "|" + event)
	return fcmSendBody{Message: fcmMessage{
		Token: deviceToken,
		Data:  data,
		Android: fcmAndroidConfig{
			Priority:    "HIGH",
			TimeToLive:  "30s",
			CollapseKey: collapseSum[:24],
		},
	}}
}

func (s *Server) fcmAPIBase() string {
	if s.cfg.FCMAPIBase != "" {
		return s.cfg.FCMAPIBase
	}
	return config.DefaultFCMAPIBase
}

func (s *Server) fcmTokenURL() string {
	if s.cfg.FCMTokenURL != "" {
		return s.cfg.FCMTokenURL
	}
	return config.DefaultFCMTokenURL
}

func (s *Server) deliverFCM(ctx context.Context, body fcmSendBody) (bool, bool) {
	cfg := s.cfg.FCM
	if cfg == nil {
		return false, false
	}
	fail := func(err error) (bool, bool) {
		s.log.Warn("fcm relay delivery failed", "detail", err.Error())
		return false, false
	}
	payload, err := json.Marshal(body)
	if err != nil {
		return fail(err)
	}
	accessToken, err := s.fcmAccessToken(ctx)
	if err != nil {
		return fail(err)
	}
	endpoint := strings.TrimRight(s.fcmAPIBase(), "/") + "/v1/projects/" + url.PathEscape(cfg.ProjectID) + "/messages:send"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(payload))
	if err != nil {
		return fail(err)
	}
	req.Header.Set("authorization", "Bearer "+accessToken)
	req.Header.Set("content-type", "application/json")
	resp, err := s.pushClient.Do(req)
	if err != nil {
		return fail(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 == 2 {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10))
		return true, false
	}
	var decoded struct {
		Error struct {
			Status  string `json:"status"`
			Details []struct {
				ErrorCode string `json:"errorCode"`
			} `json:"details"`
		} `json:"error"`
	}
	_ = json.NewDecoder(io.LimitReader(resp.Body, 64<<10)).Decode(&decoded)
	dead := false
	switch {
	case resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden ||
		resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode >= 500:
		dead = false
	default:
		dead = fcmDeadReason(decoded.Error.Status)
		for _, detail := range decoded.Error.Details {
			if fcmDeadReason(detail.ErrorCode) {
				dead = true
			}
		}
	}
	s.log.Warn("fcm relay delivery failed", "status", resp.StatusCode, "fcmStatus", fcmLogSafeReason(decoded.Error.Status), "dead", dead)
	return false, dead
}

func fcmDeadReason(code string) bool {
	return code == "UNREGISTERED" || code == "NOT_FOUND"
}

// fcmLogSafeReason keeps log fields restricted to short enum-like tokens and never logs payloads.
func fcmLogSafeReason(s string) string {
	if len(s) > 64 {
		return ""
	}
	for _, r := range s {
		if (r < 'A' || r > 'Z') && (r < 'a' || r > 'z') && (r < '0' || r > '9') && r != '_' {
			return ""
		}
	}
	return s
}

// fcmAccessToken returns a cached OAuth access token guarded by a mutex so concurrent callers share one fetch.
func (s *Server) fcmAccessToken(ctx context.Context) (string, error) {
	cfg := s.cfg.FCM
	if cfg == nil {
		return "", apiError(http.StatusServiceUnavailable, notConfiguredCode)
	}
	tokenURL := s.fcmTokenURL()
	key := sha256Hex(cfg.ClientEmail + "|" + cfg.PrivateKey + "|" + tokenURL)
	now := time.Now()
	s.fcmMu.Lock()
	defer s.fcmMu.Unlock()
	if s.fcmTokenCache != nil && s.fcmTokenCache.key == key && now.Before(s.fcmTokenCache.expiresAt) {
		return s.fcmTokenCache.token, nil
	}
	pk, err := importFCMPrivateKey(cfg.PrivateKey)
	if err != nil {
		return "", err
	}
	iat := now.Unix()
	assertion, err := signRS256JWT(pk,
		struct {
			Alg string `json:"alg"`
			Typ string `json:"typ"`
		}{"RS256", "JWT"},
		struct {
			Iss   string `json:"iss"`
			Scope string `json:"scope"`
			Aud   string `json:"aud"`
			Iat   int64  `json:"iat"`
			Exp   int64  `json:"exp"`
		}{cfg.ClientEmail, fcmOAuthScope, tokenURL, iat, iat + fcmTokenLifetimeSec})
	if err != nil {
		return "", err
	}
	form := url.Values{
		"grant_type": {"urn:ietf:params:oauth:grant-type:jwt-bearer"},
		"assertion":  {assertion},
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, tokenURL, strings.NewReader(form.Encode()))
	if err != nil {
		return "", err
	}
	req.Header.Set("content-type", "application/x-www-form-urlencoded")
	req.Header.Set("accept", "application/json")
	resp, err := s.pushClient.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	if err != nil {
		return "", errors.New("read FCM OAuth token response failed")
	}
	if resp.StatusCode/100 != 2 {
		return "", fmt.Errorf("FCM OAuth token endpoint returned status %d", resp.StatusCode)
	}
	var decoded struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   any    `json:"expires_in"`
	}
	if err := json.Unmarshal(raw, &decoded); err != nil || decoded.AccessToken == "" {
		return "", errors.New("FCM OAuth token endpoint returned invalid payload")
	}
	ttl := fcmExpiresInSeconds(decoded.ExpiresIn)
	skw := fcmMaxTokenExpirySkw
	if ttl/10 < skw {
		skw = ttl / 10
	}
	cacheSec := ttl - skw
	if cacheSec <= 0 {
		cacheSec = ttl / 2
	}
	if cacheSec <= 0 {
		cacheSec = 1
	}
	s.fcmTokenCache = &fcmTokenCache{key: key, token: decoded.AccessToken, expiresAt: now.Add(time.Duration(cacheSec) * time.Second)}
	return decoded.AccessToken, nil
}

func fcmExpiresInSeconds(v any) int64 {
	switch n := v.(type) {
	case float64:
		if n > 0 {
			return int64(n)
		}
	case string:
		if f, err := strconv.ParseFloat(n, 64); err == nil && f > 0 {
			return int64(f)
		}
	}
	return fcmTokenLifetimeSec
}

func signRS256JWT(key *rsa.PrivateKey, header, claims any) (string, error) {
	hb, err := json.Marshal(header)
	if err != nil {
		return "", err
	}
	cb, err := json.Marshal(claims)
	if err != nil {
		return "", err
	}
	input := base64.RawURLEncoding.EncodeToString(hb) + "." + base64.RawURLEncoding.EncodeToString(cb)
	digest := sha256.Sum256([]byte(input))
	sig, err := rsa.SignPKCS1v15(rand.Reader, key, crypto.SHA256, digest[:])
	if err != nil {
		return "", err
	}
	return input + "." + base64.RawURLEncoding.EncodeToString(sig), nil
}

func importFCMPrivateKey(raw string) (*rsa.PrivateKey, error) {
	trimmed := strings.TrimSpace(raw)
	if len(trimmed) >= 2 && ((trimmed[0] == '"' && trimmed[len(trimmed)-1] == '"') || (trimmed[0] == '\'' && trimmed[len(trimmed)-1] == '\'')) {
		trimmed = strings.TrimSpace(trimmed[1 : len(trimmed)-1])
	}
	norm := strings.NewReplacer(`\r\n`, "\n", `\n`, "\n", "\r\n", "\n", "\r", "\n").Replace(trimmed)
	var ders [][]byte
	for rest := []byte(norm); ; {
		block, next := pem.Decode(rest)
		if block == nil {
			break
		}
		ders = append(ders, block.Bytes)
		rest = next
	}
	if len(ders) == 0 {
		body := strings.Join(strings.Fields(norm), "")
		der, err := base64.StdEncoding.DecodeString(body)
		if err != nil {
			return nil, errors.New("decode FCM private key failed")
		}
		ders = append(ders, der)
	}
	for _, der := range ders {
		if parsed, err := x509.ParsePKCS8PrivateKey(der); err == nil {
			if key, ok := parsed.(*rsa.PrivateKey); ok {
				return key, nil
			}
			return nil, errors.New("FCM private key must be an RSA key")
		}
		if key, err := x509.ParsePKCS1PrivateKey(der); err == nil {
			return key, nil
		}
	}
	return nil, errors.New("parse FCM RSA private key failed")
}
