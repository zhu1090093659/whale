package api

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"
)

const (
	pushBodyTurnEnd             = "回合结束"
	pushBodyTurnError           = "回合异常结束"
	pushBodyQuestion            = "有待回答的问题"
	pushBodyApproval            = "有待确认的审批"
	pushApprovalCategory        = "dev.dsh.Whale.category.approval"
	pushQuestionCategoryPrefix  = "dev.dsh.Whale.category.question."
	appleReferenceOffsetSeconds = 978307200
	liveActivityStaleSeconds    = 90
	providerTokenTTL            = 45 * 60
)

var liveActivityRelevance = map[string]int{
	"waitingForAnswer": 100, "failed": 90, "running": 60, "ended": 10,
}

type apnsAlert struct {
	Title string `json:"title"`
	Body  string `json:"body"`
}
type alertAPS struct {
	Alert    apnsAlert `json:"alert"`
	Sound    string    `json:"sound"`
	Category string    `json:"category,omitempty"`
}
type alertPayload struct {
	APS         alertAPS `json:"aps"`
	Workspace   *string  `json:"w,omitempty"`
	SessionID   string   `json:"s"`
	Event       string   `json:"st"`
	URL         string   `json:"url"`
	HostTag     string   `json:"hostTag,omitempty"`
	ApprovalID  string   `json:"approvalId,omitempty"`
	QuestionKey string   `json:"questionKey,omitempty"`
}

// pushMetadata is the explicit whitelist of optional push routing metadata.
// Empty fields are omitted from both APNs top-level keys and FCM data.
type pushMetadata struct {
	HostTag     string
	ApprovalID  string
	QuestionKey string
	Category    string
}
type liveActivityAPS struct {
	Timestamp      int64          `json:"timestamp"`
	Event          string         `json:"event"`
	ContentState   map[string]any `json:"content-state"`
	StaleDate      int64          `json:"stale-date"`
	RelevanceScore int            `json:"relevance-score"`
	DismissalDate  *int64         `json:"dismissal-date,omitempty"`
}
type liveActivityPayload struct {
	APS liveActivityAPS `json:"aps"`
}

// validQuestionCategory accepts dev.dsh.Whale.category.question.<fnv1a64 lowercase hex>.
// Bridge and iOS use unpadded lowercase hex (String(hash, radix: 16)), so 1..16 digits is exact.
func validQuestionCategory(category string) bool {
	if !strings.HasPrefix(category, pushQuestionCategoryPrefix) {
		return false
	}
	digest := category[len(pushQuestionCategoryPrefix):]
	if len(digest) < 1 || len(digest) > 16 {
		return false
	}
	for i := 0; i < len(digest); i++ {
		ch := digest[i]
		if (ch < '0' || ch > '9') && (ch < 'a' || ch > 'f') {
			return false
		}
	}
	return true
}

// questionCategoryForKey matches bridge questionPushCategory and iOS NotificationCategories.digest.
func questionCategoryForKey(questionKey string) string {
	h := uint64(0xcbf29ce484222325)
	for i := 0; i < len(questionKey); i++ {
		h ^= uint64(questionKey[i])
		h *= 0x100000001b3
	}
	return pushQuestionCategoryPrefix + strconv.FormatUint(h, 16)
}

func buildAlertPayload(event, sessionID string, title, workspace *string, meta pushMetadata) alertPayload {
	body := pushBodyTurnEnd
	switch event {
	case "turn-error":
		body = pushBodyTurnError
	case "question":
		body = pushBodyQuestion
	case "approval":
		body = pushBodyApproval
	}
	headline := body
	if title != nil {
		if trimmed := strings.TrimSpace(*title); trimmed != "" {
			headline = trimmed
		}
	}
	aps := alertAPS{Alert: apnsAlert{Title: headline, Body: body}, Sound: "default"}
	switch event {
	case "approval":
		aps.Category = pushApprovalCategory
	case "question":
		if validQuestionCategory(meta.Category) {
			aps.Category = meta.Category
		} else if qk := cleanPushMetadataString(meta.QuestionKey, pushMaxQuestionKeyLen); qk != "" {
			aps.Category = questionCategoryForKey(qk)
		}
	}
	p := alertPayload{
		APS: aps, SessionID: sessionID, Event: event, URL: "whale://session/" + sessionID,
		HostTag:     cleanPushMetadataString(meta.HostTag, pushMaxHostTagLen),
		ApprovalID:  cleanPushMetadataString(meta.ApprovalID, pushMaxApprovalIDLen),
		QuestionKey: cleanPushMetadataString(meta.QuestionKey, pushMaxQuestionKeyLen),
	}
	if workspace != nil && *workspace != "" {
		v := *workspace
		p.Workspace = &v
	}
	return p
}

func buildLiveActivityPayload(event string, contentState map[string]any, nowMs int64, dismiss bool) liveActivityPayload {
	ts := nowMs / 1000
	state := make(map[string]any, len(contentState)+1)
	for k, v := range contentState {
		state[k] = v
	}
	if _, ok := state["asOf"]; !ok {
		state["asOf"] = float64(nowMs)/1000 - appleReferenceOffsetSeconds
	}
	phase, _ := state["phase"].(string)
	score, ok := liveActivityRelevance[phase]
	if !ok {
		score = liveActivityRelevance["running"]
	}
	aps := liveActivityAPS{Timestamp: ts, Event: event, ContentState: state, StaleDate: ts + liveActivityStaleSeconds, RelevanceScore: score}
	if dismiss {
		v := ts
		aps.DismissalDate = &v
	}
	return liveActivityPayload{APS: aps}
}

