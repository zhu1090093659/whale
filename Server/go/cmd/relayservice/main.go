// Command relayservice runs the self-hosted Whale relay meeting point.
package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"time"

	"dsh/accountservice/internal/netutil"
	"dsh/accountservice/internal/obs"
	"dsh/accountservice/internal/relay"
)

func main() {
	if len(os.Args) > 1 && os.Args[1] == "--standalone" {
		if err := standaloneMain(os.Args[2:]); err != nil {
			fmt.Fprintln(os.Stderr, "独立中继：", err)
			os.Exit(1)
		}
		return
	}
	for _, arg := range os.Args[1:] {
		if strings.HasPrefix(arg, "--standalone") {
			fmt.Fprintln(os.Stderr, "请将 --standalone 放在首个参数位置")
			os.Exit(1)
		}
	}
	os.Exit(run(os.LookupEnv, os.Stdout, os.Stderr))
}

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
	opts, err := loadConnectivityOptions(lookup)
	if err != nil {
		log.Error("configuration invalid", "detail", err.Error())
		return 1
	}
	return serve(cfg, log, opts)
}

type connectivityOptions struct {
	stunUDPAddr            string
	observedHTTPMode       relay.ObservationHTTPMode
	observedTCPAddr        string
	rendezvousSnapshotPath string
}

func loadConnectivityOptions(lookup func(string) (string, bool)) (connectivityOptions, error) {
	get := func(k string) string { v, _ := lookup(k); return strings.TrimSpace(v) }
	opts := connectivityOptions{
		stunUDPAddr:            get("RELAY_STUN_UDP_ADDR"),
		observedHTTPMode:       relay.ObservationHTTPMode(get("RELAY_OBSERVED_HTTP")),
		observedTCPAddr:        get("RELAY_OBSERVED_TCP_ADDR"),
		rendezvousSnapshotPath: get("RELAY_RENDEZVOUS_SNAPSHOT_PATH"),
	}
	if opts.observedHTTPMode == "" {
		opts.observedHTTPMode = relay.ObservationHTTPDirect
	}
	switch opts.observedHTTPMode {
	case relay.ObservationHTTPOff, relay.ObservationHTTPDirect, relay.ObservationHTTPLoopback:
	default:
		return opts, fmt.Errorf("RELAY_OBSERVED_HTTP 必须为 off、direct 或 loopback，当前为 %q", opts.observedHTTPMode)
	}
	if opts.stunUDPAddr != "" {
		if _, err := net.ResolveUDPAddr("udp", opts.stunUDPAddr); err != nil {
			return opts, fmt.Errorf("RELAY_STUN_UDP_ADDR 无效：%w", err)
		}
	}
	if opts.observedTCPAddr != "" {
		if _, err := net.ResolveTCPAddr("tcp", opts.observedTCPAddr); err != nil {
			return opts, fmt.Errorf("RELAY_OBSERVED_TCP_ADDR 无效：%w", err)
		}
	}
	if opts.rendezvousSnapshotPath != "" && !filepath.IsAbs(opts.rendezvousSnapshotPath) {
		return opts, fmt.Errorf("RELAY_RENDEZVOUS_SNAPSHOT_PATH 必须是绝对路径，当前为 %q", opts.rendezvousSnapshotPath)
	}
	return opts, nil
}

func serve(cfg *relay.Config, log *obs.Logger, extra ...connectivityOptions) int {
	var leases *relay.LeaseStore
	var err error
	storeName := cfg.DatabasePath
	if cfg.RendezvousPostgresURL != "" {
		storeName = "PostgreSQL"
		leases, err = relay.OpenPostgresLeases(cfg.RendezvousPostgresURL)
	} else {
		leases, err = relay.OpenLeases(cfg.DatabasePath)
	}
	if err != nil {
		log.Error("启动失败", "detail", err.Error())
		return 1
	}
	defer func() { _ = leases.Close() }()
	gate := "absent"
	if cfg.InternalSecret != "" {
		gate = "configured via " + cfg.GrantURL
	}
	log.Info("中继租约台账已就绪", "databasePath", storeName, "publicSuffix", cfg.PublicSuffix, "connectorUrl", cfg.ConnectorURL, "grantGate", gate)
	if cfg.InternalSecret == "" {
		log.Warn("未设置 RELAY_INTERNAL_SECRET：claim 不按档位准入且不写配额；请在账号服务设置同名变量以启用档位准入")
	}

	pruneDone := make(chan struct{})
	defer close(pruneDone)
	go func() {
		t := time.NewTicker(24 * time.Hour)
		defer t.Stop()
		for {
			if removed, err := leases.Prune(context.Background(), time.Now().Add(-relay.LeaseTTL).Unix()); err != nil {
				log.Warn("租约清理失败", "detail", err.Error())
			} else if removed > 0 {
				log.Info("租约清理完成", "removed", removed)
			}
			select {
			case <-pruneDone:
				return
			case <-t.C:
			}
		}
	}()
	opts := connectivityOptions{observedHTTPMode: relay.ObservationHTTPDirect}
	if len(extra) > 0 {
		opts = extra[0]
	}
	app := relay.New(cfg, leases, log)
	if opts.rendezvousSnapshotPath != "" {
		if err := app.ConfigureRendezvousSnapshot(opts.rendezvousSnapshotPath); err != nil {
			log.Error("Rendezvous 快照启动失败", "detail", err.Error())
			return 1
		}
		log.Info("Rendezvous 快照存储已配置", "snapshotPath", opts.rendezvousSnapshotPath)
	}
	defer func() {
		if err := app.Close(); err != nil {
			log.Warn("Rendezvous 快照关闭失败", "detail", err.Error())
		}
	}()
	if err := app.ConfigureObservation(relay.ObservationConfig{HTTPMode: opts.observedHTTPMode}); err != nil {
		log.Error("观测配置无效", "detail", err.Error())
		return 1
	}
	if opts.stunUDPAddr != "" {
		stunCtx, cancel := context.WithCancel(context.Background())
		defer cancel()
		stunSrv, err := relay.ListenSTUN(stunCtx, opts.stunUDPAddr, relay.STUNServerConfig{})
		if err != nil {
			log.Error("STUN 监听失败", "detail", err.Error())
			return 1
		}
		defer stunSrv.Close()
		log.Info("STUN 正在监听", "addr", stunSrv.Addr().String())
	}
	if opts.observedTCPAddr != "" {
		tcpCtx, cancel := context.WithCancel(context.Background())
		defer cancel()
		tcpObs, err := relay.ListenTCPObserver(tcpCtx, opts.observedTCPAddr, relay.TCPObserverConfig{})
		if err != nil {
			log.Error("TCP 观测监听失败", "detail", err.Error())
			return 1
		}
		defer tcpObs.Close()
		log.Info("TCP 观测正在监听", "addr", tcpObs.Addr().String())
	}
	return netutil.ServeHTTP(cfg.Host, cfg.Port, app, log)
}
