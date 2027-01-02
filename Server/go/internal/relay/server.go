package relay

import (
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"

	"dsh/accountservice/internal/netutil"
	"dsh/accountservice/internal/obs"
)

const (
	healthPath      = "/healthz"
	claimPath       = "/v1/relay/claim"
	releasePath     = "/v1/relay/release"
	connectorPath   = "/__relay/connector"
	downstreamPath  = "/ios/v1"
	maxBodyBytes    = 256 * 1024
	transportHeader = "x-relay-transport"

	rateWindowSeconds  = 60
	rateIPLimit        = 30
	rateIDLimit        = 6
	rateSweepThreshold = 1024
)

var (
	idPattern       = regexp.MustCompile("^[a-z0-9]{16}$")
	secretPattern   = regexp.MustCompile("^[a-zA-Z0-9_-]{43}$")
	errBodyTooLarge = errors.New("request body too large")
)

type Server struct {
	cfg          *Config
	leases       *LeaseStore
	log          *obs.Logger
	bridge       *bridge
	claimLimits  *rateGuards
	attachLimits *rateGuards
	upgrader     websocket.Upgrader
	now          func() time.Time
	grants       *grantGate
	rendezvous   *rendezvousStore
	observation  *observationGate
}

func New(cfg *Config, leases *LeaseStore, log *obs.Logger) *Server {
	now := time.Now
	s := &Server{
		cfg:          cfg,
		leases:       leases,
		log:          log,
		bridge:       newBridge(log, now),
		claimLimits:  newRateGuards(now),
		attachLimits: newRateGuards(now),
		now:          now,
		grants:       newGrantGate(cfg),
		upgrader: websocket.Upgrader{
			ReadBufferSize:  64 << 10,
			WriteBufferSize: 64 << 10,
			CheckOrigin:     func(*http.Request) bool { return true },
		},
	}
	s.rendezvous = newRendezvousStore(func() time.Time { return s.now() })
	if leases != nil {
		s.rendezvous.shared = leases.shared
	}
	s.observation = newObservationGate()
	return s
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	defer func() {
		if rec := recover(); rec != nil {
			if rec == http.ErrAbortHandler {
				panic(rec)
			}
			s.log.Error("panic while serving request", "detail", fmt.Sprint(rec))
			writeErr(w, http.StatusInternalServerError, "internal")
		}
	}()

	switch r.URL.Path {
	case healthPath:
		if r.Method != http.MethodGet {
			writeErr(w, http.StatusMethodNotAllowed, "method-not-allowed")
			return
		}
		writeJSON(w, http.StatusOK, netutil.HealthResponse{OK: true, Rev: s.cfg.BuildRev})
	case claimPath:
		if r.Method != http.MethodPut {
			writeErr(w, http.StatusMethodNotAllowed, "method-not-allowed")
			return
		}
		s.handleClaim(w, r)
	case releasePath:
		if r.Method != http.MethodPost {
			writeErr(w, http.StatusMethodNotAllowed, "method-not-allowed")
			return
		}
		s.handleRelease(w, r)
	case connectorPath:
		s.handleConnector(w, r)
	case downstreamPath:
		s.handleDownstream(w, r)
	case ObservedPath:
		s.handleObserved(w, r)
	default:
		if strings.HasPrefix(r.URL.Path, rendezvousBundlePrefix) {
			s.handleRendezvousBundle(w, r)
			return
		}
		writeErr(w, http.StatusNotFound, "not-found")
	}
}

func (s *Server) handleConnector(w http.ResponseWriter, r *http.Request) {
	id := r.URL.Query().Get("id")
	secret := netutil.BearerToken(r.Header.Get("authorization"))
	if !idPattern.MatchString(id) || !secretPattern.MatchString(secret) {
		writeErr(w, http.StatusForbidden, errorCodeAuthFailed)
		return
	}
	if !websocket.IsWebSocketUpgrade(r) {
		writeErr(w, http.StatusNotFound, "not-found")
		return
	}
	lease, found, err := s.leases.Lookup(r.Context(), id)
	if err != nil {
		s.log.Error("read lease failed", "instance", id, "detail", err.Error())
		writeErr(w, http.StatusInternalServerError, "internal")
		return
	}
	if !found || !secretMatches(lease.SecretSHA256, secret) {
		writeErr(w, http.StatusForbidden, errorCodeAuthFailed)
		return
	}
	// Reject released or stale (>24h un-claimed) leases (GO-03).
	if lease.ReleasedAt != nil || s.now().Unix()-lease.ClaimedAt > int64(ClaimTTL/time.Second) {
		writeErr(w, http.StatusForbidden, errorCodeLeaseStale)
		return
	}
	s.bridge.setQuota(id, lease.Quota())
	ip := clientIP(r)
	if exhausted, retry := s.attachLimits.exhausted(ip, id); exhausted {
		writeJSON(w, http.StatusTooManyRequests, controlError(errorCodeRateLimited, retry.Milliseconds()))
		return
	}
	s.attachLimits.spend(ip, id)
	conn, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		s.log.Warn("connector upgrade failed", "instance", id, "detail", err.Error())
		return
	}
	s.bridge.serveConnector(newConnectorSocket(id, conn))
}

