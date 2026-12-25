package api

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
	"unicode"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/store"
)

const (
	googlePlayOAuthScope       = "https://www.googleapis.com/auth/androidpublisher"
	googlePlayTokenLifetimeSec = int64(3600)
	googlePlayMaxTokenLen      = 4096
	googlePlayMaxBodyBytes     = 1 << 20
)

var errGooglePlayUnavailable = apiError(http.StatusBadGateway, "googleplay_unavailable")

func (s *Server) googlePlayAPIBase() string {
	if s.cfg.GooglePlayAPIBase != "" {
		return s.cfg.GooglePlayAPIBase
	}
	return config.DefaultGooglePlayAPIBase
}

func (s *Server) googlePlayTokenURL() string {
	if s.cfg.GooglePlayTokenURL != "" {
		return s.cfg.GooglePlayTokenURL
	}
	return config.DefaultGooglePlayTokenURL
}

func (s *Server) googlePlayJWKSURL() string {
	if s.cfg.GooglePlayJWKSURL != "" {
		return s.cfg.GooglePlayJWKSURL
	}
	return config.DefaultGooglePlayJWKSURL
}

func (s *Server) googlePlayPlusProductID() string {
	if s.cfg.GooglePlayPlusProductID != "" {
		return s.cfg.GooglePlayPlusProductID
	}
	return config.DefaultGooglePlayPlusProduct
}

func (s *Server) googlePlayProProductID() string {
	if s.cfg.GooglePlayProProductID != "" {
		return s.cfg.GooglePlayProProductID
	}
	return config.DefaultGooglePlayProProduct
}

func (s *Server) googlePlayTier(productID string) (string, bool) {
	return store.TierForGooglePlayProduct(s.googlePlayPlusProductID(), s.googlePlayProProductID(), productID)
}

func (s *Server) googlePlayTrialOfferAllowed(offerID string) bool {
	if offerID == "" {
		return false
	}
	for _, allowed := range s.cfg.GooglePlayTrialOfferIDs {
		if allowed == offerID {
			return true
		}
	}
	return false
}

func (s *Server) googlePlayHTTPClient() *http.Client {
	if s.storeClient != nil {
		return s.storeClient
	}
	return &http.Client{Timeout: 15 * time.Second}
}

func (s *Server) googlePlayJWKSFetcher() *jwksCache {
	url := s.googlePlayJWKSURL()
	s.googlePlayJWKSMu.Lock()
	defer s.googlePlayJWKSMu.Unlock()
	if s.googlePlayJWKS == nil || s.googlePlayJWKS.url != url {
		s.googlePlayJWKS = &jwksCache{url: url, client: s.googlePlayHTTPClient(), ttl: jwksTTL, forceInterval: jwksForceInterval, now: time.Now}
	}
	return s.googlePlayJWKS
}

// googlePlayAccessToken 返回缓存的 Android Publisher OAuth access token，互斥锁内完成获取保证并发单 flight。
func (s *Server) googlePlayAccessToken(ctx context.Context) (string, error) {
	cfg := s.cfg.GooglePlay
	if cfg == nil || cfg.ClientEmail == "" || cfg.PrivateKey == "" {
		return "", errNotCfg
	}
	tokenURL := s.googlePlayTokenURL()
	key := sha256Hex(cfg.ClientEmail + "|" + cfg.PrivateKey + "|" + tokenURL + "|" + googlePlayOAuthScope)
	now := time.Now()
	s.googlePlayMu.Lock()
	defer s.googlePlayMu.Unlock()
	if s.googlePlayTokenCache != nil && s.googlePlayTokenCache.key == key && now.Before(s.googlePlayTokenCache.expiresAt) {
		return s.googlePlayTokenCache.token, nil
	}
	pk, err := importFCMPrivateKey(cfg.PrivateKey)
	if err != nil {
		return "", errNotCfg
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
		}{cfg.ClientEmail, googlePlayOAuthScope, tokenURL, iat, iat + googlePlayTokenLifetimeSec})
	if err != nil {
		return "", errNotCfg
	}
	form := url.Values{
		"grant_type": {"urn:ietf:params:oauth:grant-type:jwt-bearer"},
		"assertion":  {assertion},
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, tokenURL, strings.NewReader(form.Encode()))
	if err != nil {
		return "", apiError(http.StatusBadGateway, "googleplay_auth_failed")
	}
	req.Header.Set("content-type", "application/x-www-form-urlencoded")
	req.Header.Set("accept", "application/json")
	resp, err := s.googlePlayHTTPClient().Do(req)
	if err != nil {
		return "", apiError(http.StatusBadGateway, "googleplay_auth_failed")
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	if err != nil || resp.StatusCode/100 != 2 {
		return "", apiError(http.StatusBadGateway, "googleplay_auth_failed")
	}
	var decoded struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   any    `json:"expires_in"`
	}
	if err := json.Unmarshal(raw, &decoded); err != nil || decoded.AccessToken == "" {
		return "", apiError(http.StatusBadGateway, "googleplay_auth_failed")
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
	s.googlePlayTokenCache = &fcmTokenCache{key: key, token: decoded.AccessToken, expiresAt: now.Add(time.Duration(cacheSec) * time.Second)}
	return decoded.AccessToken, nil
}

