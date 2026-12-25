package config

import (
	"testing"
)

func TestLoadGooglePlayConfigDefaultsAndEnablement(t *testing.T) {
	base := map[string]string{
		"DATABASE_PATH":   "/tmp/account.db",
		"APPLE_BUNDLE_ID": "test.whale.app",
	}
	cfg, err := Load(configTestLookup(base))
	if err != nil {
		t.Fatalf("load defaults: %v", err)
	}
	if cfg.GooglePlay != nil {
		t.Fatalf("GooglePlay must be nil by default, got %+v", cfg.GooglePlay)
	}
	if cfg.GooglePlayAPIBase != DefaultGooglePlayAPIBase || DefaultGooglePlayAPIBase != "https://androidpublisher.googleapis.com" {
		t.Fatalf("bad default GooglePlayAPIBase: %q", cfg.GooglePlayAPIBase)
	}
	if cfg.GooglePlayTokenURL != DefaultGooglePlayTokenURL || DefaultGooglePlayTokenURL != "https://oauth2.googleapis.com/token" {
		t.Fatalf("bad default GooglePlayTokenURL: %q", cfg.GooglePlayTokenURL)
	}
	if cfg.GooglePlayJWKSURL != DefaultGooglePlayJWKSURL || DefaultGooglePlayJWKSURL != "https://www.googleapis.com/oauth2/v3/certs" {
		t.Fatalf("bad default GooglePlayJWKSURL: %q", cfg.GooglePlayJWKSURL)
	}
	if cfg.GooglePlayPlusProductID != "package.plus.monthly" || cfg.GooglePlayProProductID != "package.pro.monthly" {
		t.Fatalf("bad default product IDs: %q %q", cfg.GooglePlayPlusProductID, cfg.GooglePlayProProductID)
	}
	if cfg.GooglePlayAllowTest || len(cfg.GooglePlayTrialOfferIDs) != 0 {
		t.Fatalf("test/trial defaults must be off: %+v", cfg)
	}

	full := map[string]string{
		"GOOGLE_PLAY_PACKAGE_NAME": "dev.dsh.whale.android",
		"GOOGLE_PLAY_CLIENT_EMAIL": "svc@whale.iam.gserviceaccount.com",
		"GOOGLE_PLAY_PRIVATE_KEY":  "  test-pem-body  ",
	}
	for missing := range full {
		env := map[string]string{}
		for k, v := range base {
			env[k] = v
		}
		for k, v := range full {
			if k != missing {
				env[k] = v
			}
		}
		got, err := Load(configTestLookup(env))
		if err != nil || got.GooglePlay != nil {
			t.Fatalf("missing %s must leave GooglePlay nil: cfg=%+v err=%v", missing, got.GooglePlay, err)
		}
	}

	env := map[string]string{}
	for k, v := range base {
		env[k] = v
	}
	for k, v := range full {
		env[k] = v
	}
	derived, err := Load(configTestLookup(env))
	if err != nil || derived.GooglePlayPlusProductID != "dev.dsh.whale.android.plus.monthly" || derived.GooglePlayProProductID != "dev.dsh.whale.android.pro.monthly" {
		t.Fatalf("enabled package must derive default product IDs: %+v %v", derived, err)
	}
	env["GOOGLE_PLAY_API_BASE"] = "http://127.0.0.1:18081"
	env["GOOGLE_PLAY_TOKEN_URL"] = "http://127.0.0.1:18081/token"
	env["GOOGLE_PLAY_JWKS_URL"] = "http://127.0.0.1:18081/certs"
	env["GOOGLE_PLAY_NOTIFICATION_AUDIENCE"] = "https://account.example.test/v1/billing/googleplay/notification"
	env["GOOGLE_PLAY_PUBSUB_SERVICE_ACCOUNT"] = "push@whale.iam.gserviceaccount.com"
	env["GOOGLE_PLAY_ALLOW_TEST"] = "true"
	env["GOOGLE_PLAY_TRIAL_OFFER_IDS"] = "trial-7d, pro-intro , ,trial-14d"
	env["GOOGLE_PLAY_PLUS_PRODUCT_ID"] = "com.example.whale.plus.monthly"
	env["GOOGLE_PLAY_PRO_PRODUCT_ID"] = "com.example.whale.pro.monthly"
	got, err := Load(configTestLookup(env))
	if err != nil || got.GooglePlay == nil {
		t.Fatalf("full config must enable GooglePlay: %+v %v", got, err)
	}
	if got.GooglePlay.PackageName != "dev.dsh.whale.android" || got.GooglePlay.ClientEmail != "svc@whale.iam.gserviceaccount.com" || got.GooglePlay.PrivateKey != "test-pem-body" {
		t.Fatalf("unexpected GooglePlay fields: %+v", got.GooglePlay)
	}
	if got.GooglePlayAPIBase != "http://127.0.0.1:18081" || got.GooglePlayTokenURL != "http://127.0.0.1:18081/token" || got.GooglePlayJWKSURL != "http://127.0.0.1:18081/certs" {
		t.Fatalf("URL overrides not applied: %+v", got)
	}
	if got.GooglePlayNotificationAudience != "https://account.example.test/v1/billing/googleplay/notification" || got.GooglePlayPubSubServiceAccount != "push@whale.iam.gserviceaccount.com" {
		t.Fatalf("notification config not applied: %+v", got)
	}
	if !got.GooglePlayAllowTest {
		t.Fatal("GOOGLE_PLAY_ALLOW_TEST=true must enable AllowTest")
	}
	if len(got.GooglePlayTrialOfferIDs) != 3 || got.GooglePlayTrialOfferIDs[0] != "trial-7d" || got.GooglePlayTrialOfferIDs[1] != "pro-intro" || got.GooglePlayTrialOfferIDs[2] != "trial-14d" {
		t.Fatalf("bad trial IDs: %#v", got.GooglePlayTrialOfferIDs)
	}
	if got.GooglePlayPlusProductID != "com.example.whale.plus.monthly" || got.GooglePlayProProductID != "com.example.whale.pro.monthly" {
		t.Fatalf("product overrides not applied: %+v", got)
	}
}
