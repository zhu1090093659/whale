package api

import (
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strings"

	"dsh/accountservice/internal/netutil"
	"dsh/accountservice/internal/store"
)

var adminActionPattern = regexp.MustCompile("^/admin/users/([A-Za-z0-9-]+)/(tier|suspend|resume)$")

const adminCookieName = "whale_admin"

type adminIdentity struct{ Email, Via string }

func (s *Server) adminIdentity(r *http.Request) (adminIdentity, bool) {
	if s.cfg.AdminToken == "" {
		return adminIdentity{}, false
	}
	cand := r.URL.Query().Get("token")
	if vals := r.Header[http.CanonicalHeaderKey("x-admin-token")]; len(vals) > 0 {
		cand = vals[0]
	}
	if cand == "" {
		if cookie, err := r.Cookie(adminCookieName); err == nil {
			cand = cookie.Value
		}
	}
	if cand == "" || !netutil.TimingSafeEqualString(cand, s.cfg.AdminToken) {
		return adminIdentity{}, false
	}
	return adminIdentity{Email: "admin-token", Via: "token"}, true
}

func (s *Server) rememberAdminToken(w http.ResponseWriter, r *http.Request) {
	if p := r.URL.Query().Get("token"); p != "" && netutil.TimingSafeEqualString(p, s.cfg.AdminToken) {
		http.SetCookie(w, &http.Cookie{
			Name: adminCookieName, Value: s.cfg.AdminToken, Path: "/admin", HttpOnly: true,
			Secure: r.TLS != nil || strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https"), SameSite: http.SameSiteLaxMode,
		})
	}
}

func (s *Server) handleAdmin(w http.ResponseWriter, r *http.Request, path, method string) {
	identity, ok := s.adminIdentity(r)
	if !ok {
		writeHTML(w, http.StatusForbidden, deniedPage("这个请求没有带合法的 ADMIN_TOKEN。"))
		return
	}
	s.rememberAdminToken(w, r)

	if path == "/admin" && method == http.MethodGet {
		q := r.URL.Query().Get("q")
		total, err := s.store.CountUsersForAdmin(r.Context(), q)
		if s.fail(w, err) {
			return
		}
		page := adminPageNumber(r.URL.Query().Get("page"), total)
		rows, err := s.store.ListUsersForAdmin(r.Context(), q, adminRowsLimit, (page-1)*adminRowsLimit)
		if !s.fail(w, err) {
			writeHTML(w, http.StatusOK, adminPage(identity, adminList{Rows: rows, Query: q, Notice: r.URL.Query().Get("notice"), Page: page, Total: total}))
		}
		return
	}
	if method != http.MethodPost {
		WriteJSON(w, http.StatusMethodNotAllowed, errorBody("method_not_allowed"))
		return
	}
	m := adminActionPattern.FindStringSubmatch(path)
	if m == nil {
		WriteJSON(w, http.StatusNotFound, errorBody("not_found"))
		return
	}
	userID, action := m[1], m[2]
	payload, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if err != nil {
		WriteError(w, s.log, errInvalidJSON)
		return
	}
	form, err := url.ParseQuery(string(payload))
	if err != nil {
		WriteError(w, s.log, errInvalidJSON)
		return
	}
	var notice string
	if action == "tier" {
		tier := form.Get("tier")
		if store.NormalizeTier(tier) != tier {
			WriteError(w, s.log, apiError(http.StatusBadRequest, "invalid_tier"))
			return
		}
		if s.fail(w, s.store.SetAdminTier(r.Context(), userID, tier, identity.Email)) {
			return
		}
		notice = "已把 " + userID + " 的档位改为 " + tier
	} else {
		suspended := action == "suspend"
		if s.fail(w, s.store.SetSuspended(r.Context(), userID, suspended, identity.Email)) {
			return
		}
		notice = "已恢复 " + userID
		if suspended {
			notice = "已停用 " + userID
		}
	}
	w.Header().Set("location", "/admin?notice="+url.QueryEscape(notice))
	w.Header().Set("cache-control", "no-store")
	w.WriteHeader(http.StatusSeeOther)
}
