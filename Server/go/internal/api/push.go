package api

import (
	"errors"
	"net/http"
	"strings"
	"time"
	"unicode"

	"dsh/accountservice/internal/store"
)

const (
	relayTTLSeconds     = 90 * 86400
	deviceWindowSeconds = 60
	devicePerToken      = 120
	eventGapSeconds     = 30
	sessionGapSeconds   = 10
	relayPerMinute      = 30
	liveActivityLimit   = 64
	notConfiguredCode   = "NOT_CONFIGURED"
)

type pushFailBody struct {
	OK   bool   `json:"ok"`
	Code string `json:"code"`
}
type pushDeviceBody struct {
	OK         bool   `json:"ok"`
	RelayToken string `json:"relayToken"`
	ExpiresAt  int64  `json:"expiresAt"`
}
type pushOKBody struct {
	OK bool `json:"ok"`
}
type pushDeliveryBody struct {
	OK        bool `json:"ok"`
	Delivered int  `json:"delivered"`
	Dead      int  `json:"dead"`
}
type pushStatusBody struct {
	OK             bool `json:"ok"`
	Devices        int  `json:"devices"`
	LiveActivities int  `json:"liveActivities"`
}

type liveActivityCard struct {
	ActivityID, Event string
	ContentState      map[string]any
	Dismiss           bool
}

func (s *Server) handlePush(w http.ResponseWriter, r *http.Request, path, method string) {
	body, err := s.routePush(r, path, method)
	if err != nil {
		var apiErr *APIError
		if errors.As(err, &apiErr) {
			WriteJSON(w, apiErr.Status, pushFailBody{OK: false, Code: apiErr.Code})
			return
		}
		s.log.Error("push request failed", "detail", err.Error())
		WriteJSON(w, http.StatusInternalServerError, pushFailBody{OK: false, Code: "internal"})
		return
	}
	WriteJSON(w, http.StatusOK, body)
}

func (s *Server) routePush(r *http.Request, path, method string) (any, error) {
	switch {
	case path == "/v1/push/devices":
		if method != http.MethodPost {
			return nil, apiError(http.StatusMethodNotAllowed, "method_not_allowed")
		}
		return s.registerPushDevice(r)
	case strings.HasPrefix(path, "/v1/push/devices/"):
		if method != http.MethodDelete {
			return nil, apiError(http.StatusMethodNotAllowed, "method_not_allowed")
		}
		return s.unregisterPushDevice(r, strings.TrimPrefix(path, "/v1/push/devices/"))
	case path == "/v1/push/relay":
		if method != http.MethodPost {
			return nil, apiError(http.StatusMethodNotAllowed, "method_not_allowed")
		}
		return s.relayPush(r)
	case path == "/v1/push/status":
		if method != http.MethodGet {
			return nil, apiError(http.StatusMethodNotAllowed, "method_not_allowed")
		}
		return s.pushStatus(r)
	default:
		return nil, apiError(http.StatusNotFound, "not_found")
	}
}

func (s *Server) authPushSession(r *http.Request) (authedRequest, error) {
	ctx := r.Context()
	authed, err := s.requireSession(ctx, r)
	if err != nil {
		return authedRequest{}, err
	}
	return authed, s.enforceRateLimit(ctx, tokenBucket(authed.Session.TokenHash), devicePerToken, deviceWindowSeconds)
}

