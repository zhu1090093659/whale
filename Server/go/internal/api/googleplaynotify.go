package api

import (
	"context"
	"crypto"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"time"

	"dsh/accountservice/internal/store"
)

const (
	googleIssuerBare   = "accounts.google.com"
	googleIssuerHTTPS  = "https://accounts.google.com"
	googlePlayMaxMsgID = 512
)

type googlePlayNotificationResult struct {
	EventID          string
	Duplicate, Stale bool
	Ignored          bool
	UserID           *string
}

func (s *Server) handleGooglePlaySync(w http.ResponseWriter, r *http.Request, authed authedRequest) {
	body, err := ReadJSON(r)
	if s.fail(w, err) {
		return
	}
	productID, _ := fieldString(body, "productId")
	productID = strings.TrimSpace(productID)
	purchaseToken, _ := fieldString(body, "purchaseToken")
	if productID == "" || !validGooglePlayPurchaseToken(purchaseToken) {
		WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_request"))
		return
	}
	if err := s.syncClientGooglePlayPurchase(r.Context(), authed.User, productID, purchaseToken); s.fail(w, err) {
		return
	}
	profile, err := s.meResponse(r.Context(), authed.User.ID)
	if s.fail(w, err) {
		return
	}
	WriteJSON(w, http.StatusOK, map[string]any{"entitlement": profile.Entitlement})
}

func (s *Server) syncClientGooglePlayPurchase(ctx context.Context, user store.User, productID, purchaseToken string) error {
	if s.cfg.GooglePlay == nil || s.cfg.GooglePlay.PackageName == "" {
		return errNotCfg
	}
	p, err := s.fetchGooglePlaySubscription(ctx, purchaseToken)
	if err != nil {
		return err
	}
	if googlePlayTestPurchase(p) && !s.cfg.GooglePlayAllowTest {
		return apiError(http.StatusForbidden, "sandbox_not_allowed")
	}
	tier, ok := s.googlePlayTier(productID)
	if !ok {
		return apiError(http.StatusBadRequest, "unknown_product")
	}
	li := findGooglePlayLineItem(p, productID)
	if li == nil {
		return apiError(http.StatusBadRequest, "product_mismatch")
	}
	obf := googlePlayObfuscatedAccountID(p)
	if obf != "" && !strings.EqualFold(obf, user.AppAccountToken) {
		return apiError(http.StatusForbidden, "app_account_token_mismatch")
	}

	at := time.Now().Unix()
	expiresAt := googlePlayLineItemExpiry(li)
	state, _ := fieldString(p, "subscriptionState")
	status := mapGooglePlayStatus(state, expiresAt, at)
	markTrial := s.googlePlayTrialOfferAllowed(googlePlayLineItemOfferID(li))
	userID := user.ID
	detail := "product=" + productID + " status=" + status
	_, err = s.store.ApplyGooglePlayEvent(ctx, store.GooglePlayEventTx{
		At: at,
		Subscription: &store.Subscription{
			OriginalTransactionID: store.GooglePlayOriginalTxID(purchaseToken),
			UserID:                &userID,
			ProductID:             productID,
			Tier:                  tier,
			Status:                status,
			Environment:           store.GooglePlayEnvironment,
			ExpiresAt:             expiresAt,
			AutoRenew:             googlePlayLineItemAutoRenew(li),
			UpdatedAt:             at,
		},
		RequireUnclaimed: obf == "",
		MarkTrial:        markTrial,
		TrialPurchaseAt:  googlePlayPurchaseStartTime(p),
		AuditActor:       "client",
		AuditAction:      "googleplay.client_sync",
		AuditSubject:     &userID,
		AuditDetail:      &detail,
	})
	if errors.Is(err, store.ErrSubscriptionOwnedByOther) {
		return apiError(http.StatusForbidden, "app_account_token_mismatch")
	}
	return err
}