type pushTarget struct{ Token, Environment, Bundle string }

func (s *Server) deliverPush(ctx context.Context, target pushTarget, body any, pushType string) (bool, bool) {
	base := s.cfg.APNsBaseProduction
	if target.Environment == "sandbox" {
		base = s.cfg.APNsBaseSandbox
	}
	topic := target.Bundle
	if pushType == "liveactivity" {
		topic += ".push-type.liveactivity"
	}
	fail := func(err error) (bool, bool) {
		s.log.Warn("push relay delivery failed", "detail", err.Error(), "pushType", pushType)
		return false, false
	}
	payload, err := json.Marshal(body)
	if err != nil {
		return fail(err)
	}
	auth, err := s.providerToken()
	if err != nil {
		return fail(err)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(base, "/")+"/3/device/"+target.Token, bytes.NewReader(payload))
	if err != nil {
		return fail(err)
	}
	req.Header.Set("authorization", "bearer "+auth)
	req.Header.Set("apns-topic", topic)
	req.Header.Set("apns-push-type", pushType)
	req.Header.Set("apns-priority", "10")
	if pushType == "liveactivity" {
		req.Header.Set("apns-expiration", "0")
	}
	resp, err := s.pushClient.Do(req)
	if err != nil {
		return fail(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 == 2 {
		return true, false
	}
	var decoded struct {
		Reason string `json:"reason"`
	}
	_ = json.NewDecoder(io.LimitReader(resp.Body, 64<<10)).Decode(&decoded)
	dead := resp.StatusCode == http.StatusGone || decoded.Reason == "BadDeviceToken" || decoded.Reason == "Unregistered"
	s.log.Warn("push relay delivery failed", "status", resp.StatusCode, "reason", decoded.Reason, "pushType", pushType)
	return false, dead
}

func (s *Server) providerToken() (string, error) {
	cfg := s.cfg.APNs
	if cfg == nil {
		return "", apiError(http.StatusServiceUnavailable, notConfiguredCode)
	}
	key := sha256Hex(cfg.TeamID + "|" + cfg.KeyID + "|" + cfg.PrivateKeyP8)
	at := time.Now().Unix()
	s.pushMu.Lock()
	defer s.pushMu.Unlock()
	if s.providerTokenCache != nil && s.providerTokenCache.key == key && at-s.providerTokenCache.at < providerTokenTTL {
		return s.providerTokenCache.token, nil
	}
	pk, err := importP8PrivateKey(cfg.PrivateKeyP8)
	if err != nil {
		return "", err
	}
	tok, err := signES256JWT(pk,
		struct {
			Alg string `json:"alg"`
			Kid string `json:"kid"`
		}{"ES256", cfg.KeyID},
		struct {
			Iss string `json:"iss"`
			Iat int64  `json:"iat"`
		}{cfg.TeamID, at})
	if err != nil {
		return "", err
	}
	s.providerTokenCache = &providerToken{key: key, token: tok, at: at}
	return tok, nil
}

func signES256JWT(key *ecdsa.PrivateKey, header, claims any) (string, error) {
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
	r, s, err := ecdsa.Sign(rand.Reader, key, digest[:])
	if err != nil {
		return "", err
	}
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	s.FillBytes(sig[32:])
	return input + "." + base64.RawURLEncoding.EncodeToString(sig), nil
}

func importP8PrivateKey(raw string) (*ecdsa.PrivateKey, error) {
	trimmed := strings.TrimSpace(raw)
	if len(trimmed) >= 2 && ((trimmed[0] == '"' && trimmed[len(trimmed)-1] == '"') || (trimmed[0] == '\'' && trimmed[len(trimmed)-1] == '\'')) {
		trimmed = strings.TrimSpace(trimmed[1 : len(trimmed)-1])
	}
	norm := strings.NewReplacer(`\r\n`, "\n", `\n`, "\n", "\r\n", "\n").Replace(trimmed)
	var der []byte
	if block, _ := pem.Decode([]byte(norm)); block != nil {
		der = block.Bytes
	} else {
		body, ok := pemBody(norm)
		if !ok {
			body = strings.Join(strings.Fields(strings.NewReplacer(
				"-----BEGIN PRIVATE KEY-----", "", "-----END PRIVATE KEY-----", "",
				"-----BEGIN EC PRIVATE KEY-----", "", "-----END EC PRIVATE KEY-----", "",
			).Replace(norm)), "")
		}
		var err error
		if der, err = base64.StdEncoding.DecodeString(body); err != nil {
			return nil, fmt.Errorf("decode p8: %w", err)
		}
	}
	parsed, err := x509.ParsePKCS8PrivateKey(der)
	if err != nil {
		return nil, fmt.Errorf("parse p8: %w", err)
	}
	key, ok := parsed.(*ecdsa.PrivateKey)
	if !ok {
		return nil, fmt.Errorf("p8 must hold an EC private key")
	}
	return key, nil
}

func pemBody(text string) (string, bool) {
	from := strings.Index(text, "-----BEGIN ")
	if from < 0 {
		return "", false
	}
	rest := text[from+len("-----BEGIN "):]
	closeBegin := strings.Index(rest, "-----")
	if closeBegin < 0 {
		return "", false
	}
	body := rest[closeBegin+5:]
	to := strings.Index(body, "-----END ")
	if to < 0 {
		return "", false
	}
	body = strings.Join(strings.Fields(body[:to]), "")
	return body, body != ""
}

func CheckPrivateKeyP8(raw string) error { _, err := importP8PrivateKey(raw); return err }
