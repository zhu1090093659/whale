package api

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"

	"dsh/accountservice/internal/store"
)

type notificationResult struct {
	EventID   string
	Duplicate bool
	UserID    *string
}

func (s *Server) handleAppStoreTransactionSync(w http.ResponseWriter, r *http.Request, authed authedRequest) {
	body, err := ReadJSON(r)
	if s.fail(w, err) {
		return
	}
	signedTx, _ := fieldString(body, "signedTransactionInfo")
	if strings.TrimSpace(signedTx) == "" {
		WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_request"))
		return
	}
	if err := s.syncClientAppStoreTransaction(r.Context(), authed.User, signedTx); s.fail(w, err) {
		return
	}
	profile, err := s.meResponse(r.Context(), authed.User.ID)
	if s.fail(w, err) {
		return
	}
	WriteJSON(w, http.StatusOK, map[string]any{"entitlement": profile.Entitlement})
}

func (s *Server) syncClientAppStoreTransaction(ctx context.Context, user store.User, signedTx string) error {
	txMap, err := verifySignedPayload(signedTx, s.appstoreRoots)
	if err != nil {
		return err
	}
	if s.cfg.AppleBundleID != "" {
		bid, ok := fieldString(txMap, "bundleId")
		if !ok || bid != s.cfg.AppleBundleID {
			return apiError(http.StatusBadRequest, "bundle_mismatch")
		}
	}
	env := "Unknown"
	if v, ok := fieldString(txMap, "environment"); ok && v != "" {
		env = v
	}
	if strings.EqualFold(env, "Sandbox") && !s.cfg.AllowAppStoreSandbox {
		return apiError(http.StatusForbidden, "sandbox_not_allowed")
	}
	productID, hasProduct := fieldString(txMap, "productId")
	tier := ""
	if hasProduct {
		tier, _ = store.TierForProduct(s.cfg.AppleBundleID, productID)
	}
	if tier == "" {
		return apiError(http.StatusBadRequest, "unknown_product")
	}
	origTxID, _ := fieldString(txMap, "originalTransactionId")
	if strings.TrimSpace(origTxID) == "" {
		return apiError(http.StatusBadRequest, "invalid_request")
	}
	tok, _ := fieldString(txMap, "appAccountToken")
	tok = strings.TrimSpace(tok)
	if tok != "" && !strings.EqualFold(tok, user.AppAccountToken) {
		return apiError(http.StatusForbidden, "app_account_token_mismatch")
	}

	at := time.Now().Unix()
	expiresAt := millisField(txMap, "expiresDate")
	revocationDate := millisField(txMap, "revocationDate")
	status := "active"
	if revocationDate != nil && *revocationDate > 0 {
		status = "revoked"
	} else if expiresAt != nil && *expiresAt <= at {
		status = "expired"
	}

	offerType, _ := numericClaim(txMap["offerType"])
	offerDiscount, _ := fieldString(txMap, "offerDiscountType")
	markTrial := offerType == 1 || offerDiscount == "FREE_TRIAL"
	var trialAt int64
	if markTrial {
		if pd, ok := numericClaim(txMap["purchaseDate"]); ok {
			trialAt = pd / 1000
		}
	}
	signedDateMs, _ := numericClaim(txMap["signedDate"])
	userID := user.ID
	detail := "orig=" + origTxID + " env=" + env + " status=" + status
	_, err = s.store.SyncClientAppStoreTransaction(ctx, store.ClientTransactionSync{
		Subscription: store.Subscription{
			OriginalTransactionID: origTxID,
			UserID:                &userID,
			ProductID:             productID,
			Tier:                  tier,
			Status:                status,
			Environment:           env,
			ExpiresAt:             expiresAt,
			UpdatedAt:             at,
		},
		SignedDateMs:     signedDateMs,
		RequireUnclaimed: tok == "",
		MarkTrial:        markTrial,
		TrialPurchaseAt:  trialAt,
		AuditDetail:      &detail,
	})
	if errors.Is(err, store.ErrSubscriptionOwnedByOther) {
		return apiError(http.StatusForbidden, "app_account_token_mismatch")
	}
	return err
}