func (s *Server) handleGooglePlayNotification(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		methodNotAllowed(w)
		return
	}
	if err := s.verifyGooglePlayOIDCToken(r.Context(), bearerToken(r)); s.fail(w, err) {
		return
	}
	body, err := ReadJSON(r)
	if s.fail(w, err) {
		return
	}
	msg, _ := body["message"].(map[string]any)
	if msg == nil {
		WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_request"))
		return
	}
	messageID, _ := fieldString(msg, "messageId")
	if messageID == "" {
		messageID, _ = fieldString(msg, "message_id")
	}
	messageID = strings.TrimSpace(messageID)
	if messageID == "" || len(messageID) > googlePlayMaxMsgID {
		WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_request"))
		return
	}
	dataB64, _ := fieldString(msg, "data")
	if dataB64 == "" {
		WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_request"))
		return
	}
	rawData, err := base64.StdEncoding.DecodeString(dataB64)
	if err != nil {
		if rawData, err = base64.RawStdEncoding.DecodeString(dataB64); err != nil {
			WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_request"))
			return
		}
	}
	var payload map[string]any
	if err := json.Unmarshal(rawData, &payload); err != nil || payload == nil {
		WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_request"))
		return
	}
	if s.cfg.GooglePlay == nil || s.cfg.GooglePlay.PackageName == "" {
		WriteError(w, s.log, errNotCfg)
		return
	}
	pkgName, ok := fieldString(payload, "packageName")
	if !ok || pkgName == "" {
		WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_request"))
		return
	}
	if pkgName != s.cfg.GooglePlay.PackageName {
		WriteError(w, s.log, apiError(http.StatusBadRequest, "package_mismatch"))
		return
	}
	eventTimeMs, ok := googlePlayInt64Value(payload["eventTimeMillis"])
	if !ok || eventTimeMs <= 0 {
		WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_request"))
		return
	}
	subNotif, ok := payload["subscriptionNotification"].(map[string]any)
	if !ok || subNotif == nil {
		WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_request"))
		return
	}
	purchaseToken, _ := fieldString(subNotif, "purchaseToken")
	if !validGooglePlayPurchaseToken(purchaseToken) {
		WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_request"))
		return
	}
	subscriptionID, _ := fieldString(subNotif, "subscriptionId")
	notifType := "notification"
	if n, ok := googlePlayInt64Value(subNotif["notificationType"]); ok {
		notifType = strconv.FormatInt(n, 10)
	}

	res, err := s.ingestGooglePlayNotification(r.Context(), messageID, notifType, sha256Hex(string(rawData)), eventTimeMs, subscriptionID, purchaseToken)
	if s.fail(w, err) {
		return
	}
	resp := map[string]any{
		"ok":        true,
		"eventId":   res.EventID,
		"duplicate": res.Duplicate,
		"stale":     res.Stale,
		"ignored":   res.Ignored || res.Duplicate || res.Stale,
	}
	if !res.Duplicate {
		resp["userId"] = res.UserID
	}
	WriteJSON(w, http.StatusOK, resp)
}

func googlePlayInt64Value(v any) (int64, bool) {
	if n, ok := numericClaim(v); ok {
		return n, true
	}
	if s, ok := v.(string); ok {
		n, err := strconv.ParseInt(strings.TrimSpace(s), 10, 64)
		return n, err == nil
	}
	return 0, false
}

func (s *Server) ingestGooglePlayNotification(ctx context.Context, messageID, notifType, payloadHash string, eventTimeMs int64, subscriptionID, purchaseToken string) (googlePlayNotificationResult, error) {
	p, err := s.fetchGooglePlaySubscription(ctx, purchaseToken)
	if err != nil {
		return googlePlayNotificationResult{}, err
	}
	if googlePlayTestPurchase(p) && !s.cfg.GooglePlayAllowTest {
		return googlePlayNotificationResult{}, apiError(http.StatusForbidden, "sandbox_not_allowed")
	}

	at := time.Now().Unix()
	li := s.pickGooglePlayNotificationLineItem(p, subscriptionID)
	productID, _ := fieldString(li, "productId")
	tier, tierOK := s.googlePlayTier(productID)
	if li == nil || !tierOK {
		detail := "event=" + messageID + " unknown_product"
		out, err := s.store.ApplyGooglePlayEvent(ctx, store.GooglePlayEventTx{
			EventID: messageID, Type: notifType, PayloadHash: payloadHash, At: at,
			AuditActor: "googleplay", AuditAction: "googleplay.unknown_product", AuditDetail: &detail,
		})
		return googlePlayNotificationResult{EventID: messageID, Duplicate: out.Duplicate, Ignored: true}, err
	}

	userID, mapped, err := s.resolveGooglePlayOwner(ctx, purchaseToken, p)
	if err != nil {
		return googlePlayNotificationResult{}, err
	}
	if !mapped {
		detail := "event=" + messageID + " unmapped"
		out, err := s.store.ApplyGooglePlayEvent(ctx, store.GooglePlayEventTx{
			EventID: messageID, Type: notifType, PayloadHash: payloadHash, At: at,
			AuditActor: "googleplay", AuditAction: "googleplay.unmapped", AuditDetail: &detail,
		})
		return googlePlayNotificationResult{EventID: messageID, Duplicate: out.Duplicate, Ignored: true}, err
	}

	expiresAt := googlePlayLineItemExpiry(li)
	state, _ := fieldString(p, "subscriptionState")
	status := mapGooglePlayStatus(state, expiresAt, at)
	markTrial := s.googlePlayTrialOfferAllowed(googlePlayLineItemOfferID(li))
	detail := "event=" + messageID + " status=" + status
	out, err := s.store.ApplyGooglePlayEvent(ctx, store.GooglePlayEventTx{
		EventID: messageID, Type: notifType, PayloadHash: payloadHash, At: at,
		Subscription: &store.Subscription{
			OriginalTransactionID: store.GooglePlayOriginalTxID(purchaseToken),
			UserID:                &userID,
			ProductID:             productID,
			Tier:                  tier,
			Status:                status,
			Environment:           store.GooglePlayEnvironment,
			ExpiresAt:             expiresAt,
			AutoRenew:             googlePlayLineItemAutoRenew(li),
			UpdatedAt:             at,
		},
		EventTimeMs:     eventTimeMs,
		MarkTrial:       markTrial,
		TrialPurchaseAt: googlePlayPurchaseStartTime(p),
		AuditActor:      "googleplay",
		AuditAction:     "googleplay.notification",
		AuditSubject:    &userID,
		AuditDetail:     &detail,
	})
	if err != nil {
		return googlePlayNotificationResult{}, err
	}
	return googlePlayNotificationResult{
		EventID: messageID, Duplicate: out.Duplicate, Stale: out.Stale, Ignored: out.Stale, UserID: &userID,
	}, nil
}

