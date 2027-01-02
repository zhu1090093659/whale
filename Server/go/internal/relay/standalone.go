package relay

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/netip"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"

	"dsh/accountservice/internal/netutil"
	"dsh/accountservice/internal/obs"
)

var (
	labelRE    = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$`)
	routeRE    = regexp.MustCompile(`^[A-Za-z0-9_-]{22}$`)
	instanceRE = regexp.MustCompile(`^[0-9a-f]{32}$`)
	errOrigin  = errors.New("公开入口必须为非回环、非官方的 wss://域名或IP[:端口]，不能带路径、参数或片段")
)

// Normalize once for display, storage, TLS identity and HTTP authority comparisons.
func PublicOrigin(raw string) (string, error) {
	if len(raw) > 300 || strings.ContainsAny(raw, "%?#\\") {
		return "", errOrigin
	}
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "wss" || u.Opaque != "" || u.User != nil || u.Host == "" || u.Path != "" || strings.HasSuffix(u.Host, ":") {
		return "", errOrigin
	}
	host := strings.ToLower(u.Hostname())
	if ip, err := netip.ParseAddr(host); err == nil {
		if !ip.IsGlobalUnicast() || ip.IsLoopback() || ip.Is4In6() || ip.Zone() != "" || ip.Is6() != strings.HasPrefix(u.Host, "[") {
			return "", errOrigin
		}
		if ip.Is4() && (ip.As4()[0] == 0 || ip.As4()[0] >= 224) || ip.Is6() && strings.HasPrefix(ip.String(), "::") {
			return "", errOrigin
		}
		host = ip.String()
		if ip.Is6() {
			host = "[" + host + "]"
		}
	} else {
		if strings.ContainsAny(u.Host, "[]") || !strings.Contains(host, ".") || len(host) > 253 {
			return "", errOrigin
		}
		for _, suffix := range []string{"dsh-market.com", "relay.chatwithai.icu", "localhost"} {
			if host == suffix || strings.HasSuffix(host, "."+suffix) {
				return "", errOrigin
			}
		}
		labels := strings.Split(host, ".")
		for _, part := range labels {
			if !labelRE.MatchString(part) {
				return "", errOrigin
			}
		}
		last := labels[len(labels)-1]
		if last[0] < 'a' || last[0] > 'z' {
			return "", errOrigin
		}
	}
	if u.Port() != "" {
		port, err := strconv.Atoi(u.Port())
		if err != nil || port < 1 || port > 65535 {
			return "", errOrigin
		}
		if port != 443 {
			host += ":" + strconv.Itoa(port)
		}
	}
	return "wss://" + host, nil
}

// Standalone deliberately does not expose Server.ServeHTTP or the managed grant gate.
type Standalone struct {
	identity PrivateIdentity
	capacity int
	db       *sql.DB
	core     *Server
	opens    *rateGuards
	policy   sync.Mutex
	closed   bool
	budget   byteBudget
}

func OpenStandalone(path string, identity PrivateIdentity, capacity int, fresh bool, log *obs.Logger) (*Standalone, error) {
	origin, err := PublicOrigin(identity.PublicOrigin)
	if err != nil || origin != identity.PublicOrigin || !instanceRE.MatchString(identity.InstanceID) || capacity < 1 || capacity > 64 || (identity.Pin != "" && !secretPattern.MatchString(identity.Pin)) {
		return nil, errors.New("实例身份、入口或宿主容量无效（1–64）")
	}
	db, err := openPrivateDB(path, identity, fresh)
	if err != nil {
		return nil, err
	}
	core := New(&Config{}, nil, log)
	core.upgrader.HandshakeTimeout = 10 * time.Second
	s := &Standalone{identity: identity, capacity: capacity, db: db, core: core, opens: newRateGuards(time.Now)}
	list, err := s.Bindings()
	if err != nil || len(list) > capacity {
		_ = db.Close()
		return nil, errors.New("绑定表损坏或容量低于已有宿主数量")
	}
	return s, nil
}

func (s *Standalone) Close() error {
	s.policy.Lock()
	defer s.policy.Unlock()
	s.closed = true
	s.core.bridge.mu.Lock()
	ids := make([]string, 0, len(s.core.bridge.instances))
	for id := range s.core.bridge.instances {
		ids = append(ids, id)
	}
	s.core.bridge.mu.Unlock()
	for _, id := range ids {
		s.core.bridge.evict(id, "shutdown")
	}
	return s.db.Close()
}

// Expiry disconnects active streams, not ownership. A renewed binding keeps its route.
func (s *Standalone) Expire() error {
	s.policy.Lock()
	defer s.policy.Unlock()
	entries, err := s.Bindings()
	if err != nil {
		return err
	}
	now := s.core.now().Unix()
	for _, b := range entries {
		if b.Attached && b.Expires <= now {
			s.core.bridge.evict(b.ID, "lease-stale")
		}
	}
	return nil
}

func (s *Standalone) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	origin, err := PublicOrigin("wss://" + r.Host)
	if r.TLS == nil || err != nil || origin != s.identity.PublicOrigin || r.URL.IsAbs() {
		writeErr(w, 421, "origin-mismatch")
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	if r.URL.RawPath != "" || r.URL.ForceQuery || (r.URL.Path != connectorPath && r.URL.RawQuery != "") {
		writeErr(w, 400, errorCodeInvalidParams)
		return
	}
	switch {
	case r.Method == "GET" && r.URL.Path == healthPath:
		writeJSON(w, 200, map[string]any{"ok": true, "relay": StandaloneVersion, "instanceId": s.identity.InstanceID, "publicOrigin": s.identity.PublicOrigin})
	case r.Method == "PUT" && r.URL.Path == claimPath, r.Method == "POST" && r.URL.Path == releasePath:
		s.control(w, r)
	case r.Method == "GET" && r.URL.Path == connectorPath && websocket.IsWebSocketUpgrade(r):
		s.connector(w, r)
	case r.Method == "GET" && r.URL.Path == downstreamPath && websocket.IsWebSocketUpgrade(r):
		s.downstream(w, r)
	default:
		writeErr(w, 404, "not-found")
	}
}

// Only exact, unique string fields. In particular, reject even an empty or null grant.
func privateRequest(r *http.Request) (map[string]string, error) {
	buf, err := io.ReadAll(io.LimitReader(r.Body, 2049))
	bad := errors.New(errorCodeInvalidParams)
	if err != nil || len(buf) > 2048 {
		return nil, bad
	}
	d := json.NewDecoder(bytes.NewReader(buf))
	if t, err := d.Token(); err != nil || t != json.Delim('{') {
		return nil, bad
	}
	body := map[string]string{}
	for d.More() {
		key, err := d.Token()
		k, ok := key.(string)
		if err != nil || !ok || body[k] != "" {
			return nil, bad
		}
		value, err := d.Token()
		v, ok := value.(string)
		if err != nil || !ok || v == "" {
			return nil, bad
		}
		switch k {
		case "instanceId", "id", "secret":
		case "invite":
			if r.URL.Path != claimPath || !secretPattern.MatchString(v) {
				return nil, bad
			}
		default:
			return nil, bad
		}
		body[k] = v
	}
	if t, err := d.Token(); err != nil || t != json.Delim('}') {
		return nil, bad
	}
	if _, err := d.Token(); err != io.EOF || !instanceRE.MatchString(body["instanceId"]) || !idPattern.MatchString(body["id"]) || !secretPattern.MatchString(body["secret"]) {
		return nil, bad
	}
	return body, nil
}

func (s *Standalone) allow(w http.ResponseWriter, r *http.Request, limits *rateGuards, id string) bool {
	ip := netutil.PeerHost(r.RemoteAddr)
	s.policy.Lock()
	closed := s.closed
	full, delay := limits.exhausted(ip, id)
	if !closed && !full {
		limits.spend(ip, id)
	}
	s.policy.Unlock()
	if closed {
		writeErr(w, 503, "shutdown")
		return false
	}
	if full {
		writeJSON(w, 429, controlError(errorCodeRateLimited, delay.Milliseconds()))
		return false
	}
	return true
}

func (s *Standalone) control(w http.ResponseWriter, r *http.Request) {
	body, err := privateRequest(r)
	if err != nil {
		writeErr(w, 400, errorCodeInvalidParams)
		return
	}
	if body["instanceId"] != s.identity.InstanceID {
		writeErr(w, 409, "instance-mismatch")
		return
	}
	id, secret := body["id"], body["secret"]
	if !s.allow(w, r, s.core.claimLimits, id) {
		return
	}
	if r.URL.Path == releasePath {
		err = s.release(id, secret)
		if err == nil {
			writeJSON(w, 200, map[string]bool{"ok": true})
			return
		}
	} else {
		var b Binding
		b, err = s.claim(r.Context(), id, secret, body["invite"])
		if err == nil {
			writeJSON(w, 200, map[string]any{"mode": "bridge", "publicOrigin": s.identity.PublicOrigin, "routeId": b.Route, "expiresAt": b.Expires, "instanceId": s.identity.InstanceID,
				"bridge": bridgeGrant{Endpoint: s.identity.PublicOrigin + connectorPath, Instance: id, Credential: bridgeCredential}})
			return
		}
	}
	switch err {
	case errUnknown:
		writeErr(w, 404, err.Error())
	case errCapacity:
		writeErr(w, 409, err.Error())
	case errAuth, errInvitation:
		writeErr(w, 403, err.Error())
	default:
		writeErr(w, 500, "internal")
	}
}

func (s *Standalone) authorized(ctx context.Context, id, secret string) string {
	var expires int64
	var hash string
	err := s.db.QueryRowContext(ctx, "SELECT digest,expires FROM bindings WHERE id=? AND revoked=0", id).Scan(&hash, &expires)
	if err != nil || !secretMatches(hash, secret) {
		return errorCodeAuthFailed
	}
	if expires <= s.core.now().Unix() {
		return errorCodeLeaseStale
	}
	return ""
}

func (s *Standalone) connector(w http.ResponseWriter, r *http.Request) {
	id := r.URL.Query().Get("id")
	secret := netutil.BearerToken(r.Header.Get("Authorization"))
	if !idPattern.MatchString(id) || r.URL.RawQuery != "id="+id || len(r.Header.Values("Authorization")) != 1 || !secretPattern.MatchString(secret) {
		writeErr(w, 403, errorCodeAuthFailed)
		return
	}
	if !s.allow(w, r, s.core.attachLimits, id) {
		return
	}
	if code := s.authorized(r.Context(), id, secret); code != "" {
		writeErr(w, 403, code)
		return
	}
	conn, err := s.core.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer conn.Close()
	// Close the HTTP upgrade vs. release race without holding the policy lock across I/O.
	s.policy.Lock()
	if s.closed || s.authorized(r.Context(), id, secret) != "" {
		s.policy.Unlock()
		return
	}
	socket := newConnectorSocket(id, conn)
	socket.private = &privateWrites{budget: &s.budget}
	inst, prev := s.core.bridge.install(socket)
	s.policy.Unlock()
	s.core.bridge.runConnector(inst, socket, prev)
}

func (s *Standalone) downstream(w http.ResponseWriter, r *http.Request) {
	routes := r.Header.Values("X-Whale-Route")
	if len(routes) != 1 || !routeRE.MatchString(routes[0]) {
		writeErr(w, 400, "route-required")
		return
	}
	if !s.allow(w, r, s.opens, routes[0]) {
		return
	}
	var id string
	var expires int64
	if err := s.db.QueryRowContext(r.Context(), "SELECT id,expires FROM bindings WHERE route=? AND revoked=0", routes[0]).Scan(&id, &expires); err != nil {
		writeErr(w, 404, "unknown-route")
		return
	}
	if expires <= s.core.now().Unix() {
		writeErr(w, 403, errorCodeLeaseStale)
		return
	}
	inst := s.core.bridge.lookup(id)
	if inst == nil {
		writeErr(w, 502, errorCodeConnectorOffline)
		return
	}
	// The connector generates its own trusted ingress headers. Never forward cookies,
	// credentials, routing fields or proxy hints from the public client.
	dial := r.Clone(r.Context())
	dial.Host = strings.TrimPrefix(s.identity.PublicOrigin, "wss://")
	dial.Header = make(http.Header)
	for _, k := range []string{"Upgrade", "Connection", "Sec-WebSocket-Key", "Sec-WebSocket-Version"} {
		dial.Header.Set(k, r.Header.Get(k))
	}
	s.core.serveDownstreamSocket(w, dial, inst)
}
