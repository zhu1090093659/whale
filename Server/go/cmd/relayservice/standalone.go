package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	"golang.org/x/term"

	"dsh/accountservice/internal/obs"
	"dsh/accountservice/internal/relay"
)

func standaloneMain(args []string) error {
	if len(args) == 1 && (args[0] == "--help" || args[0] == "-h") {
		fmt.Println(usage)
		return nil
	}
	opts, dir, err := parseOptions(args, os.LookupEnv)
	if err != nil {
		return err
	}
	lock, fresh, err := openDirectory(dir)
	if err != nil {
		return err
	}
	defer lock.Close()
	var console *bufio.Scanner
	if term.IsTerminal(int(os.Stdin.Fd())) && term.IsTerminal(int(os.Stdout.Fd())) {
		console = bufio.NewScanner(os.Stdin)
	}
	cfg, err := readConfig(dir, opts, fresh, console)
	if err != nil {
		return err
	}
	key, err := loadIdentity(dir, &cfg, fresh)
	if err != nil {
		return err
	}
	addr := net.JoinHostPort(cfg.Listen, strconv.Itoa(cfg.Port))
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return fmt.Errorf("无法监听 %s，请检查端口占用或权限：%w", addr, err)
	}
	defer ln.Close()
	certs, err := newCertificates(dir, cfg, key)
	if err != nil {
		return err
	}
	if fresh {
		raw, err := x509.MarshalECPrivateKey(key)
		if err != nil {
			return err
		}
		if err := saveFile(dir, "identity.key", raw); err != nil {
			return err
		}
	}
	app, err := relay.OpenStandalone(filepath.Join(dir, "standalone.sqlite"), cfg.PrivateIdentity, cfg.MaxHosts, fresh, obs.New(os.Stderr, os.Stderr))
	if err != nil {
		return err
	}
	defer app.Close()
	if fresh || opts.MaxHosts != 0 {
		cfgJSON, err := json.MarshalIndent(cfg, "", "  ")
		if err != nil {
			return err
		}
		if err := saveFile(dir, "instance.json", cfgJSON); err != nil {
			return err
		}
	}
	bindings, err := app.Bindings()
	if err != nil {
		return err
	}
	fmt.Fprintf(os.Stderr, "个人中继 %s 正在监听 %s，TLS：%s，已绑定 %d/%d。数据目录：%s\n", cfg.PublicOrigin, addr, cfg.TLS, len(bindings), cfg.MaxHosts, dir)
	if cfg.TLS == "auto" {
		fmt.Fprintln(os.Stderr, "正在加载或签发证书，证书就绪前不接受应用连接。")
	}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	if console != nil {
		go administer(console, os.Stdout, app, cancel)
	} else {
		fmt.Fprintln(os.Stderr, "非交互模式：本机管理已关闭。请在受保护终端前台运行以领取邀请或吊销绑定。")
	}
	return serveStandalone(ctx, ln, app, certs)
}

// No HTTP admin route, invite command-line flag, or fallback to a log stream.
func administer(scanner *bufio.Scanner, out io.Writer, app *relay.Standalone, stop context.CancelFunc) {
	const help = "本机命令：invite 领取邀请；cancel 作废全部待用邀请；list 查看绑定；revoke <完整路由> 吊销；stop 停机。"
	fmt.Fprintln(out, help)
	for scanner.Scan() {
		parts := strings.Fields(scanner.Text())
		if len(parts) == 0 {
			continue
		}
		var err error
		switch {
		case len(parts) == 1 && parts[0] == "invite":
			var invite relay.Invitation
			invite, err = app.Invite()
			if err == nil {
				fmt.Fprintln(out, "请在 10 分钟内通过安全渠道传给宿主，勿截图或转发：")
				err = json.NewEncoder(out).Encode(invite)
			}
		case len(parts) == 1 && parts[0] == "cancel":
			err = app.CancelInvites()
			if err == nil {
				fmt.Fprintln(out, "已作废全部待用邀请。")
			}
		case len(parts) == 1 && parts[0] == "list":
			var entries []relay.Binding
			entries, err = app.Bindings()
			if err == nil {
				fmt.Fprintln(out, "已绑定宿主：", len(entries))
				for _, b := range entries {
					state := "离线"
					if b.Attached {
						state = "已连接"
					}
					if b.Expires <= time.Now().Unix() {
						state = "待续租"
					}
					fmt.Fprintf(out, "路由 %s ｜ 宿主 %s ｜ %s ｜ 到期 %s\n", b.Route, b.ID, state, time.Unix(b.Expires, 0).Format(time.RFC3339))
				}
			}
		case len(parts) == 2 && parts[0] == "revoke":
			err = app.Revoke(parts[1])
			if err == nil {
				fmt.Fprintln(out, "已吊销，重新绑定需要新邀请。")
			}
		case len(parts) == 1 && parts[0] == "stop":
			stop()
			return
		default:
			fmt.Fprintln(out, help)
		}
		if err != nil {
			fmt.Fprintln(out, "操作失败，请检查本机存储和目标路由。")
		}
	}
}

func serveStandalone(ctx context.Context, ln net.Listener, app *relay.Standalone, certs *certificates) error {
	srv := &http.Server{Handler: app, ReadHeaderTimeout: 10 * time.Second, ReadTimeout: 20 * time.Second, WriteTimeout: 30 * time.Second, IdleTimeout: 60 * time.Second, MaxHeaderBytes: 16 << 10, ErrorLog: log.New(io.Discard, "", 0)}
	finished := make(chan error, 1)
	go func() { finished <- srv.Serve(tls.NewListener(ln, certs.config())) }()
	go certs.monitor(ctx)
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	var failure error
	for failure == nil {
		select {
		case <-ctx.Done():
			failure = http.ErrServerClosed
		case err := <-finished:
			failure = err
		case <-tick.C:
			if app.Expire() != nil {
				failure = errors.New("无法核验有效租约，停止转发，请检查数据库")
			}
		}
	}
	deadline, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := srv.Shutdown(deadline); err != nil {
		_ = srv.Close()
		return err
	}
	if errors.Is(failure, http.ErrServerClosed) {
		return nil
	}
	return failure
}

func (c *certificates) monitor(ctx context.Context) {
	var announced time.Time
	for {
		interval := time.Hour
		if err := c.refresh(time.Now()); err != nil {
			fmt.Fprintln(os.Stderr, "证书签发或更新失败，将重试；仅在现有证书有效期内接受连接。", err)
			interval = 5 * time.Minute
		}
		if v := c.current.Load(); v != nil {
			if !v.Leaf.NotAfter.Equal(announced) {
				announced = v.Leaf.NotAfter
				fmt.Fprintln(os.Stderr, "证书就绪，有效期至：", announced.Format(time.RFC3339))
			}
			if time.Until(v.Leaf.NotAfter) < 7*24*time.Hour {
				fmt.Fprintln(os.Stderr, "证书即将或已经过期，请核对续签状态：", v.Leaf.NotAfter.Format(time.RFC3339))
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(interval):
		}
	}
}
