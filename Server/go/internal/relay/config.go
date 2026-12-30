// Package relay implements the self-hosted relay meeting point (control + bridge data plane).
package relay

import (
	"net"
	"net/url"
	"strconv"
	"strings"

	"dsh/accountservice/internal/netutil"
)

const (
	DefaultHost         = "127.0.0.1"
	DefaultPort         = 18789
	DefaultPublicSuffix = ".relay.chatwithai.icu"
	DefaultConnectorURL = "wss://relay.chatwithai.icu/__relay/connector"
	DefaultGrantURL     = "http://127.0.0.1:18787/internal/relay/grant"
)

type Config struct {
	DatabasePath, Host         string
	RendezvousPostgresURL      string
	Port                       int
	BuildRev                   *string
	PublicSuffix, ConnectorURL string
	InternalSecret, GrantURL   string
}

type ConfigError = netutil.ConfigError

func Load(lookup func(string) (string, bool)) (*Config, error) {
	env := netutil.Env{Lookup: lookup}
	var problems []string
	dbPath := env.Trim("DATABASE_PATH")
	pg := env.Trim("RELAY_RENDEZVOUS_POSTGRES_URL")
	if pg == "" && dbPath == "" {
		problems = append(problems, "DATABASE_PATH is required: absolute path of the relay SQLite file, e.g. /var/lib/whale-go/relay.db")
	} else if pg != "" {
		if _, err := postgresURL(pg); err != nil {
			problems = append(problems, err.Error())
		}
		if dbPath != "" || env.Trim("RELAY_RENDEZVOUS_SNAPSHOT_PATH") != "" {
			problems = append(problems, "共享目录不能同时配置 DATABASE_PATH 或 RELAY_RENDEZVOUS_SNAPSHOT_PATH")
		}
	}
	port := env.Port(DefaultPort, &problems)
	suffix := env.Trim("RELAY_PUBLIC_SUFFIX")
	if suffix == "" {
		suffix = DefaultPublicSuffix
	} else if !strings.HasPrefix(suffix, ".") || strings.ContainsAny(suffix, "/:") {
		problems = append(problems, "RELAY_PUBLIC_SUFFIX must start with a dot and carry no path or port, e.g. "+DefaultPublicSuffix+", got "+strconv.Quote(suffix))
	}
	connectorURL := env.Trim("RELAY_CONNECTOR_URL")
	if connectorURL == "" {
		connectorURL = DefaultConnectorURL
	} else if u, err := url.Parse(connectorURL); err != nil || (u.Scheme != "wss" && u.Scheme != "ws") || u.Host == "" {
		problems = append(problems, "RELAY_CONNECTOR_URL must be an absolute ws:// or wss:// URL, e.g. "+DefaultConnectorURL+", got "+strconv.Quote(connectorURL))
	}
	grantURL := env.Trim("RELAY_GRANT_URL")
	if grantURL == "" {
		grantURL = DefaultGrantURL
	} else if u, err := url.Parse(grantURL); err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		problems = append(problems, "RELAY_GRANT_URL must be an absolute http:// or https:// URL, e.g. "+DefaultGrantURL+", got "+strconv.Quote(grantURL))
	} else if !netutil.IsLoopbackRemote(u.Host) {
		problems = append(problems, "RELAY_GRANT_URL must point at a loopback address: the grant is a 30-day credential and never leaves the machine, got "+strconv.Quote(grantURL))
	}
	if len(problems) > 0 {
		return nil, &ConfigError{Problems: problems}
	}
	host := env.Trim("HOST")
	if host == "" {
		host = DefaultHost
	}
	cfg := &Config{
		DatabasePath:          dbPath,
		RendezvousPostgresURL: pg,
		Host:                  host,
		Port:                  port,
		PublicSuffix:          suffix,
		ConnectorURL:          connectorURL,
		InternalSecret:        env.Trim("RELAY_INTERNAL_SECRET"),
		GrantURL:              grantURL,
	}
	if rev := env.Trim("BUILD_REV"); rev != "" {
		cfg.BuildRev = &rev
	}
	return cfg, nil
}

func (c *Config) instanceOfHost(host string) (string, bool) {
	if host == "" {
		return "", false
	}
	if name, _, err := net.SplitHostPort(host); err == nil {
		host = name
	}
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	if !strings.HasSuffix(host, c.PublicSuffix) {
		return "", false
	}
	id := strings.TrimSuffix(host, c.PublicSuffix)
	return id, idPattern.MatchString(id)
}

func (c *Config) hostnameOf(id string) string { return id + c.PublicSuffix }
