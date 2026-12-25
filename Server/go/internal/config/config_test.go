package config

import (
	"strings"
	"testing"
)

func configTestLookup(base map[string]string) func(string) (string, bool) {
	return func(k string) (string, bool) { v, ok := base[k]; return v, ok }
}

func TestLoadFCMConfigRequiresAllFourFields(t *testing.T) {
	base := map[string]string{
		"DATABASE_PATH":   "/tmp/account.db",
		"APPLE_BUNDLE_ID": "test.whale.app",
	}
	cfg, err := Load(configTestLookup(base))
	if err != nil {
		t.Fatalf("load defaults: %v", err)
	}
	if cfg.FCM != nil {
		t.Fatalf("FCM must be nil by default, got %+v", cfg.FCM)
	}
	if cfg.FCMAPIBase != DefaultFCMAPIBase || DefaultFCMAPIBase != "https://fcm.googleapis.com" {
		t.Fatalf("bad default FCMAPIBase: %q", cfg.FCMAPIBase)
	}
	if cfg.FCMTokenURL != DefaultFCMTokenURL || DefaultFCMTokenURL != "https://oauth2.googleapis.com/token" {
		t.Fatalf("bad default FCMTokenURL: %q", cfg.FCMTokenURL)
	}

	full := map[string]string{
		"FCM_PROJECT_ID":             "whale-proj",
		"FCM_CLIENT_EMAIL":           "svc@whale-proj.iam.gserviceaccount.com",
		"FCM_PRIVATE_KEY":            "  -----BEGIN PRIVATE KEY-----\nMIIabc\n-----END PRIVATE KEY-----  ",
		"FCM_ANDROID_APPLICATION_ID": "dev.dsh.whale.android",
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
		if err != nil || got.FCM != nil {
			t.Fatalf("missing %s must leave FCM nil: cfg=%+v err=%v", missing, got.FCM, err)
		}

		envBlank := map[string]string{}
		for k, v := range env {
			envBlank[k] = v
		}
		for k, v := range full {
			envBlank[k] = v
		}
		envBlank[missing] = "   "
		got, err = Load(configTestLookup(envBlank))
		if err != nil || got.FCM != nil {
			t.Fatalf("blank %s must leave FCM nil: cfg=%+v err=%v", missing, got.FCM, err)
		}
	}

	env := map[string]string{}
	for k, v := range base {
		env[k] = v
	}
	for k, v := range full {
		env[k] = v
	}
	got, err := Load(configTestLookup(env))
	if err != nil || got.FCM == nil {
		t.Fatalf("full FCM config must enable FCM: %+v %v", got.FCM, err)
	}
	if got.FCM.ProjectID != "whale-proj" || got.FCM.ClientEmail != "svc@whale-proj.iam.gserviceaccount.com" ||
		got.FCM.AndroidApplicationID != "dev.dsh.whale.android" || !strings.Contains(got.FCM.PrivateKey, "MIIabc\n") || strings.HasPrefix(got.FCM.PrivateKey, " ") {
		t.Fatalf("unexpected FCM fields: %+v", got.FCM)
	}
	if got.FCMAPIBase != DefaultFCMAPIBase || got.FCMTokenURL != DefaultFCMTokenURL {
		t.Fatalf("defaults must stay when env overrides absent: %q %q", got.FCMAPIBase, got.FCMTokenURL)
	}

	env["FCM_API_BASE"] = "http://127.0.0.1:18080/fcm"
	env["FCM_TOKEN_URL"] = "http://127.0.0.1:18080/oauth/token"
	overridden, err := Load(configTestLookup(env))
	if err != nil || overridden.FCMAPIBase != "http://127.0.0.1:18080/fcm" || overridden.FCMTokenURL != "http://127.0.0.1:18080/oauth/token" {
		t.Fatalf("FCM base/token URL overrides not applied: %+v %v", overridden, err)
	}
}

func TestLoadFCMAndAPNsAreIndependent(t *testing.T) {
	cfg, err := Load(configTestLookup(map[string]string{
		"DATABASE_PATH":              "/tmp/account.db",
		"APPLE_BUNDLE_ID":            "test.whale.app",
		"FCM_PROJECT_ID":             "p",
		"FCM_CLIENT_EMAIL":           "e@p.iam.gserviceaccount.com",
		"FCM_PRIVATE_KEY":            "key",
		"FCM_ANDROID_APPLICATION_ID": "app.id",
	}))
	if err != nil || cfg.FCM == nil || cfg.APNs != nil {
		t.Fatalf("FCM alone must not require or set APNs: %+v %v", cfg, err)
	}
}
