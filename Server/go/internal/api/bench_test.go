package api

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/obs"
	"dsh/accountservice/internal/store"
)

func BenchmarkTakeRateLimit(b *testing.B) {
	b.Run("sqlite", func(b *testing.B) {
		st, err := store.Open(":memory:")
		if err != nil {
			b.Fatalf("open sqlite: %v", err)
		}
		defer func() { _ = st.Close() }()
		if _, err := store.Migrate(context.Background(), st.DB(), testMigrationsDir); err != nil {
			b.Fatalf("migrate: %v", err)
		}
		ctx := context.Background()
		b.ReportAllocs()
		b.ResetTimer()
		for i := 0; i < b.N; i++ {
			if _, err := st.TakeRateLimit(ctx, "bench-bucket", 1_000_000_000, 60); err != nil {
				b.Fatalf("TakeRateLimit: %v", err)
			}
		}
	})

	b.Run("memory", func(b *testing.B) {
		limiter := newMemoryRateLimiter(time.Now)
		b.ReportAllocs()
		b.ResetTimer()
		for i := 0; i < b.N; i++ {
			if _, err := limiter.take("bench-bucket", 1_000_000_000, 60); err != nil {
				b.Fatalf("memory take: %v", err)
			}
		}
	})
}

func BenchmarkAuthedMeRequest(b *testing.B) {
	st, err := store.Open(":memory:")
	if err != nil {
		b.Fatalf("open sqlite: %v", err)
	}
	defer func() { _ = st.Close() }()
	if _, err := store.Migrate(context.Background(), st.DB(), testMigrationsDir); err != nil {
		b.Fatalf("migrate: %v", err)
	}
	ctx := context.Background()
	email := "bench@example.test"
	user, err := st.InsertUser(ctx, store.NewUser{Email: &email})
	if err != nil {
		b.Fatalf("InsertUser: %v", err)
	}
	if err := st.SaveIdentity(ctx, "apple", "bench-sub", user.ID); err != nil {
		b.Fatalf("SaveIdentity: %v", err)
	}
	token, _, err := st.CreateSession(ctx, user.ID)
	if err != nil {
		b.Fatalf("CreateSession: %v", err)
	}

	cfg := &config.Config{
		DatabasePath:  ":memory:",
		AppleBundleID: testBundleID,
		Host:          "127.0.0.1",
	}
	srv := New(cfg, st, obs.New(io.Discard, io.Discard))

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if i%100 == 0 {
			srv.limiter = newMemoryRateLimiter(time.Now)
		}
		req := httptest.NewRequest(http.MethodGet, "/v1/me", nil)
		req.Header.Set("Authorization", "Bearer "+token)
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			b.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
		}
	}
}