// resolveGooglePlayOwner 有 obfuscatedExternalAccountId 时按 app_account_token 找人；
// 无 obfuscated id 时只沿用 purchaseToken 已绑定的 owner，未映射返回 mapped=false。
func (s *Server) resolveGooglePlayOwner(ctx context.Context, purchaseToken string, p map[string]any) (string, bool, error) {
	obf := googlePlayObfuscatedAccountID(p)
	if obf != "" {
		u, found, err := s.store.FindUserByAppAccountToken(ctx, obf)
		if err != nil || !found || u.DeletedAt != nil {
			return "", false, err
		}
		return u.ID, true, nil
	}
	row, found, err := s.store.GetSubscription(ctx, store.GooglePlayOriginalTxID(purchaseToken))
	if err != nil || !found || row.UserID == nil || *row.UserID == "" {
		return "", false, err
	}
	u, uFound, err := s.store.FindUserByID(ctx, *row.UserID)
	if err != nil || !uFound || u.DeletedAt != nil {
		return "", false, err
	}
	return u.ID, true, nil
}

func (s *Server) verifyGooglePlayOIDCToken(ctx context.Context, token string) error {
	if s.cfg.GooglePlayNotificationAudience == "" || s.cfg.GooglePlayPubSubServiceAccount == "" {
		return errNotCfg
	}
	if token == "" {
		return apiError(http.StatusUnauthorized, "unauthorized")
	}
	cache := s.googlePlayJWKSFetcher()
	err := s.verifyGooglePlayOIDCWithJWKS(ctx, cache, token, false)
	if errors.Is(err, errJWKSRetryable) {
		err = s.verifyGooglePlayOIDCWithJWKS(ctx, cache, token, true)
	}
	if errors.Is(err, errJWKSRetryable) {
		return apiError(http.StatusUnauthorized, "unauthorized")
	}
	return err
}

func (s *Server) verifyGooglePlayOIDCWithJWKS(ctx context.Context, cache *jwksCache, token string, force bool) error {
	set, err := cache.fetch(ctx, force)
	if err != nil {
		return err
	}
	d, err := decodeJWS(token)
	if err != nil {
		return apiError(http.StatusUnauthorized, "unauthorized")
	}
	if alg, _ := d.Header["alg"].(string); alg != "RS256" {
		return apiError(http.StatusUnauthorized, "unauthorized")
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
		return errJWKSRetryable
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
		return errJWKSRetryable
	}
	if !validGooglePlayOIDCClaims(d.Claims, time.Now().Unix(), s.cfg.GooglePlayNotificationAudience, s.cfg.GooglePlayPubSubServiceAccount) {
		return apiError(http.StatusUnauthorized, "unauthorized")
	}
	return nil
}

func validGooglePlayOIDCClaims(claims map[string]any, now int64, audience, serviceAccount string) bool {
	iss, _ := fieldString(claims, "iss")
	if iss != googleIssuerBare && iss != googleIssuerHTTPS {
		return false
	}
	if audience == "" || !audienceMatches(claims["aud"], audience) {
		return false
	}
	exp, ok := numericClaim(claims["exp"])
	if !ok || exp <= now {
		return false
	}
	if v, exists := claims["iat"]; exists {
		iat, ok := numericClaim(v)
		if !ok || iat > now+clockSkew {
			return false
		}
	}
	if v, exists := claims["nbf"]; exists {
		if nbf, ok := numericClaim(v); !ok || nbf > now+clockSkew {
			return false
		}
	}
	email, ok := fieldString(claims, "email")
	if !ok || serviceAccount == "" || email != serviceAccount {
		return false
	}
	verified, ok := claims["email_verified"].(bool)
	return ok && verified
}
