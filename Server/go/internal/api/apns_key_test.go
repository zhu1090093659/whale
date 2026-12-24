package api

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"encoding/pem"
	"strings"
	"testing"
)

func TestImportP8PrivateKeyAcceptsEveryDeploymentShape(t *testing.T) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("gen key: %v", err)
	}
	der, _ := x509.MarshalPKCS8PrivateKey(key)
	pemText := string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}))
	body := base64.StdEncoding.EncodeToString(der)
	for _, tc := range []struct{ name, raw string }{
		{"base64 DER", body},
		{"base64 body with a space", body[:64] + " " + body[64:]},
		{"PEM", pemText},
		{"PEM with literal backslash-n", strings.ReplaceAll(pemText, "\n", `\n`)},
		{"PEM missing the newline after BEGIN", strings.Replace(pemText, "-----\n", "-----", 1)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if got, err := importP8PrivateKey(tc.raw); err != nil || !got.Equal(key) {
				t.Fatalf("%s failed: %v", tc.name, err)
			}
		})
	}
}

func TestImportP8PrivateKeyRejectsTextWithoutAKey(t *testing.T) {
	if _, err := importP8PrivateKey("not a key at all"); err == nil {
		t.Fatal("expected error")
	}
	if err := CheckPrivateKeyP8("not a key at all"); err == nil {
		t.Fatal("expected CheckPrivateKeyP8 error")
	}
}
