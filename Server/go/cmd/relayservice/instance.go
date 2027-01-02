package main

import (
	"bufio"
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"dsh/accountservice/internal/relay"
)

const usage = `用法：whale-relay --standalone [--data-dir 专属目录] [--public-origin wss://域名或IP[:端口] --port 监听端口]
  [--listen 监听IP] [--tls auto|files|pinned] [--cert-file 证书链 --key-file 私钥] [--max-hosts 1..64]
域名自动签发要求公网 443 并同意 Let’s Encrypt 服务条款；其他域名端口请导入证书。IP 默认使用带外指纹。`

type instanceConfig struct {
	relay.PrivateIdentity
	Listen   string `json:"listen"`
	Port     int    `json:"port"`
	TLS      string `json:"tls"`
	CertFile string `json:"certFile,omitempty"`
	KeyFile  string `json:"keyFile,omitempty"`
	MaxHosts int    `json:"maxHosts"`
}

func parseOptions(args []string, lookup func(string) (string, bool)) (instanceConfig, string, error) {
	var opts instanceConfig
	for _, key := range []string{"DATABASE_PATH", "RELAY_INTERNAL_SECRET", "RELAY_GRANT_URL", "RELAY_PUBLIC_SUFFIX", "RELAY_CONNECTOR_URL", "RELAY_RENDEZVOUS_POSTGRES_URL", "RELAY_RENDEZVOUS_SNAPSHOT_PATH", "RELAY_STUN_UDP_ADDR", "RELAY_OBSERVED_HTTP", "RELAY_OBSERVED_TCP_ADDR"} {
		if val, _ := lookup(key); strings.TrimSpace(val) != "" {
			return opts, "", fmt.Errorf("不能混用托管设置 %s，请清除后重试", key)
		}
	}
	flags := flag.NewFlagSet("whale-relay", flag.ContinueOnError)
	flags.SetOutput(io.Discard)
	root := flags.String("data-dir", "", "")
	flags.StringVar(&opts.PublicOrigin, "public-origin", "", "")
	flags.IntVar(&opts.Port, "port", 0, "")
	flags.StringVar(&opts.Listen, "listen", "", "")
	flags.StringVar(&opts.TLS, "tls", "", "")
	flags.StringVar(&opts.CertFile, "cert-file", "", "")
	flags.StringVar(&opts.KeyFile, "key-file", "", "")
	flags.IntVar(&opts.MaxHosts, "max-hosts", 0, "")
	if err := flags.Parse(args); err != nil || flags.NArg() != 0 {
		return opts, "", errors.New(usage)
	}
	var invalid bool
	flags.Visit(func(f *flag.Flag) {
		if f.Value.String() == "" || (f.Name == "max-hosts" && opts.MaxHosts == 0) || (f.Name == "port" && opts.Port == 0) {
			invalid = true
		}
	})
	if invalid {
		return opts, "", errors.New(usage)
	}
	if *root == "" {
		config, err := os.UserConfigDir()
		if err != nil {
			return opts, "", errors.New("请用 --data-dir 指定专属目录")
		}
		*root = filepath.Join(config, "whale-relay", "standalone")
	}
	path, err := filepath.Abs(*root)
	return opts, path, err
}

func checkedFile(path string) error {
	info, err := os.Lstat(path)
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() {
		return errors.New("实例文件或密钥不能是目录或符号链接")
	}
	return privateAccess(path, info)
}

