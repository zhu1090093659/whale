// Command accountservice runs the Whale account HTTP service.
package main

import (
	"context"
	"errors"
	"io"
	"os"
	"strings"
	"time"

	"dsh/accountservice/internal/api"
	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/netutil"
	"dsh/accountservice/internal/obs"
	"dsh/accountservice/internal/store"
)

func main() { os.Exit(run(os.LookupEnv, os.Stdout, os.Stderr)) }

func run(lookup func(string) (string, bool), stdout, stderr io.Writer) int {
	log := obs.New(stdout, stderr)
	cfg, err := config.Load(lookup)
	if err != nil {
		var configErr *config.ConfigError
		if errors.As(err, &configErr) {
			log.Error("configuration invalid", "problems", configErr.Problems)
		} else {
			log.Error("startup failed", "detail", err.Error())
		}
		return 1
	}
	return serve(cfg, log)
}

func serve(cfg *config.Config, log *obs.Logger) int {
	migrationsDir, err := store.ResolveMigrationsDir(cfg.MigrationsDir)
	if err != nil {
		log.Error("startup failed", "detail", err.Error())
		return 1
	}
	st, err := store.Open(cfg.DatabasePath)
	if err != nil {
		log.Error("startup failed", "detail", err.Error())
		return 1
	}
	defer func() { _ = st.Close() }()
	applied, err := store.Migrate(context.Background(), st.DB(), migrationsDir)
	if err != nil {
		log.Error("migration failed", "detail", err.Error())
		return 1
	}
	log.Info("migrations", "databasePath", cfg.DatabasePath, "directory", migrationsDir, "applied", applied)

	status, kid, reason := api.InspectAssertionKey(cfg.AssertionKeyJWK)
	assertionKey := map[string]any{"status": status}
	if kid != "" {
		assertionKey["kid"] = kid
	}
	origin := "unset (iss follows the request origin)"
	if cfg.AccountServiceOrigin != nil {
		origin = *cfg.AccountServiceOrigin
	}
	log.Info("capabilities", "detail", map[string]any{
		"githubOAuth":          configured(cfg.Github != nil),
		"assertionKey":         assertionKey,
		"accountServiceOrigin": origin,
		"adminToken":           configured(cfg.AdminToken != ""),
		"relayTokenSecret":     configured(cfg.RelayTokenSecret != ""),
		"relayGrantSecret":     configured(cfg.RelayGrantSecret != ""),
		"relayInternalSecret":  configured(cfg.RelayInternalSecret != ""),
		"appStoreServerAPI":    configured(cfg.AppStore != nil),
		"apns":                 configured(cfg.APNs != nil),
	})
	for _, w := range warnings(cfg, status, reason) {
		log.Warn(w)
	}

	pruneDone := make(chan struct{})
	defer close(pruneDone)
	go func() {
		t := time.NewTicker(10 * time.Minute)
		defer t.Stop()
		for {
			select {
			case <-pruneDone:
				return
			case <-t.C:
				if err := st.PruneRateLimits(context.Background()); err != nil {
					log.Warn("rate limit prune failed", "detail", err.Error())
				}
			}
		}
	}()
	return netutil.ServeHTTP(cfg.Host, cfg.Port, api.New(cfg, st, log), log)
}

func configured(enabled bool) string {
	if enabled {
		return "configured"
	}
	return "absent"
}

func warnings(cfg *config.Config, assertionStatus, assertionReason string) []string {
	var out []string
	if cfg.Github == nil {
		out = append(out, "GITHUB_CLIENT_ID/GITHUB_CLIENT_SECRET are not set: /v1/auth/github and link(provider=github) answer 503 not_configured")
	}
	if assertionStatus != "configured" {
		out = append(out, assertionReason)
	}
	if cfg.RelayGrantSecret == "" {
		out = append(out, "RELAY_GRANT_SECRET is not set: POST /v1/relay/grant answers 503 not_configured and POST /internal/relay/grant always answers 403 grant-invalid")
	}
	if cfg.RelayInternalSecret == "" {
		out = append(out, "RELAY_INTERNAL_SECRET is not set: POST /internal/relay/grant always answers 403 grant-invalid; set the same variable name on the self-hosted relay")
	}
	if cfg.APNs != nil {
		if err := api.CheckPrivateKeyP8(cfg.APNs.PrivateKeyP8); err != nil {
			out = append(out, "APNS_PRIVATE_KEY_P8 cannot be parsed ("+err.Error()+"): /v1/push/relay answers ok and delivers nothing until it is fixed")
		}
	}
	if cfg.AccountServiceOrigin == nil {
		out = append(out, "ACCOUNT_SERVICE_ORIGIN is not set: assertion iss follows the request origin; set it when team-hub compares iss verbatim")
	} else if p := strings.TrimSpace(*cfg.AccountServiceOrigin); !strings.HasPrefix(p, "http://") && !strings.HasPrefix(p, "https://") {
		out = append(out, "ACCOUNT_SERVICE_ORIGIN is not a plain http(s) origin: POST /v1/auth/assertion answers 503 not_configured")
	}
	return out
}