func (s *Server) registerPushDevice(r *http.Request) (any, error) {
	authed, err := s.authPushSession(r)
	if err != nil {
		return nil, err
	}
	body, err := ReadJSON(r)
	if err != nil {
		return nil, err
	}
	fp, err := pushHexField(body["fingerprint"])
	if err != nil {
		return nil, err
	}
	env, _ := fieldString(body, "environment")
	bundle := trimmedField(body["bundle"])
	platform := trimmedField(body["platform"])
	if platform != "ios" && platform != "android" {
		return nil, apiError(http.StatusBadRequest, "invalid_request")
	}
	var devTok string
	if platform == "android" {
		devTok, err = pushFCMTokenField(body["deviceToken"])
		if err != nil {
			return nil, err
		}
		if env != "production" || bundle == "" || (s.cfg.FCM != nil && s.cfg.FCM.AndroidApplicationID != "" && s.cfg.FCM.AndroidApplicationID != bundle) {
			return nil, apiError(http.StatusBadRequest, "invalid_request")
		}
		if raw, ok := body["liveActivities"]; ok {
			list, ok := raw.([]any)
			if !ok || len(list) != 0 {
				return nil, apiError(http.StatusBadRequest, "invalid_request")
			}
		}
	} else {
		devTok, err = pushHexField(body["deviceToken"])
		if err != nil {
			return nil, err
		}
		if (env != "sandbox" && env != "production") || bundle == "" || (s.cfg.APNs != nil && s.cfg.APNs.BundleID != bundle) {
			return nil, apiError(http.StatusBadRequest, "invalid_request")
		}
	}
	var activities *[]store.PushActivity
	if raw, ok := body["liveActivities"]; ok {
		parsed, err := parsePushActivitiesInput(raw)
		if err != nil {
			return nil, err
		}
		activities = &parsed
	}
	secret := s.cfg.RelayTokenSecret
	if secret == "" {
		return nil, apiError(http.StatusServiceUnavailable, notConfiguredCode)
	}
	ctx := r.Context()
	cur, found, err := s.store.LoadPushDevice(ctx, authed.User.ID, fp)
	if err != nil {
		return nil, err
	}
	at := time.Now().Unix()
	issuedAt, expiresAt, createdAt := at, at+relayTTLSeconds, at
	if found {
		createdAt = cur.CreatedAt
		if cur.RelayExpiresAt > at {
			issuedAt, expiresAt = cur.RelayIssuedAt, cur.RelayExpiresAt
		}
	}
	relayTok, err := issueRelayToken(secret, authed.User.ID, fp, issuedAt, expiresAt)
	if err != nil {
		return nil, err
	}
	var kept []store.PushActivity
	if activities != nil {
		kept = *activities
	} else if found {
		kept = store.ParsePushActivities(cur.LiveActivities)
	}
	encoded, err := store.EncodePushActivities(kept)
	if err != nil {
		return nil, err
	}
	if err := s.store.SavePushDevice(ctx, store.PushDevice{
		UserID: authed.User.ID, Fingerprint: fp, DeviceToken: devTok, Environment: env, Bundle: bundle, Platform: platform,
		RelayIssuedAt: issuedAt, RelayExpiresAt: expiresAt, LiveActivities: encoded, CreatedAt: createdAt, UpdatedAt: at,
	}); err != nil {
		return nil, err
	}
	return pushDeviceBody{OK: true, RelayToken: relayTok, ExpiresAt: expiresAt * 1000}, nil
}

func (s *Server) unregisterPushDevice(r *http.Request, rawToken string) (any, error) {
	authed, err := s.authPushSession(r)
	if err != nil {
		return nil, err
	}
	val := strings.TrimSpace(rawToken)
	if val == "" {
		return nil, apiError(http.StatusBadRequest, "invalid_request")
	}
	ctx := r.Context()
	if removed, err := s.store.DeletePushDeviceByToken(ctx, authed.User.ID, val); err != nil {
		return nil, err
	} else if removed > 0 {
		return pushOKBody{OK: true}, nil
	}
	if secret := s.cfg.RelayTokenSecret; secret != "" {
		if claims, ok := verifyRelayToken(secret, val); ok && claims.UserID == authed.User.ID {
			if err := s.store.DeletePushDevice(ctx, claims.UserID, claims.Fingerprint); err != nil {
				return nil, err
			}
		}
	}
	return pushOKBody{OK: true}, nil
}

func (s *Server) loadPushRelayTarget(r *http.Request, requireRow bool) (relayClaims, store.PushDevice, bool, error) {
	secret := s.cfg.RelayTokenSecret
	if secret == "" {
		return relayClaims{}, store.PushDevice{}, false, apiError(http.StatusServiceUnavailable, notConfiguredCode)
	}
	claims, ok := verifyRelayToken(secret, bearerToken(r))
	if !ok {
		return relayClaims{}, store.PushDevice{}, false, apiError(http.StatusUnauthorized, "unauthorized")
	}
	row, found, err := s.store.LoadPushDevice(r.Context(), claims.UserID, claims.Fingerprint)
	if err != nil {
		return relayClaims{}, store.PushDevice{}, false, err
	}
	if !found {
		if requireRow {
			return relayClaims{}, store.PushDevice{}, false, apiError(http.StatusUnauthorized, "unauthorized")
		}
		return claims, store.PushDevice{}, false, nil
	}
	if row.RelayIssuedAt != claims.IssuedAt || row.RelayExpiresAt != claims.ExpiresAt {
		return relayClaims{}, store.PushDevice{}, false, apiError(http.StatusUnauthorized, "unauthorized")
	}
	return claims, row, true, nil
}

