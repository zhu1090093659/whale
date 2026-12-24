package relay

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"time"
)

const (
	tierFree              = "free"
	tierPlus              = "plus"
	tierPro               = "pro"
	plusStreamLimit int64 = 64
	plusDailyBytes  int64 = 2 << 30
	proStreamLimit  int64 = 128
	proDailyBytes   int64 = 8 << 30

	internalRelayHeader = "x-relay-internal"
	grantResponseLimit  = 8 << 10
	grantTimeout        = 5 * time.Second
)

var errGrantInvalid = errors.New("relay grant is invalid")

type LeaseQuota struct{ StreamLimit, DailyBytes int64 }

func quotaForTier(tier string) (LeaseQuota, bool) {
	switch tier {
	case tierPlus:
		return LeaseQuota{StreamLimit: plusStreamLimit, DailyBytes: plusDailyBytes}, true
	case tierPro:
		return LeaseQuota{StreamLimit: proStreamLimit, DailyBytes: proDailyBytes}, true
	default:
		return LeaseQuota{}, false
	}
}

type grantDecision struct {
	Tier      string `json:"tier"`
	ExpiresAt int64  `json:"expiresAt"`
}

type grantGate struct {
	url, secret string
	client      *http.Client
}

func newGrantGate(cfg *Config) *grantGate {
	if cfg.InternalSecret == "" {
		return nil
	}
	return &grantGate{url: cfg.GrantURL, secret: cfg.InternalSecret, client: &http.Client{Timeout: grantTimeout}}
}

func (g *grantGate) evaluate(ctx context.Context, grant string) (grantDecision, error) {
	payload, err := json.Marshal(map[string]string{"grant": grant})
	if err != nil {
		return grantDecision{}, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, g.url, bytes.NewReader(payload))
	if err != nil {
		return grantDecision{}, err
	}
	req.Header.Set("content-type", "application/json")
	req.Header.Set(internalRelayHeader, g.secret)
	resp, err := g.client.Do(req)
	if err != nil {
		return grantDecision{}, err
	}
	defer func() { _ = resp.Body.Close() }()
	body, err := io.ReadAll(io.LimitReader(resp.Body, grantResponseLimit))
	if err != nil {
		return grantDecision{}, err
	}
	switch {
	case resp.StatusCode == http.StatusOK:
		var d grantDecision
		if err := json.Unmarshal(body, &d); err != nil {
			return grantDecision{}, errGrantInvalid
		}
		return d, nil
	case resp.StatusCode >= 400 && resp.StatusCode < 500:
		return grantDecision{}, errGrantInvalid
	default:
		return grantDecision{}, fmt.Errorf("relay grant endpoint answered %d", resp.StatusCode)
	}
}
