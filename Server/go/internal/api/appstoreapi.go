package api

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/store"
)

const (
	appStoreRefreshFloorSeconds = 60
	appStoreTokenTTL            = 300
)

var appStoreStatusByCode = map[int64]string{
	1: "active", 2: "expired", 3: "billing_retry", 4: "grace_period", 5: "revoked",
}

type appStoreLookup struct {
	Status                             int64
	ProductID, OfferDiscount           string
	ExpiresAt, PurchaseDate, OfferType *int64
}

func needsAppStoreRefresh(ent store.Entitlement, found bool, now int64) bool {
	return !found || (ent.ExpiresAt != nil && *ent.ExpiresAt <= now)
}

func (s *Server) syncEntitlementFromAppStore(ctx context.Context, userID string) bool {
	if s.cfg.AppStore == nil {
		return false
	}
	row, found, err := s.store.LatestSubscription(ctx, userID)
	at := time.Now().Unix()
	if err != nil || !found || row.Environment == "googleplay" || row.UpdatedAt > at-appStoreRefreshFloorSeconds {
		return false
	}
	warnErr := func(err error) bool {
		var apiErr *APIError
		if errors.As(err, &apiErr) {
			s.log.Warn("appstore sync failed", "code", apiErr.Code)
		} else {
			s.log.Warn("appstore sync failed", "detail", err.Error())
		}
		return false
	}
	lookup, err := s.lookupSubscription(ctx, row.OriginalTransactionID, row.Environment)
	if err != nil {
		return warnErr(err)
	}
	if lookup == nil {
		_ = s.store.UpdateSubscriptionLookup(ctx, row.OriginalTransactionID, nil, at)
		return false
	}
	tier, ok := store.TierForProduct(s.cfg.AppleBundleID, lookup.ProductID)
	if !ok {
		return false
	}
	status := "unknown"
	if v, ok := appStoreStatusByCode[lookup.Status]; ok {
		status = v
	}
	patch := store.Subscription{ProductID: lookup.ProductID, Tier: tier, Status: status, ExpiresAt: lookup.ExpiresAt}
	if err := s.store.UpdateSubscriptionLookup(ctx, row.OriginalTransactionID, &patch, at); err != nil {
		return warnErr(err)
	}
	if (lookup.OfferType != nil && *lookup.OfferType == 1) || lookup.OfferDiscount == "FREE_TRIAL" {
		var pd int64
		if lookup.PurchaseDate != nil {
			pd = *lookup.PurchaseDate
		}
		if err := s.store.MarkTrialConsumed(ctx, userID, pd/1000); err != nil {
			return warnErr(err)
		}
	}
	if err := s.store.RecomputeEntitlement(ctx, userID); err != nil {
		return warnErr(err)
	}
	detail := "status=" + strconv.FormatInt(lookup.Status, 10)
	if err := s.store.AppendAudit(ctx, "appstore", "appstore.sync", &userID, &detail); err != nil {
		return warnErr(err)
	}
	return true
}

func (s *Server) lookupSubscription(ctx context.Context, origTxID, env string) (*appStoreLookup, error) {
	cfg := s.cfg.AppStore
	if cfg == nil {
		return nil, nil
	}
	base := s.cfg.AppStoreAPIBase
	if env == "Sandbox" {
		base = s.cfg.AppStoreSandboxBase
	}
	token, err := mintAppStoreToken(s.cfg.AppleBundleID, cfg)
	if err != nil {
		return nil, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, strings.TrimRight(base, "/")+"/inApps/v1/subscriptions/"+url.PathEscape(origTxID), nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("authorization", "Bearer "+token)
	req.Header.Set("accept", "application/json")
	resp, err := s.storeClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		return nil, nil
	}
	if resp.StatusCode/100 != 2 {
		return nil, apiError(http.StatusBadGateway, "appstore_api_"+strconv.Itoa(resp.StatusCode))
	}
	var body struct {
		Data []struct {
			LastTransactions []struct {
				Status                int64  `json:"status"`
				SignedTransactionInfo string `json:"signedTransactionInfo"`
			} `json:"lastTransactions"`
		} `json:"data"`
	}
	if json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&body) != nil {
		return nil, apiError(http.StatusBadGateway, "appstore_api_invalid")
	}
	if len(body.Data) == 0 || len(body.Data[0].LastTransactions) == 0 || body.Data[0].LastTransactions[0].SignedTransactionInfo == "" {
		return nil, nil
	}
	last := body.Data[0].LastTransactions[0]
	txMap, err := verifySignedPayload(last.SignedTransactionInfo, s.appstoreRoots)
	if err != nil {
		return nil, err
	}
	prodID, _ := fieldString(txMap, "productId")
	offerDisc, _ := fieldString(txMap, "offerDiscountType")
	return &appStoreLookup{
		Status: last.Status, ProductID: prodID, OfferDiscount: offerDisc,
		ExpiresAt: millisField(txMap, "expiresDate"), PurchaseDate: numberField(txMap, "purchaseDate"), OfferType: numberField(txMap, "offerType"),
	}, nil
}

func mintAppStoreToken(bundleID string, cfg *config.AppStore) (string, error) {
	pk, err := importP8PrivateKey(cfg.PrivateKeyPEM)
	if err != nil {
		return "", apiError(http.StatusInternalServerError, "appstore_key_invalid")
	}
	iat := time.Now().Unix()
	return signES256JWT(pk,
		struct {
			Alg string `json:"alg"`
			Kid string `json:"kid"`
			Typ string `json:"typ"`
		}{"ES256", cfg.KeyID, "JWT"},
		struct {
			Iss string `json:"iss"`
			Iat int64  `json:"iat"`
			Exp int64  `json:"exp"`
			Aud string `json:"aud"`
			Bid string `json:"bid"`
		}{cfg.IssuerID, iat, iat + appStoreTokenTTL, "appstoreconnect-v1", bundleID})
}
