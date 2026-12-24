package api

import (
	"context"
	"fmt"
	"net/http"
	"sync"
	"time"

	"dsh/accountservice/internal/netutil"
)

const (
	authWindowSeconds  = 60
	authPerIP          = 20
	tokenWindowSeconds = 60
	tokenPerToken      = 120
	rateSweepThreshold = 1024
)

type rateCounter struct {
	start, window int64
	count         int
}

// memoryRateLimiter is an in-memory fixed-window limiter with monotonic window advancement.
type memoryRateLimiter struct {
	mu      sync.Mutex
	now     func() time.Time
	buckets map[string]rateCounter
}

func newMemoryRateLimiter(now func() time.Time) *memoryRateLimiter {
	if now == nil {
		now = time.Now
	}
	return &memoryRateLimiter{now: now, buckets: make(map[string]rateCounter)}
}

func (l *memoryRateLimiter) take(bucket string, limit int, windowSeconds int64) (bool, error) {
	if windowSeconds <= 0 {
		return false, fmt.Errorf("rate limit window must be positive, got %d", windowSeconds)
	}
	nowSec := l.now().Unix()
	start := nowSec / windowSeconds * windowSeconds
	l.mu.Lock()
	defer l.mu.Unlock()
	e, ok := l.buckets[bucket]
	if !ok || start > e.start || e.window != windowSeconds {
		e = rateCounter{start: start, window: windowSeconds, count: 1}
	} else {
		e.count++
	}
	l.buckets[bucket] = e
	if len(l.buckets) > rateSweepThreshold {
		for k, v := range l.buckets {
			if nowSec >= v.start+v.window {
				delete(l.buckets, k)
			}
		}
	}
	return e.count <= limit, nil
}

func (s *Server) enforceRateLimit(_ context.Context, bucket string, limit int, windowSeconds int64) error {
	allowed, err := s.limiter.take(bucket, limit, windowSeconds)
	if err != nil {
		return err
	}
	if !allowed {
		return apiError(http.StatusTooManyRequests, "rate_limited")
	}
	return nil
}

func appleIPBucket(r *http.Request) string  { return "ip:" + sha256Hex(clientIP(r)) }
func githubIPBucket(r *http.Request) string { return "ip:github:" + sha256Hex(clientIP(r)) }
func tokenBucket(tokenHash string) string   { return "token:" + tokenHash }
func clientIP(r *http.Request) string       { return netutil.ClientIP(r) }
