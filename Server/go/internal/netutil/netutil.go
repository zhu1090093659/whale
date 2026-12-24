// Package netutil holds shared HTTP, crypto, env, SQLite, and server lifecycle helpers.
package netutil

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	_ "modernc.org/sqlite"

	"dsh/accountservice/internal/obs"
)

func PeerHost(remoteAddr string) string {
	if host, _, err := net.SplitHostPort(remoteAddr); err == nil && host != "" {
		return host
	}
	return remoteAddr
}

func IsLoopbackHost(host string) bool {
	ip := net.ParseIP(strings.Trim(host, "[]"))
	return ip != nil && ip.IsLoopback()
}

func IsLoopbackRemote(remoteAddr string) bool { return IsLoopbackHost(PeerHost(remoteAddr)) }

// ClientIP trusts X-Real-IP / last X-Forwarded-For only when TCP peer is loopback.
func ClientIP(r *http.Request) string {
	peer := PeerHost(r.RemoteAddr)
	if !IsLoopbackHost(peer) {
		if peer != "" {
			return peer
		}
		return "local"
	}
	if realIP := strings.TrimSpace(r.Header.Get("x-real-ip")); realIP != "" {
		return realIP
	}
	if fwd := strings.TrimSpace(r.Header.Get("x-forwarded-for")); fwd != "" {
		parts := strings.Split(fwd, ",")
		if last := strings.TrimSpace(parts[len(parts)-1]); last != "" {
			return last
		}
	}
	return peer
}

func SHA256Hex(text string) string {
	sum := sha256.Sum256([]byte(text))
	return hex.EncodeToString(sum[:])
}

func TimingSafeEqualString(left, right string) bool {
	l, r := sha256.Sum256([]byte(left)), sha256.Sum256([]byte(right))
	return subtle.ConstantTimeCompare(l[:], r[:]) == 1
}

func BearerToken(header string) string {
	fields := strings.Fields(header)
	if len(fields) != 2 || !strings.EqualFold(fields[0], "bearer") {
		return ""
	}
	return fields[1]
}

type ConfigError struct{ Problems []string }

func (e *ConfigError) Error() string { return strings.Join(e.Problems, "; ") }

type Env struct{ Lookup func(string) (string, bool) }

func (e Env) Raw(key string) string  { v, _ := e.Lookup(key); return v }
func (e Env) Trim(key string) string { return strings.TrimSpace(e.Raw(key)) }

func (e Env) Port(defaultPort int, problems *[]string) int {
	raw := e.Trim("PORT")
	if raw == "" {
		return defaultPort
	}
	parsed, err := strconv.Atoi(raw)
	if err != nil || parsed < 0 || parsed > 65535 {
		*problems = append(*problems, "PORT must be an integer between 0 and 65535 (0 = ephemeral port), got "+strconv.Quote(raw))
		return defaultPort
	}
	return parsed
}

type ErrorResponse struct {
	Error string `json:"error"`
}

type HealthResponse struct {
	OK  bool    `json:"ok"`
	Rev *string `json:"rev"`
}

func WriteJSON(w http.ResponseWriter, status int, body any) {
	WriteJSONHeaders(w, status, body, nil)
}

func WriteJSONHeaders(w http.ResponseWriter, status int, body any, headers map[string]string) {
	payload, err := json.Marshal(body)
	h := w.Header()
	h.Set("content-type", "application/json; charset=utf-8")
	h.Set("cache-control", "no-store")
	if err != nil {
		w.WriteHeader(http.StatusInternalServerError)
		_, _ = w.Write([]byte(`{"error":"internal"}`))
		return
	}
	for k, v := range headers {
		h.Set(k, v)
	}
	w.WriteHeader(status)
	_, _ = w.Write(payload)
}

// OpenSQLite opens a single-writer SQLite DB (WAL+NORMAL for files, in-memory for ":memory:").
func OpenSQLite(path string) (*sql.DB, error) {
	dsn := ":memory:?_pragma=busy_timeout(5000)"
	if path != ":memory:" && !strings.HasPrefix(path, "file::memory:") {
		if dir := filepath.Dir(path); dir != "" && dir != "." {
			if err := os.MkdirAll(dir, 0o755); err != nil {
				return nil, fmt.Errorf("prepare database directory: %w", err)
			}
		}
		dsn = "file:" + path + "?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)"
	}
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("open sqlite: %w", err)
	}
	db.SetMaxOpenConns(1)
	if err := db.Ping(); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("ping sqlite: %w", err)
	}
	return db, nil
}

// ServeHTTP binds host:port, logs listening URL, and serves until SIGINT/SIGTERM or fatal error.
func ServeHTTP(host string, port int, handler http.Handler, log *obs.Logger) int {
	ln, err := net.Listen("tcp", net.JoinHostPort(host, strconv.Itoa(port)))
	if err != nil {
		log.Error("startup failed", "detail", err.Error())
		return 1
	}
	boundPort := strconv.Itoa(ln.Addr().(*net.TCPAddr).Port)
	urlHost := host
	if urlHost == "0.0.0.0" || urlHost == "::" {
		urlHost = "127.0.0.1"
	}
	log.Info("listening", "url", "http://"+net.JoinHostPort(urlHost, boundPort), "host", host, "port", boundPort)
	srv := &http.Server{Handler: handler, ReadHeaderTimeout: 10 * time.Second}
	finished := make(chan error, 1)
	go func() { finished <- srv.Serve(ln) }()
	signals := make(chan os.Signal, 1)
	signal.Notify(signals, syscall.SIGINT, syscall.SIGTERM)
	defer signal.Stop(signals)
	select {
	case sig := <-signals:
		log.Info("shutting down", "signal", sig.String())
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_ = srv.Shutdown(ctx)
		return 0
	case err := <-finished:
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Error("server stopped", "detail", err.Error())
			return 1
		}
		return 0
	}
}