// fetchGooglePlaySubscription 从 Google Android Publisher 拉取 subscriptionsv2 当前状态；错误绝不携带 purchaseToken 或响应体。
func (s *Server) fetchGooglePlaySubscription(ctx context.Context, purchaseToken string) (map[string]any, error) {
	cfg := s.cfg.GooglePlay
	if cfg == nil || cfg.PackageName == "" {
		return nil, errNotCfg
	}
	token, err := s.googlePlayAccessToken(ctx)
	if err != nil {
		return nil, err
	}
	endpoint := strings.TrimRight(s.googlePlayAPIBase(), "/") +
		"/androidpublisher/v3/applications/" + url.PathEscape(cfg.PackageName) +
		"/purchases/subscriptionsv2/tokens/" + url.PathEscape(purchaseToken)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return nil, errGooglePlayUnavailable
	}
	req.Header.Set("authorization", "Bearer "+token)
	req.Header.Set("accept", "application/json")
	resp, err := s.googlePlayHTTPClient().Do(req)
	if err != nil {
		return nil, errGooglePlayUnavailable
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, googlePlayMaxBodyBytes))
	if err != nil || resp.StatusCode/100 != 2 {
		return nil, errGooglePlayUnavailable
	}
	var body map[string]any
	if err := json.Unmarshal(raw, &body); err != nil || body == nil {
		return nil, errGooglePlayUnavailable
	}
	return body, nil
}

func googlePlayLineItems(p map[string]any) []map[string]any {
	raw, _ := p["lineItems"].([]any)
	out := make([]map[string]any, 0, len(raw))
	for _, item := range raw {
		if m, ok := item.(map[string]any); ok {
			out = append(out, m)
		}
	}
	return out
}

func findGooglePlayLineItem(p map[string]any, productID string) map[string]any {
	if productID == "" {
		return nil
	}
	for _, li := range googlePlayLineItems(p) {
		if pid, ok := fieldString(li, "productId"); ok && pid == productID {
			return li
		}
	}
	return nil
}

// pickGooglePlayNotificationLineItem 优先选 subscriptionId 对应 lineItem，否则选第一个已知档位或首个 lineItem。
func (s *Server) pickGooglePlayNotificationLineItem(p map[string]any, subscriptionID string) map[string]any {
	items := googlePlayLineItems(p)
	if subscriptionID != "" {
		if li := findGooglePlayLineItem(p, subscriptionID); li != nil {
			return li
		}
	}
	for _, li := range items {
		if pid, ok := fieldString(li, "productId"); ok {
			if _, tierOK := s.googlePlayTier(pid); tierOK {
				return li
			}
		}
	}
	if len(items) > 0 {
		return items[0]
	}
	return nil
}

func googlePlayLineItemExpiry(li map[string]any) *int64 {
	if li == nil {
		return nil
	}
	s, ok := fieldString(li, "expiryTime")
	if !ok || strings.TrimSpace(s) == "" {
		return nil
	}
	t, err := time.Parse(time.RFC3339, strings.TrimSpace(s))
	if err != nil {
		return nil
	}
	sec := t.Unix()
	return &sec
}

func googlePlayLineItemAutoRenew(li map[string]any) *int64 {
	if li == nil {
		return nil
	}
	if plan, ok := li["autoRenewingPlan"].(map[string]any); ok {
		if enabled, ok := plan["autoRenewEnabled"].(bool); ok {
			v := int64(0)
			if enabled {
				v = 1
			}
			return &v
		}
	}
	if enabled, ok := li["autoRenewEnabled"].(bool); ok {
		v := int64(0)
		if enabled {
			v = 1
		}
		return &v
	}
	return nil
}

func googlePlayLineItemOfferID(li map[string]any) string {
	if li == nil {
		return ""
	}
	if details, ok := li["offerDetails"].(map[string]any); ok {
		if offerID, ok := fieldString(details, "offerId"); ok {
			return offerID
		}
	}
	return ""
}

func googlePlayPurchaseStartTime(p map[string]any) int64 {
	if s, ok := fieldString(p, "startTime"); ok {
		if t, err := time.Parse(time.RFC3339, strings.TrimSpace(s)); err == nil {
			return t.Unix()
		}
	}
	return time.Now().Unix()
}

func googlePlayTestPurchase(p map[string]any) bool {
	v, exists := p["testPurchase"]
	if !exists || v == nil {
		return false
	}
	if b, ok := v.(bool); ok {
		return b
	}
	return true
}

func googlePlayObfuscatedAccountID(p map[string]any) string {
	if ids, ok := p["externalAccountIdentifiers"].(map[string]any); ok {
		if id, ok := fieldString(ids, "obfuscatedExternalAccountId"); ok {
			return strings.TrimSpace(id)
		}
	}
	return ""
}

// mapGooglePlayStatus 将 SubscriptionPurchaseV2.subscriptionState 映射为本地 subscriptions.status。
func mapGooglePlayStatus(state string, expiresAt *int64, now int64) string {
	short := strings.TrimPrefix(strings.TrimSpace(state), "SUBSCRIPTION_STATE_")
	switch short {
	case "ACTIVE":
		if expiresAt != nil && *expiresAt <= now {
			return "expired"
		}
		return "active"
	case "CANCELED":
		if expiresAt != nil && *expiresAt > now {
			return "active"
		}
		return "expired"
	case "IN_GRACE_PERIOD":
		return "grace_period"
	case "ON_HOLD":
		return "billing_retry"
	case "PAUSED":
		return "paused"
	case "EXPIRED":
		return "expired"
	case "PENDING":
		return "pending"
	case "PENDING_PURCHASE_CANCELED":
		return "cancelled"
	case "REVOKED":
		return "revoked"
	default:
		return "unknown"
	}
}

func validGooglePlayPurchaseToken(token string) bool {
	if token == "" || len(token) > googlePlayMaxTokenLen || strings.TrimSpace(token) != token {
		return false
	}
	for _, r := range token {
		if unicode.IsSpace(r) || unicode.IsControl(r) {
			return false
		}
	}
	return true
}