func (s *Server) relayPush(r *http.Request) (any, error) {
	claims, row, _, err := s.loadPushRelayTarget(r, true)
	if err != nil {
		return nil, err
	}
	if row.Platform == "android" {
		if s.cfg.FCM == nil {
			return nil, apiError(http.StatusServiceUnavailable, notConfiguredCode)
		}
	} else if s.cfg.APNs == nil {
		return nil, apiError(http.StatusServiceUnavailable, notConfiguredCode)
	}
	body, err := ReadJSON(r)
	if err != nil {
		return nil, err
	}
	sessionID := trimmedField(body["sessionId"])
	rawEvent, _ := fieldString(body, "event")
	event := normalizePushEvent(rawEvent)
	if sessionID == "" || event == "" {
		return nil, apiError(http.StatusBadRequest, "invalid_request")
	}
	card, err := parseLiveActivityCard(body, event)
	if err != nil {
		return nil, err
	}
	ctx := r.Context()
	sessionMark := "ps:" + sha256Hex(claims.UserID+"|"+claims.Fingerprint+"|"+sessionID)
	marks := []store.PushMark{
		{Bucket: "pe:" + sha256Hex(sessionMark+"|"+event), GapSeconds: eventGapSeconds},
		{Bucket: sessionMark, GapSeconds: sessionGapSeconds},
	}
	allowed, err := s.store.ClaimPushSlot(ctx, marks, "push:"+sha256Hex(claims.UserID+"|"+claims.Fingerprint), relayPerMinute, 60)
	if err != nil {
		return nil, err
	}
	if !allowed {
		return pushDeliveryBody{OK: true}, nil
	}
	meta := pushMetadataFromBody(body)
	if row.Platform == "android" {
		if event == "live-activity" {
			return pushDeliveryBody{OK: true}, nil
		}
		payload := buildFCMMessage(row.DeviceToken, event, sessionID, optionalString(body["title"]), optionalString(body["workspace"]), meta)
		ok, isDead := s.deliverFCM(ctx, payload)
		if ok {
			return pushDeliveryBody{OK: true, Delivered: 1}, nil
		}
		if isDead {
			if err := s.store.DeletePushDevice(ctx, row.UserID, row.Fingerprint); err != nil {
				return nil, err
			}
			return pushDeliveryBody{OK: true, Dead: 1}, nil
		}
		return pushDeliveryBody{OK: true}, nil
	}
	if event == "live-activity" {
		payload := buildLiveActivityPayload(card.Event, card.ContentState, time.Now().UnixMilli(), card.Dismiss)
		delivered, dead := 0, 0
		for _, entry := range store.ParsePushActivities(row.LiveActivities) {
			if entry.ActivityID != card.ActivityID || entry.SessionID == nil || *entry.SessionID != sessionID {
				continue
			}
			ok, isDead := s.deliverPush(ctx, pushTarget{Token: entry.Token, Environment: row.Environment, Bundle: row.Bundle}, payload, "liveactivity")
			if ok {
				delivered++
			} else if isDead {
				retired, err := s.store.RetirePushActivity(ctx, row.UserID, row.Fingerprint, entry.ActivityID, entry.Token)
				if err != nil {
					return nil, err
				}
				if retired {
					dead++
				}
			}
		}
		return pushDeliveryBody{OK: true, Delivered: delivered, Dead: dead}, nil
	}
	payload := buildAlertPayload(event, sessionID, optionalString(body["title"]), optionalString(body["workspace"]), meta)
	ok, isDead := s.deliverPush(ctx, pushTarget{Token: row.DeviceToken, Environment: row.Environment, Bundle: row.Bundle}, payload, "alert")
	if ok {
		return pushDeliveryBody{OK: true, Delivered: 1}, nil
	}
	if isDead {
		if err := s.store.DeletePushDevice(ctx, row.UserID, row.Fingerprint); err != nil {
			return nil, err
		}
		return pushDeliveryBody{OK: true, Dead: 1}, nil
	}
	return pushDeliveryBody{OK: true}, nil
}

