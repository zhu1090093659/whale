package relay

import (
	"errors"
	"net/http"
)

const (
	errorCodeInvalidParams    = "invalid-params"
	errorCodeAuthFailed       = "auth-failed"
	errorCodeUnknownID        = "unknown-id"
	errorCodeRateLimited      = "rate-limited"
	errorCodeTierRequired     = "tier-required"
	errorCodeGrantInvalid     = "grant-invalid"
	errorCodeLeaseStale       = "lease-stale"
	errorCodeConnectorOffline = "connector-offline"
	errorCodeStreamLimit      = "stream-limit"
	errorCodeQuotaExceeded    = "quota-exceeded"
	errorCodeBridgeTimeout    = "bridge-timeout"
	errorCodeBridgeRefused    = "bridge-refused"
	errorCodeBridgeLost       = "bridge-lost"
	bridgeCredential          = "lease-secret"
)

type claimRequest struct {
	ID        string `json:"id"`
	Secret    string `json:"secret"`
	NewSecret string `json:"new_secret"`
	Origin    struct {
		Port int `json:"port"`
	} `json:"origin"`
	Plugin struct {
		Version string `json:"version"`
	} `json:"plugin"`
	Grant string `json:"grant"`
}

type releaseRequest struct {
	ID     string `json:"id"`
	Secret string `json:"secret"`
}

type claimResponse struct {
	Mode     string      `json:"mode"`
	Hostname string      `json:"hostname"`
	Bridge   bridgeGrant `json:"bridge"`
}

type bridgeGrant struct {
	Endpoint   string `json:"endpoint"`
	Instance   string `json:"instance"`
	Credential string `json:"credential"`
}

func controlError(code string, retryAfterMs int64) map[string]any {
	body := map[string]any{"error": code}
	if retryAfterMs > 0 {
		body["retryAfterMs"] = retryAfterMs
	}
	return body
}

func (s *Server) handleClaim(w http.ResponseWriter, r *http.Request) {
	var body claimRequest
	if err := decodeJSONObject(r, &body); err != nil ||
		!idPattern.MatchString(body.ID) || !secretPattern.MatchString(body.Secret) ||
		body.Origin.Port < 1 || body.Origin.Port > 65535 {
		writeErr(w, http.StatusBadRequest, errorCodeInvalidParams)
		return
	}
	now := s.now()
	var pluginVersion *string
	if v := body.Plugin.Version; v != "" {
		pluginVersion = &v
	}
	existing, found, err := s.leases.Lookup(r.Context(), body.ID)
	if err != nil {
		s.log.Error("read lease failed", "instance", body.ID, "detail", err.Error())
		writeErr(w, http.StatusInternalServerError, "internal")
		return
	}
	if found && !secretMatches(existing.SecretSHA256, body.Secret) {
		writeErr(w, http.StatusForbidden, errorCodeAuthFailed)
		return
	}
	if !found {
		if body.NewSecret == "" {
			writeErr(w, http.StatusNotFound, errorCodeUnknownID)
			return
		}
		if !secretPattern.MatchString(body.NewSecret) || body.NewSecret != body.Secret {
			writeErr(w, http.StatusBadRequest, errorCodeInvalidParams)
			return
		}
	}
	ip := clientIP(r)
	if exhausted, retry := s.claimLimits.exhausted(ip, body.ID); exhausted {
		writeJSON(w, http.StatusTooManyRequests, controlError(errorCodeRateLimited, retry.Milliseconds()))
		return
	}
	gated := s.grants != nil
	if gated {
		s.claimLimits.spend(ip, body.ID)
	}
	quota, refusal := s.admitByTier(r, body)
	if refusal != nil {
		writeJSON(w, refusal.status, refusal.body)
		return
	}
	hostname := s.cfg.hostnameOf(body.ID)
	owned, err := s.leases.Claim(r.Context(), body.ID, sha256Hex(body.Secret), hostname, now.Unix(), pluginVersion, quota)
	if err != nil {
		s.log.Error("claim lease failed", "instance", body.ID, "detail", err.Error())
		writeErr(w, http.StatusInternalServerError, "internal")
		return
	}
	if !owned {
		writeErr(w, http.StatusForbidden, errorCodeAuthFailed)
		return
	}
	s.bridge.setQuota(body.ID, quota)
	if !gated {
		s.claimLimits.spend(ip, body.ID)
	}
	s.log.Info("lease claimed", "instance", body.ID, "plugin", body.Plugin.Version, "refreshed", found)
	writeJSON(w, http.StatusOK, claimResponse{
		Mode:     "bridge",
		Hostname: hostname,
		Bridge:   bridgeGrant{Endpoint: s.cfg.ConnectorURL, Instance: body.ID, Credential: bridgeCredential},
	})
}

type claimRefusal struct {
	status int
	body   any
}

func (s *Server) admitByTier(r *http.Request, body claimRequest) (LeaseQuota, *claimRefusal) {
	if s.grants == nil {
		return LeaseQuota{}, nil
	}
	if body.Grant == "" {
		return LeaseQuota{}, &claimRefusal{http.StatusForbidden, controlError(errorCodeTierRequired, 0)}
	}
	decision, err := s.grants.evaluate(r.Context(), body.Grant)
	if errors.Is(err, errGrantInvalid) {
		return LeaseQuota{}, &claimRefusal{http.StatusForbidden, controlError(errorCodeGrantInvalid, 0)}
	}
	if err != nil {
		s.log.Warn("relay grant evaluation failed", "instance", body.ID, "detail", err.Error())
		return LeaseQuota{}, &claimRefusal{http.StatusInternalServerError, errorBody("internal")}
	}
	quota, paid := quotaForTier(decision.Tier)
	if !paid {
		return LeaseQuota{}, &claimRefusal{http.StatusForbidden, controlError(errorCodeTierRequired, 0)}
	}
	return quota, nil
}

func (s *Server) handleRelease(w http.ResponseWriter, r *http.Request) {
	var body releaseRequest
	if err := decodeJSONObject(r, &body); err != nil || !idPattern.MatchString(body.ID) || !secretPattern.MatchString(body.Secret) {
		writeErr(w, http.StatusBadRequest, errorCodeInvalidParams)
		return
	}
	existing, found, err := s.leases.Lookup(r.Context(), body.ID)
	if err != nil {
		s.log.Error("read lease failed", "instance", body.ID, "detail", err.Error())
		writeErr(w, http.StatusInternalServerError, "internal")
		return
	}
	if !found || !secretMatches(existing.SecretSHA256, body.Secret) {
		writeErr(w, http.StatusForbidden, errorCodeAuthFailed)
		return
	}
	if err := s.leases.Release(r.Context(), body.ID, s.now().Unix()); err != nil {
		s.log.Error("release lease failed", "instance", body.ID, "detail", err.Error())
		writeErr(w, http.StatusInternalServerError, "internal")
		return
	}
	s.bridge.evict(body.ID, "lease-released")
	if s.rendezvous != nil {
		s.rendezvous.evictLease(body.ID)
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}