func (s *Server) handleAppStoreNotification(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		methodNotAllowed(w)
		return
	}
	body, err := ReadJSON(r)
	if err != nil {
		WriteError(w, s.log, err)
		return
	}
	signedPayload, _ := fieldString(body, "signedPayload")
	if signedPayload == "" {
		WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_request"))
		return
	}
	res, err := s.ingestAppStoreNotification(r.Context(), signedPayload)
	if err != nil {
		WriteError(w, s.log, err)
		return
	}
	resp := map[string]any{"ok": true, "eventId": res.EventID, "duplicate": res.Duplicate}
	if !res.Duplicate {
		if res.UserID == nil {
			resp["userId"] = nil
		} else {
			resp["userId"] = *res.UserID
		}
	}
	WriteJSON(w, http.StatusOK, resp)
}

func (s *Server) ingestAppStoreNotification(ctx context.Context, signedPayload string) (notificationResult, error) {
	payload, err := verifySignedPayload(signedPayload, s.appstoreRoots)
	if err != nil {
		return notificationResult{}, err
	}
	payloadHash := sha256Hex(signedPayload)
	eventID, _ := fieldString(payload, "notificationUUID")
	if eventID == "" {
		eventID = payloadHash
	}
	notifType := "UNKNOWN"
	if v, ok := payload["notificationType"]; ok && v != nil {
		notifType = fmt.Sprint(v)
	}
	data, _ := payload["data"].(map[string]any)
	env := "Unknown"
	if v, ok := fieldString(data, "environment"); ok {
		env = v
	}
	if strings.EqualFold(env, "Sandbox") && !s.cfg.AllowAppStoreSandbox {
		return notificationResult{}, apiError(http.StatusForbidden, "sandbox_not_allowed")
	}
	if s.cfg.AppleBundleID != "" {
		if bid, ok := fieldString(data, "bundleId"); ok && bid != "" && bid != s.cfg.AppleBundleID {
			return notificationResult{}, apiError(http.StatusBadRequest, "bundle_mismatch")
		}
	}

	var txMap, renewal map[string]any
	if signed, ok := fieldString(data, "signedTransactionInfo"); ok && signed != "" {
		if txMap, err = verifySignedPayload(signed, s.appstoreRoots); err != nil {
			return notificationResult{}, err
		}
		if s.cfg.AppleBundleID != "" {
			if bid, ok := fieldString(txMap, "bundleId"); ok && bid != "" && bid != s.cfg.AppleBundleID {
				return notificationResult{}, apiError(http.StatusBadRequest, "bundle_mismatch")
			}
		}
		if txEnv, ok := fieldString(txMap, "environment"); ok && strings.EqualFold(txEnv, "Sandbox") && !s.cfg.AllowAppStoreSandbox {
			return notificationResult{}, apiError(http.StatusForbidden, "sandbox_not_allowed")
		}
	}
	if signed, ok := fieldString(data, "signedRenewalInfo"); ok && signed != "" {
		if renewal, err = verifySignedPayload(signed, s.appstoreRoots); err != nil {
			return notificationResult{}, err
		}
	}

	at := time.Now().Unix()
	baseTx := func(action string, subject *string, detail string) store.AppStoreNotificationTx {
		return store.AppStoreNotificationTx{
			EventID: eventID, NotificationType: notifType, PayloadHash: payloadHash, At: at,
			AuditActor: "appstore", AuditAction: action, AuditSubject: subject, AuditDetail: &detail,
		}
	}
	commitResult := func(in store.AppStoreNotificationTx, userID *string) (notificationResult, error) {
		out, err := s.store.IngestAppStoreNotification(ctx, in)
		if err != nil {
			return notificationResult{}, err
		}
		if out.Duplicate {
			return notificationResult{EventID: eventID, Duplicate: true}, nil
		}
		return notificationResult{EventID: eventID, UserID: userID}, nil
	}

	signedDateMs, _ := numericClaim(payload["signedDate"])
	if signedDateMs <= 0 && txMap != nil {
		signedDateMs, _ = numericClaim(txMap["signedDate"])
	}
	productID, hasProduct := fieldString(txMap, "productId")
	tier := ""
	if txMap != nil && hasProduct {
		tier, _ = store.TierForProduct(s.cfg.AppleBundleID, productID)
	}
	if txMap == nil || tier == "" {
		prod := "none"
		if hasProduct {
			prod = productID
		}
		return commitResult(baseTx("appstore.unknown_product", nil, "event="+eventID+" env="+env+" product="+prod), nil)
	}

	tok, _ := fieldString(txMap, "appAccountToken")
	tok = strings.ToLower(tok)
	user, found := store.User{}, false
	if tok != "" {
		if user, found, err = s.store.FindUserByAppAccountToken(ctx, tok); err != nil {
			return notificationResult{}, err
		}
	}
	if !found {
		mapped := "absent"
		if tok != "" {
			mapped = tok
		}
		return commitResult(baseTx("appstore.unmapped", nil, "event="+eventID+" env="+env+" type="+notifType+" app_account_token="+mapped), nil)
	}

	subtype, _ := fieldString(payload, "subtype")
	status, knownStatus := appStoreStatusFor(notifType, subtype)
	userID := user.ID
	if !knownStatus {
		return commitResult(baseTx("appstore.ignored_notification", &userID, "event="+eventID+" env="+env+" type="+notifType), &userID)
	}

	origTxID, _ := fieldString(txMap, "originalTransactionId")
	offerType, _ := numericClaim(txMap["offerType"])
	offerDiscount, _ := fieldString(txMap, "offerDiscountType")
	markTrial := offerType == 1 || offerDiscount == "FREE_TRIAL"
	var trialAt int64
	if markTrial {
		if pd, ok := numericClaim(txMap["purchaseDate"]); ok {
			trialAt = pd / 1000
		}
	}
	sub := store.Subscription{
		OriginalTransactionID: origTxID, UserID: &userID, ProductID: productID, Tier: tier, Status: status,
		Environment: env, ExpiresAt: millisField(txMap, "expiresDate"), AutoRenew: numberField(renewal, "autoRenewStatus"), UpdatedAt: at,
	}
	in := baseTx("notification."+notifType, &userID, "event="+eventID+" env="+env+" status="+status)
	in.SignedDateMs, in.Subscription, in.MarkTrial, in.TrialPurchaseAt = signedDateMs, &sub, markTrial, trialAt
	return commitResult(in, &userID)
}

// appStoreStatusFor maps known notification types; unknown returns false (CE-02).
func appStoreStatusFor(notifType, subtype string) (string, bool) {
	switch notifType {
	case "SUBSCRIBED", "DID_RENEW", "RENEWAL_EXTENDED", "OFFER_REDEEMED", "PRICE_INCREASE", "DID_CHANGE_RENEWAL_STATUS":
		return "active", true
	case "DID_FAIL_TO_RENEW":
		if subtype == "GRACE_PERIOD" {
			return "grace_period", true
		}
		return "billing_retry", true
	case "EXPIRED", "GRACE_PERIOD_EXPIRED":
		return "expired", true
	case "REFUND":
		return "refunded", true
	case "REVOKE":
		return "revoked", true
	default:
		return "", false
	}
}

func numberField(body map[string]any, key string) *int64 {
	if body == nil {
		return nil
	}
	v, ok := numericClaim(body[key])
	if !ok {
		return nil
	}
	return &v
}

func millisField(body map[string]any, key string) *int64 {
	v := numberField(body, key)
	if v == nil {
		return nil
	}
	s := *v / 1000
	return &s
}
