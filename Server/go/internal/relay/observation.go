package relay

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

const ObservedPath = "/v1/relay/observed"

type ObservationHTTPMode string

const (
	ObservationHTTPOff      ObservationHTTPMode = "off"
	ObservationHTTPDirect   ObservationHTTPMode = "direct"
	ObservationHTTPLoopback ObservationHTTPMode = "loopback"
)

type ObservedAddress struct {
	IP   string `json:"ip"`
	Port int    `json:"port"`
}

type ObservedEndpoint struct {
	Transport string          `json:"transport"`
	Observed  ObservedAddress `json:"observed"`
}

type ObservationConfig struct {
	HTTPMode       ObservationHTTPMode
	PerIPPerMinute int
}

type observationBucket struct {
	start int64
	count int
}

type observationGate struct {
	mu      sync.Mutex
	cfg     ObservationConfig
	now     func() time.Time
	buckets map[string]observationBucket
}

func newObservationGate() *observationGate {
	return &observationGate{cfg: ObservationConfig{HTTPMode: ObservationHTTPDirect, PerIPPerMinute: 120}, now: time.Now, buckets: map[string]observationBucket{}}
}

func normalizeObservationConfig(cfg ObservationConfig) (ObservationConfig, error) {
	if cfg.HTTPMode == "" {
		cfg.HTTPMode = ObservationHTTPDirect
	}
	switch cfg.HTTPMode {
	case ObservationHTTPOff, ObservationHTTPDirect, ObservationHTTPLoopback:
	default:
		return cfg, errors.New("invalid HTTP observation mode")
	}
	if cfg.PerIPPerMinute < 0 {
		return cfg, errors.New("PerIPPerMinute must not be negative")
	}
	if cfg.PerIPPerMinute == 0 {
		cfg.PerIPPerMinute = 120
	}
	return cfg, nil
}

func (s *Server) ConfigureObservation(cfg ObservationConfig) error {
	cfg, err := normalizeObservationConfig(cfg)
	if err != nil {
		return err
	}
	g := s.observation
	if g == nil {
		g = newObservationGate()
		s.observation = g
	}
	g.mu.Lock()
	g.cfg = cfg
	g.buckets = map[string]observationBucket{}
	g.mu.Unlock()
	return nil
}

func (s *Server) SetObservationHTTPMode(mode ObservationHTTPMode) error {
	return s.ConfigureObservation(ObservationConfig{HTTPMode: mode})
}

var proxyOnlyHeaders = []string{
	"X-Forwarded-For", "X-Real-IP", "Forwarded", "CF-Connecting-IP", "CF-Ray",
	"True-Client-IP", "X-Client-IP", "X-Forwarded-Host", "X-Forwarded-Proto",
}

func requestHasProxyHeaders(r *http.Request) bool {
	for _, h := range proxyOnlyHeaders {
		if strings.TrimSpace(r.Header.Get(h)) != "" {
			return true
		}
	}
	return false
}