func (s *Server) handleDownstream(w http.ResponseWriter, r *http.Request) {
	id, ok := s.cfg.instanceOfHost(r.Host)
	if !ok || !websocket.IsWebSocketUpgrade(r) {
		writeErr(w, http.StatusNotFound, "not-found")
		return
	}
	inst := s.bridge.lookup(id)
	if inst == nil {
		writeErr(w, http.StatusBadGateway, errorCodeConnectorOffline)
		return
	}
	// This extension is scoped to standalone; managed routing remains Host-only.
	r.Header.Del("X-Whale-Route")
	s.serveDownstreamSocket(w, r, inst)
}

func errorBody(code string) netutil.ErrorResponse             { return netutil.ErrorResponse{Error: code} }
func writeJSON(w http.ResponseWriter, status int, body any)   { netutil.WriteJSON(w, status, body) }
func writeErr(w http.ResponseWriter, status int, code string) { writeJSON(w, status, errorBody(code)) }
func sha256Hex(text string) string                            { return netutil.SHA256Hex(text) }
func clientIP(r *http.Request) string                         { return netutil.ClientIP(r) }
func secretMatches(storedHash, presented string) bool {
	return subtle.ConstantTimeCompare([]byte(storedHash), []byte(netutil.SHA256Hex(presented))) == 1
}

func decodeJSONObject(r *http.Request, target any) error {
	payload, err := io.ReadAll(io.LimitReader(r.Body, maxBodyBytes+1))
	if err != nil {
		return err
	}
	if len(payload) > maxBodyBytes {
		return errBodyTooLarge
	}
	return json.Unmarshal(payload, target)
}

type windowCounter struct {
	start int64
	count int
}

type windowLimiter struct {
	mu      sync.Mutex
	window  int64
	limit   int
	now     func() time.Time
	buckets map[string]windowCounter
}

func newWindowLimiter(limit int, now func() time.Time) *windowLimiter {
	return &windowLimiter{window: rateWindowSeconds, limit: limit, now: now, buckets: map[string]windowCounter{}}
}

func (l *windowLimiter) peek(bucket string) (int, time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	cur := l.now().Unix()
	start := cur / l.window * l.window
	c, ok := l.buckets[bucket]
	if !ok || c.start != start {
		return 0, 0
	}
	return c.count, time.Duration(start+l.window-cur) * time.Second
}

func (l *windowLimiter) spend(bucket string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	start := l.now().Unix() / l.window * l.window
	c := l.buckets[bucket]
	if c.start != start {
		c = windowCounter{start: start}
	}
	c.count++
	l.buckets[bucket] = c
	if len(l.buckets) > rateSweepThreshold {
		for k, v := range l.buckets {
			if v.start != start {
				delete(l.buckets, k)
			}
		}
	}
}

type rateGuards struct{ ip, id *windowLimiter }

func newRateGuards(now func() time.Time) *rateGuards {
	return &rateGuards{ip: newWindowLimiter(rateIPLimit, now), id: newWindowLimiter(rateIDLimit, now)}
}

func (g *rateGuards) exhausted(ip, id string) (bool, time.Duration) {
	ipC, ipR := g.ip.peek("ip:" + ip)
	idC, idR := g.id.peek("id:" + id)
	return ipC >= rateIPLimit || idC >= rateIDLimit, max(ipR, idR)
}

func (g *rateGuards) spend(ip, id string) {
	g.ip.spend("ip:" + ip)
	g.id.spend("id:" + id)
}
