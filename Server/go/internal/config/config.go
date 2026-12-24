// Package config parses environment variables into accountservice Config.
package config

import (
	"strings"

	"dsh/accountservice/internal/netutil"
)

const (
	DefaultPort            = 8787
	DefaultHost            = "127.0.0.1"
	DefaultAppleJWKSURL    = "https://appleid.apple.com/auth/keys"
	DefaultGithubTokenURL  = "https://github.com/login/oauth/access_token"
	DefaultGithubUserURL   = "https://api.github.com/user"
	DefaultGithubEmailsURL = "https://api.github.com/user/emails"
	DefaultAPNsProduction  = "https://api.push.apple.com"
	DefaultAPNsSandbox     = "https://api.sandbox.push.apple.com"
	DefaultAppStoreAPI     = "https://api.storekit.itunes.apple.com"
	DefaultAppStoreSandbox = "https://api.storekit-sandbox.itunes.apple.com"
)

type Github struct{ ClientID, ClientSecret string }
type AppStore struct{ KeyID, IssuerID, PrivateKeyPEM string }
type APNs struct{ KeyID, TeamID, BundleID, PrivateKeyP8 string }

type Config struct {
	DatabasePath, AppleBundleID, Host string
	Port                              int
	BuildRev, AccountServiceOrigin    *string
	AssertionKeyJWK                   string
	Github                            *Github
	AppStore                          *AppStore
	APNs                              *APNs
	AdminToken, RelayTokenSecret      string
	RelayGrantSecret                  string
	RelayInternalSecret               string
	AllowAppStoreSandbox              bool
	MigrationsDir                     string
	AppleJWKSURL, GithubTokenURL      string
	GithubUserURL, GithubEmailsURL    string
	APNsBaseProduction                string
	APNsBaseSandbox                   string
	AppStoreAPIBase                   string
	AppStoreSandboxBase               string
}

type ConfigError = netutil.ConfigError

func Load(lookup func(string) (string, bool)) (*Config, error) {
	env := netutil.Env{Lookup: lookup}
	var problems []string
	dbPath := env.Trim("DATABASE_PATH")
	if dbPath == "" {
		problems = append(problems, "DATABASE_PATH is required: absolute path of the SQLite file, e.g. /var/lib/whale/account.db")
	}
	bundleID := env.Trim("APPLE_BUNDLE_ID")
	if bundleID == "" {
		problems = append(problems, "APPLE_BUNDLE_ID is required: the aud of Apple identityToken, i.e. the app bundle id")
	}
	port := env.Port(DefaultPort, &problems)
	if len(problems) > 0 {
		return nil, &ConfigError{Problems: problems}
	}
	host := env.Trim("HOST")
	if host == "" {
		host = DefaultHost
	}
	allowSandbox := env.Trim("APPSTORE_ALLOW_SANDBOX")
	cfg := &Config{
		DatabasePath:         dbPath,
		AppleBundleID:        bundleID,
		Port:                 port,
		Host:                 host,
		AssertionKeyJWK:      env.Trim("ACCOUNT_ASSERTION_KEY_JWK"),
		MigrationsDir:        env.Trim("MIGRATIONS_DIR"),
		AdminToken:           env.Trim("ADMIN_TOKEN"),
		RelayTokenSecret:     env.Trim("RELAY_TOKEN_SECRET"),
		RelayGrantSecret:     env.Trim("RELAY_GRANT_SECRET"),
		RelayInternalSecret:  env.Trim("RELAY_INTERNAL_SECRET"),
		AllowAppStoreSandbox: allowSandbox == "1" || strings.EqualFold(allowSandbox, "true"),
		AppleJWKSURL:         DefaultAppleJWKSURL,
		GithubTokenURL:       DefaultGithubTokenURL,
		GithubUserURL:        DefaultGithubUserURL,
		GithubEmailsURL:      DefaultGithubEmailsURL,
		APNsBaseProduction:   DefaultAPNsProduction,
		APNsBaseSandbox:      DefaultAPNsSandbox,
		AppStoreAPIBase:      DefaultAppStoreAPI,
		AppStoreSandboxBase:  DefaultAppStoreSandbox,
	}
	if rev := env.Trim("BUILD_REV"); rev != "" {
		cfg.BuildRev = &rev
	}
	if raw, ok := lookup("ACCOUNT_SERVICE_ORIGIN"); ok {
		cfg.AccountServiceOrigin = &raw
	}
	if id, sec := env.Trim("GITHUB_CLIENT_ID"), env.Trim("GITHUB_CLIENT_SECRET"); id != "" && sec != "" {
		cfg.Github = &Github{ClientID: id, ClientSecret: sec}
	}
	if kid, iss, pem := env.Trim("APPSTORE_IAP_KEY_ID"), env.Trim("APPSTORE_ISSUER_ID"), strings.TrimSpace(env.Raw("APPSTORE_PRIVATE_KEY")); kid != "" && iss != "" && pem != "" {
		cfg.AppStore = &AppStore{KeyID: kid, IssuerID: iss, PrivateKeyPEM: pem}
	}
	if kid, team, bid, p8 := env.Trim("APNS_KEY_ID"), env.Trim("APNS_TEAM_ID"), env.Trim("APNS_BUNDLE_ID"), strings.TrimSpace(env.Raw("APNS_PRIVATE_KEY_P8")); kid != "" && team != "" && bid != "" && p8 != "" {
		cfg.APNs = &APNs{KeyID: kid, TeamID: team, BundleID: bid, PrivateKeyP8: p8}
	}
	return cfg, nil
}
