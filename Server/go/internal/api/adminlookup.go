package api

import (
	"net/http"
	"strings"
)

const (
	adminLookupPath   = "/v1/admin/users/lookup"
	adminLookupAction = "admin.lookup_user"
)

type adminLookupResponse struct {
	UserID string `json:"user_id"`
	Email  string `json:"email"`
}

func (s *Server) handleAdminUserLookup(w http.ResponseWriter, r *http.Request, method string) {
	identity, ok := s.adminIdentity(r)
	if !ok {
		WriteJSON(w, http.StatusUnauthorized, errorBody("unauthorized"))
		return
	}
	if method != http.MethodPost {
		methodNotAllowed(w)
		return
	}
	body, err := ReadJSON(r)
	if s.fail(w, err) {
		return
	}
	raw, ok := fieldString(body, "email")
	email, valid := normalizeLookupEmail(raw)
	if !ok || !valid {
		WriteJSON(w, http.StatusBadRequest, errorBody("invalid_request"))
		return
	}
	user, found, err := s.store.FindUserByEmail(r.Context(), email)
	if s.fail(w, err) {
		return
	}
	detail := "email=" + maskEmail(email)
	var subject *string
	if found {
		subject = &user.ID
	}
	if s.fail(w, s.store.AppendAudit(r.Context(), identity.Email, adminLookupAction, subject, &detail)) {
		return
	}
	if !found {
		WriteJSON(w, http.StatusNotFound, errorBody("user_not_found"))
		return
	}
	WriteJSON(w, http.StatusOK, adminLookupResponse{UserID: user.ID, Email: email})
}

func normalizeLookupEmail(raw string) (string, bool) {
	t := strings.ToLower(strings.TrimSpace(raw))
	at := strings.Index(t, "@")
	if t == "" || strings.ContainsAny(t, " \t\r\n") || at <= 0 || at != strings.LastIndex(t, "@") || at == len(t)-1 {
		return "", false
	}
	return t, true
}

func maskEmail(email string) string {
	at := strings.LastIndex(email, "@")
	if at <= 0 {
		return "***"
	}
	return string([]rune(email[:at])[0]) + "***" + email[at:]
}