func (s *Server) pushStatus(r *http.Request) (any, error) {
	_, row, found, err := s.loadPushRelayTarget(r, false)
	if err != nil {
		return nil, err
	}
	if !found {
		return pushStatusBody{OK: true}, nil
	}
	return pushStatusBody{OK: true, Devices: 1, LiveActivities: len(store.ParsePushActivities(row.LiveActivities))}, nil
}

func pushHexField(v any) (string, error) {
	s, _ := v.(string)
	s = strings.ToLower(strings.TrimSpace(s))
	if s == "" || len(s) > 128 || len(s)%2 != 0 {
		return "", apiError(http.StatusBadRequest, "invalid_request")
	}
	for _, ch := range s {
		if (ch < '0' || ch > '9') && (ch < 'a' || ch > 'f') {
			return "", apiError(http.StatusBadRequest, "invalid_request")
		}
	}
	return s, nil
}

func parsePushActivitiesInput(raw any) ([]store.PushActivity, error) {
	list, ok := raw.([]any)
	if !ok || len(list) > liveActivityLimit {
		return nil, apiError(http.StatusBadRequest, "invalid_request")
	}
	out := make([]store.PushActivity, 0, len(list))
	for _, item := range list {
		obj, ok := item.(map[string]any)
		if !ok {
			return nil, apiError(http.StatusBadRequest, "invalid_request")
		}
		aid, tok := trimmedField(obj["activityId"]), trimmedField(obj["token"])
		if aid == "" || tok == "" {
			return nil, apiError(http.StatusBadRequest, "invalid_request")
		}
		act := store.PushActivity{ActivityID: aid, Token: tok}
		if v, present := obj["sessionId"]; present {
			sid := trimmedField(v)
			if sid == "" {
				return nil, apiError(http.StatusBadRequest, "invalid_request")
			}
			act.SessionID = &sid
		}
		out = append(out, act)
	}
	return out, nil
}

func parseLiveActivityCard(body map[string]any, event string) (*liveActivityCard, error) {
	if event != "live-activity" {
		return nil, nil
	}
	aid := trimmedField(body["activityId"])
	actEvent, _ := fieldString(body, "activityEvent")
	state, ok := body["contentState"].(map[string]any)
	if aid == "" || (actEvent != "update" && actEvent != "end") || !ok {
		return nil, apiError(http.StatusBadRequest, "invalid_request")
	}
	dismiss, _ := body["dismiss"].(bool)
	return &liveActivityCard{ActivityID: aid, Event: actEvent, ContentState: state, Dismiss: dismiss}, nil
}

func normalizePushEvent(v string) string {
	switch v {
	case "question", "approval", "turn-end", "turn-error", "live-activity":
		return v
	default:
		return ""
	}
}

func trimmedField(v any) string { s, _ := v.(string); return strings.TrimSpace(s) }

const (
	pushMaxHostTagLen     = 128
	pushMaxApprovalIDLen  = 200
	pushMaxQuestionKeyLen = 512
	pushMaxCategoryLen    = len(pushQuestionCategoryPrefix) + 16
)

// pushMetadataFromBody extracts only whitelisted string metadata. Non-string, empty,
// overlong or control-character values are dropped rather than failing the push.
// category is read from top-level category (or a string aps.category); unknown keys never pass.
func pushMetadataFromBody(body map[string]any) pushMetadata {
	meta := pushMetadata{
		HostTag:     cleanPushMetadataString(body["hostTag"], pushMaxHostTagLen),
		ApprovalID:  cleanPushMetadataString(body["approvalId"], pushMaxApprovalIDLen),
		QuestionKey: cleanPushMetadataString(body["questionKey"], pushMaxQuestionKeyLen),
		Category:    cleanPushMetadataString(body["category"], pushMaxCategoryLen),
	}
	if meta.Category == "" {
		if aps, ok := body["aps"].(map[string]any); ok {
			meta.Category = cleanPushMetadataString(aps["category"], pushMaxCategoryLen)
		}
	}
	return meta
}

func cleanPushMetadataString(v any, maxLen int) string {
	s, ok := v.(string)
	if !ok || s == "" || len(s) > maxLen {
		return ""
	}
	if strings.IndexFunc(s, unicode.IsControl) >= 0 {
		return ""
	}
	return s
}