func splitRemoteAddr(remote string) (string, int, bool) {
	host, portStr, err := net.SplitHostPort(remote)
	if err != nil {
		return "", 0, false
	}
	ip := net.ParseIP(host)
	if ip == nil {
		return "", 0, false
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port < 0 || port > 65535 {
		return "", 0, false
	}
	if v4 := ip.To4(); v4 != nil {
		return v4.String(), port, true
	}
	return ip.String(), port, true
}

func (s *Server) handleObserved(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeErr(w, http.StatusMethodNotAllowed, "method-not-allowed")
		return
	}
	g := s.observation
	if g == nil {
		writeErr(w, http.StatusForbidden, "observation-disabled")
		return
	}
	if requestHasProxyHeaders(r) {
		writeErr(w, http.StatusForbidden, "untrusted-proxy")
		return
	}
	ip, port, ok := splitRemoteAddr(r.RemoteAddr)
	if !ok {
		writeErr(w, http.StatusBadRequest, "invalid-remote-addr")
		return
	}
	parsed := net.ParseIP(ip)
	g.mu.Lock()
	if g.cfg.HTTPMode == ObservationHTTPOff {
		g.mu.Unlock()
		writeErr(w, http.StatusForbidden, "observation-disabled")
		return
	}
	if g.cfg.HTTPMode == ObservationHTTPLoopback && !parsed.IsLoopback() {
		g.mu.Unlock()
		writeErr(w, http.StatusForbidden, "loopback-only")
		return
	}
	nowSec := g.now().Unix()
	start := nowSec / 60 * 60
	bc := g.buckets[ip]
	if bc.start != start {
		bc = observationBucket{start: start}
	}
	if bc.count >= g.cfg.PerIPPerMinute {
		g.mu.Unlock()
		writeErr(w, http.StatusTooManyRequests, "rate-limited")
		return
	}
	bc.count++
	g.buckets[ip] = bc
	if len(g.buckets) > 4096 {
		for k, v := range g.buckets {
			if v.start != start {
				delete(g.buckets, k)
			}
		}
	}
	g.mu.Unlock()
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, ObservedEndpoint{Transport: "tcp", Observed: ObservedAddress{IP: ip, Port: port}})
}

type TCPObserverConfig struct {
	PerIPPerMinute int
}

type TCPObserver struct {
	ln        net.Listener
	perMinute int
	mu        sync.Mutex
	buckets   map[string]observationBucket
	closeOnce sync.Once
	done      chan struct{}
}

func ListenTCPObserver(ctx context.Context, addr string, cfg TCPObserverConfig) (*TCPObserver, error) {
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return nil, err
	}
	return StartTCPObserver(ctx, ln, cfg), nil
}

func StartTCPObserver(ctx context.Context, ln net.Listener, cfg TCPObserverConfig) *TCPObserver {
	if cfg.PerIPPerMinute <= 0 {
		cfg.PerIPPerMinute = 120
	}
	o := &TCPObserver{ln: ln, perMinute: cfg.PerIPPerMinute, buckets: map[string]observationBucket{}, done: make(chan struct{})}
	go o.acceptLoop(ctx)
	return o
}

func (o *TCPObserver) Addr() net.Addr { return o.ln.Addr() }

func (o *TCPObserver) Close() error {
	var err error
	o.closeOnce.Do(func() { err = o.ln.Close() })
	<-o.done
	return err
}

func (o *TCPObserver) acceptLoop(ctx context.Context) {
	defer close(o.done)
	for {
		if tl, ok := o.ln.(*net.TCPListener); ok {
			_ = tl.SetDeadline(time.Now().Add(250 * time.Millisecond))
		}
		conn, err := o.ln.Accept()
		if ctx.Err() != nil {
			return
		}
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return
			}
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				continue
			}
			return
		}
		o.serveOne(conn)
	}
}

func (o *TCPObserver) serveOne(conn net.Conn) {
	defer conn.Close()
	_ = conn.SetWriteDeadline(time.Now().Add(2 * time.Second))
	ip, port, ok := splitRemoteAddr(conn.RemoteAddr().String())
	if !ok || !o.allow(ip) {
		return
	}
	payload, err := json.Marshal(ObservedEndpoint{Transport: "tcp", Observed: ObservedAddress{IP: ip, Port: port}})
	if err != nil {
		return
	}
	_, _ = conn.Write(append(payload, '\n'))
}

func (o *TCPObserver) allow(ip string) bool {
	start := time.Now().Unix() / 60 * 60
	o.mu.Lock()
	defer o.mu.Unlock()
	bc := o.buckets[ip]
	if bc.start != start {
		bc = observationBucket{start: start}
	}
	if bc.count >= o.perMinute {
		return false
	}
	bc.count++
	o.buckets[ip] = bc
	if len(o.buckets) > 4096 {
		for k, v := range o.buckets {
			if v.start != start {
				delete(o.buckets, k)
			}
		}
	}
	return true
}

var _ = bufio.NewReader
