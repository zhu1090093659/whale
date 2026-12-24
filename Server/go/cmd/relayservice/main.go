// Command relayservice runs the self-hosted Whale relay meeting point.
package main

import (
	"context"
	"errors"
	"io"
	"os"
	"time"

	"dsh/accountservice/internal/netutil"
	"dsh/accountservice/internal/obs"
	"dsh/accountservice/internal/relay"
)

func main() { os.Exit(run(os.LookupEnv, os.Stdout, os.Stderr)) }

func run(lookup func(string) (string, bool), stdout, stderr io.Writer) int {
	log := obs.New(stdout, stderr)
	cfg, err := relay.Load(lookup)
	if err != nil {
		var configErr *relay.ConfigError
		if errors.As(err, &configErr) {
			for _, problem := range configErr.Problems {
				log.Error("configuration invalid", "detail", problem)
			}
		} else {
			log.Error("startup failed", "detail", err.Error())
		}
		return 1
	}
	return serve(cfg, log)
}

func serve(cfg *relay.Config, log *obs.Logger) int {
	leases, err := relay.OpenLeases(cfg.DatabasePath)
	if err != nil {
		log.Error("startup failed", "detail", err.Error())
		return 1
	}
	defer func() { _ = leases.Close() }()
	gate := "absent"
	if cfg.InternalSecret != "" {
		gate = "configured via " + cfg.GrantURL
	}
	log.Info("relay ledger ready", "databasePath", cfg.DatabasePath, "publicSuffix", cfg.PublicSuffix, "connectorUrl", cfg.ConnectorURL, "grantGate", gate)
	if cfg.InternalSecret == "" {
		log.Warn("RELAY_INTERNAL_SECRET is not set: claims are not tier-gated and no quota is written; set the same variable name on the account service to enable tier admission")
	}

	pruneDone := make(chan struct{})
	defer close(pruneDone)
	go func() {
		t := time.NewTicker(24 * time.Hour)
		defer t.Stop()
		for {
			if removed, err := leases.Prune(context.Background(), time.Now().Add(-relay.LeaseTTL).Unix()); err != nil {
				log.Warn("lease prune failed", "detail", err.Error())
			} else if removed > 0 {
				log.Info("leases pruned", "removed", removed)
			}
			select {
			case <-pruneDone:
				return
			case <-t.C:
			}
		}
	}()
	return netutil.ServeHTTP(cfg.Host, cfg.Port, relay.New(cfg, leases, log), log)
}