func openDirectory(dir string) (*os.File, bool, error) {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, false, err
	}
	info, err := os.Lstat(dir)
	if err != nil || !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		return nil, false, errors.New("需要独立的本地数据目录，禁止链接")
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil, false, err
	}
	if len(entries) == 0 {
		if err := protectDirectory(dir); err != nil {
			return nil, false, err
		}
		info, err = os.Lstat(dir)
		if err != nil {
			return nil, false, err
		}
	}
	if err := privateAccess(dir, info); err != nil {
		return nil, false, err
	}
	lockPath := filepath.Join(dir, "instance.lock")
	if _, err := os.Lstat(lockPath); err == nil {
		if err := checkedFile(lockPath); err != nil {
			return nil, false, err
		}
	}
	lock, err := os.OpenFile(lockPath, os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, false, err
	}
	fail := func(err error) (*os.File, bool, error) { _ = lock.Close(); return nil, false, err }
	if err := lockInstance(lock); err != nil {
		return fail(errors.New("数据目录已被占用或无法加锁，请关闭其他进程并检查权限"))
	}
	entries, err = os.ReadDir(dir)
	if err != nil {
		return fail(err)
	}
	fresh := len(entries) == 1 && entries[0].Name() == "instance.lock"
	if !fresh {
		for _, file := range []string{"instance.json", "identity.key", "standalone.sqlite"} {
			if err := checkedFile(filepath.Join(dir, file)); err != nil {
				return fail(fmt.Errorf("不是完整的专属实例，请恢复原目录或指定空目录（%s）：%w", file, err))
			}
		}
		for _, entry := range entries {
			if entry.Type()&os.ModeSymlink != 0 {
				return fail(errors.New("专属目录不能包含符号链接"))
			}
		}
	}
	return lock, fresh, nil
}

func readConfig(dir string, opts instanceConfig, fresh bool, console *bufio.Scanner) (instanceConfig, error) {
	cfg := opts
	if !fresh {
		data, err := os.ReadFile(filepath.Join(dir, "instance.json"))
		if err != nil {
			return cfg, err
		}
		cfg = instanceConfig{}
		dec := json.NewDecoder(bytes.NewReader(data))
		dec.DisallowUnknownFields()
		if !json.Valid(data) || dec.Decode(&cfg) != nil || cfg.InstanceID == "" || cfg.MaxHosts < 1 || cfg.Listen == "" || cfg.TLS == "" {
			return cfg, errors.New("实例配置损坏，请恢复备份")
		}
		if opts.PublicOrigin != "" {
			opts.PublicOrigin, err = relay.PublicOrigin(opts.PublicOrigin)
			if err != nil {
				return cfg, err
			}
		}
		for _, name := range []*string{&opts.CertFile, &opts.KeyFile} {
			if *name != "" {
				*name, err = filepath.Abs(*name)
				if err != nil {
					return cfg, err
				}
			}
		}
		if (opts.PublicOrigin != "" && opts.PublicOrigin != cfg.PublicOrigin) ||
			(opts.Listen != "" && opts.Listen != cfg.Listen) || (opts.Port != 0 && opts.Port != cfg.Port) ||
			(opts.TLS != "" && opts.TLS != cfg.TLS) || (opts.CertFile != "" && opts.CertFile != cfg.CertFile) ||
			(opts.KeyFile != "" && opts.KeyFile != cfg.KeyFile) {
			return cfg, errors.New("参数与原实例冲突，请核对 --data-dir，不能覆盖已有入口或证书配置")
		}
		if opts.MaxHosts != 0 {
			cfg.MaxHosts = opts.MaxHosts
		}
	} else {
		prompt := func(hint string) string {
			if console == nil {
				return ""
			}
			fmt.Print(hint)
			if console.Scan() {
				return strings.TrimSpace(console.Text())
			}
			return ""
		}
		if cfg.PublicOrigin == "" {
			cfg.PublicOrigin = prompt("公开入口（wss://…）：")
		}
		if cfg.Port == 0 {
			if raw := prompt("监听 TCP 端口 [443]："); raw != "" {
				cfg.Port, _ = strconv.Atoi(raw)
			} else if console != nil {
				cfg.Port = 443
			}
		}
		if cfg.PublicOrigin == "" || cfg.Port == 0 {
			return cfg, errors.New("首次运行需要 --public-origin、--port 与适用的 TLS 来源；可在本机终端交互配置")
		}
		if cfg.Listen == "" {
			cfg.Listen = "0.0.0.0"
		}
		if cfg.MaxHosts == 0 {
			cfg.MaxHosts = 1
		}
		if cfg.TLS == "" && (cfg.CertFile != "" || cfg.KeyFile != "") {
			cfg.TLS = "files"
		}
		if cfg.TLS == "" && opts.PublicOrigin == "" {
			cfg.TLS = prompt("证书来源 auto（同意 Let’s Encrypt 服务条款）、files 或 pinned [自动选择]：")
		}
		if cfg.TLS == "files" {
			if cfg.CertFile == "" {
				cfg.CertFile = prompt("证书链文件：")
			}
			if cfg.KeyFile == "" {
				cfg.KeyFile = prompt("私钥文件：")
			}
		}
	}
	origin, err := relay.PublicOrigin(cfg.PublicOrigin)
	if err != nil {
		return cfg, err
	}
	cfg.PublicOrigin = origin
	u, _ := url.Parse(origin)
	ip := net.ParseIP(u.Hostname())
	if fresh && opts.Listen == "" && ip != nil && ip.To4() == nil {
		cfg.Listen = "::"
	}
	if net.ParseIP(cfg.Listen) == nil || cfg.Port < 1 || cfg.Port > 65535 || cfg.MaxHosts < 1 || cfg.MaxHosts > 64 {
		return cfg, errors.New("监听 IP、TCP 端口（1–65535）或容量（1–64）无效")
	}
	if cfg.TLS == "" {
		if ip != nil {
			cfg.TLS = "pinned"
		} else {
			cfg.TLS = "auto"
		}
	}
	if cfg.TLS != "files" && (cfg.KeyFile != "" || cfg.CertFile != "") {
		return cfg, errors.New("导入证书时必须选择 --tls files")
	}
	switch cfg.TLS {
	case "auto":
		if ip != nil || u.Port() != "" || cfg.Port != 443 {
			return cfg, errors.New("自动签发需要域名和公网 TCP 443，请用 --cert-file 与 --key-file 导入证书或沿用原反代")
		}
	case "files":
		if cfg.KeyFile == "" || cfg.CertFile == "" {
			return cfg, errors.New("请同时指定 --cert-file 与 --key-file")
		}
		cfg.CertFile, err = filepath.Abs(cfg.CertFile)
		if err != nil {
			return cfg, err
		}
		cfg.KeyFile, err = filepath.Abs(cfg.KeyFile)
		if err != nil {
			return cfg, err
		}
	case "pinned":
		if ip == nil {
			return cfg, errors.New("带外指纹仅用于 IP 入口")
		}
	default:
		return cfg, errors.New("--tls 必须为 auto、files 或 pinned")
	}
	return cfg, nil
}

