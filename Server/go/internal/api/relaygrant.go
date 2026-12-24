package api

import (
	"context"
	"net/http"
	"time"

	"dsh/accountservice/internal/netutil"
	"dsh/accountservice/internal/store"
)

const (
	relayGrantPath               = "/v1/relay/grant"
	internalRelayGrantPath       = "/internal/relay/grant"
	grantScope                   = "relay.claim"
	grantTTLSeconds        int64 = 30 * 24 * 60 * 60
	internalRelayHeader          = "x-relay-internal"
)

type grantHeader = hs256Header
type grantClaims struct {
	Sub string `json:"sub"`
	Scp string `json:"scp"`
	Iat int64  `json:"iat"`
	Exp int64  `json:"exp"`
}
type relayGrantResponse struct {
	Grant     string `json:"grant"`
	ExpiresAt int64  `json:"expiresAt"`
	Tier      string `json:"tier"`
}
type relayGrantDecision struct {
	Tier      string `json:"tier"`
	ExpiresAt int64  `json:"expiresAt"`
}

func issueRelayGrant(secret, userID string, issuedAt int64) (string, int64, error) {
	exp := issuedAt + grantTTLSeconds
	tok, err := signHS256JWT(secret, grantClaims{Sub: userID, Scp: grantScope, Iat: issuedAt, Exp: exp})
	return tok, exp, err
}

func verifyRelayGrant(secret, grant string, now int64) (grantClaims, bool) {
	var c grantClaims
	if !verifyHS256JWT(secret, grant, true, &c) || c.Sub == "" || c.Scp != grantScope || c.Exp <= now {
		return grantClaims{}, false
	}
	return c, true
}

// tierOf returns active tier; missing, deleted, suspended (GO-06), or expired -> free.
func (s *Server) tierOf(ctx context.Context, userID string) (string, error) {
	u, ok, err := s.store.FindUserByID(ctx, userID)
	if err != nil || !ok || u.DeletedAt != nil || u.Suspended == 1 {
		return "free", err
	}
	ent, found, err := s.store.LoadEntitlement(ctx, userID)
	if err != nil || !found || (ent.ExpiresAt != nil && *ent.ExpiresAt <= time.Now().Unix()) {
		return "free", err
	}
	return store.NormalizeTier(ent.Tier), nil
}

func (s *Server) handleRelayGrant(w http.ResponseWriter, r *http.Request, authed authedRequest) {
	if s.cfg.RelayGrantSecret == "" {
		WriteError(w, s.log, errNotCfg)
		return
	}
	tier, err := s.tierOf(r.Context(), authed.User.ID)
	if s.fail(w, err) {
		return
	}
	if tier != "plus" && tier != "pro" {
		WriteError(w, s.log, apiError(http.StatusForbidden, "tier-required"))
		return
	}
	if grant, exp, err := issueRelayGrant(s.cfg.RelayGrantSecret, authed.User.ID, time.Now().Unix()); !s.fail(w, err) {
		WriteJSON(w, http.StatusOK, relayGrantResponse{Grant: grant, ExpiresAt: exp, Tier: tier})
	}
}

func (s *Server) handleInternalRelayGrant(w http.ResponseWriter, r *http.Request) {
	if !netutil.IsLoopbackRemote(r.RemoteAddr) || s.cfg.RelayInternalSecret == "" ||
		!netutil.TimingSafeEqualString(s.cfg.RelayInternalSecret, r.Header.Get(internalRelayHeader)) {
		WriteJSON(w, http.StatusForbidden, errorBody("grant-invalid"))
		return
	}
	body, err := ReadJSON(r)
	grant, ok := fieldString(body, "grant")
	claims, valid := verifyRelayGrant(s.cfg.RelayGrantSecret, grant, time.Now().Unix())
	if err != nil || !ok || !valid {
		WriteJSON(w, http.StatusForbidden, errorBody("grant-invalid"))
		return
	}
	if tier, err := s.tierOf(r.Context(), claims.Sub); !s.fail(w, err) {
		WriteJSON(w, http.StatusOK, relayGrantDecision{Tier: tier, ExpiresAt: claims.Exp})
	}
}