// The instance key is never reconstructed when a pre-existing directory is damaged.
func loadIdentity(dir string, cfg *instanceConfig, fresh bool) (*ecdsa.PrivateKey, error) {
	path := filepath.Join(dir, "identity.key")
	var key *ecdsa.PrivateKey
	var err error
	if fresh {
		key, err = ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	} else {
		var raw []byte
		raw, err = os.ReadFile(path)
		if err == nil {
			key, err = x509.ParseECPrivateKey(raw)
		}
	}
	if err != nil || key.Curve != elliptic.P256() {
		return nil, errors.New("实例密钥不可用，请恢复原身份材料")
	}
	spki, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		return nil, err
	}
	sum := sha256.Sum256(spki)
	id := hex.EncodeToString(sum[:16])
	pin := ""
	if cfg.TLS == "pinned" {
		pin = base64.RawURLEncoding.EncodeToString(sum[:])
	}
	if !fresh && (cfg.InstanceID != id || cfg.Pin != pin) {
		return nil, errors.New("服务公钥与原实例不一致，请恢复原身份材料")
	}
	cfg.InstanceID = id
	cfg.Pin = pin
	return key, nil
}

func saveFile(dir, name string, data []byte) error {
	f, err := os.CreateTemp(dir, ".initializing-")
	if err != nil {
		return err
	}
	path := f.Name()
	defer os.Remove(path)
	_, err = f.Write(data)
	if err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(path, filepath.Join(dir, name))
}
