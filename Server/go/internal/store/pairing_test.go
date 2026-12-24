package store

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

const testMigrationsDir = "../../../migrations"

func openTestStore(t *testing.T) *Store {
	t.Helper()
	st, err := Open(filepath.Join(t.TempDir(), "account.db"))
	if err != nil {
		t.Fatalf("open: %v", err)
	}
	t.Cleanup(func() { _ = st.Close() })
	return st
}

func applyMigration(t *testing.T, st *Store, name string) {
	t.Helper()
	body, err := os.ReadFile(filepath.Join(testMigrationsDir, name))
	if err != nil {
		t.Fatalf("read %s: %v", name, err)
	}
	if _, err := st.DB().Exec(string(body)); err != nil {
		t.Fatalf("exec %s: %v", name, err)
	}
}

func TestMultiHostVaultMigrationCarriesLegacyRows(t *testing.T) {
	ctx := context.Background()
	st := openTestStore(t)
	applyMigration(t, st, "0001_account_schema.sql")
	for _, row := range []struct{ uid, ct string }{{"user-a", "ct-a"}, {"user-b", "ct-b"}} {
		_, _ = st.DB().Exec("INSERT INTO pairing_vaults (user_id, ciphertext, nonce, key_id, updated_at) VALUES (?, ?, 'nonce', 'abcdef01', 1766000123)", row.uid, row.ct)
	}
	applyMigration(t, st, "0006_multi_host_vault.sql")

	v, found, err := st.LoadPairingVault(ctx, "user-a", LegacyHostID)
	if err != nil || !found || v.Ciphertext != "ct-a" || v.Nonce != "nonce" || v.KeyID != "abcdef01" || v.UpdatedAt != 1766000123 {
		t.Fatalf("legacy row mismatch: %+v %v %v", v, found, err)
	}
	if _, found, _ := st.LoadPairingVault(ctx, "user-b", LegacyHostID); !found {
		t.Fatal("user-b missing")
	}
	if err := st.SavePairingVault(ctx, "user-a", "host-b", "ct-a-host-b", "nonce", "abcdef02"); err != nil {
		t.Fatalf("save 2nd host: %v", err)
	}
	vaults, err := st.ListPairingVaults(ctx, "user-a")
	if err != nil || len(vaults) != 2 || vaults[0].HostID != "host-b" || vaults[1].HostID != LegacyHostID {
		t.Fatalf("bad list: %+v %v", vaults, err)
	}
}

func TestMultiHostVaultTableShape(t *testing.T) {
	st := openTestStore(t)
	if _, err := Migrate(context.Background(), st.DB(), testMigrationsDir); err != nil {
		t.Fatalf("migrate: %v", err)
	}
	rows, err := st.DB().Query(`SELECT name, "notnull", coalesce(dflt_value, ''), pk FROM pragma_table_info('pairing_vaults') ORDER BY cid`)
	if err != nil {
		t.Fatalf("pragma: %v", err)
	}
	defer rows.Close()
	var cols []string
	for rows.Next() {
		var name, def string
		var nn, pk int
		_ = rows.Scan(&name, &nn, &def, &pk)
		cols = append(cols, fmt.Sprintf("%s:notnull=%d:default=%q:pk=%d", name, nn, def, pk))
	}
	want := []string{
		`user_id:notnull=1:default="":pk=1`, `host_id:notnull=1:default="":pk=2`,
		`ciphertext:notnull=1:default="":pk=0`, `nonce:notnull=1:default="":pk=0`,
		`key_id:notnull=1:default="":pk=0`, `updated_at:notnull=1:default="":pk=0`,
	}
	if strings.Join(cols, ",") != strings.Join(want, ",") {
		t.Fatalf("shape mismatch:\ngot  %v\nwant %v", cols, want)
	}
}

func TestSavePairingVaultIsPerHostWithLimit(t *testing.T) {
	ctx := context.Background()
	st := openTestStore(t)
	_, _ = Migrate(ctx, st.DB(), testMigrationsDir)
	if vaults, err := st.ListPairingVaults(ctx, "user-none"); err != nil || vaults == nil {
		t.Fatalf("empty must be non-nil slice: %v %v", vaults, err)
	}
	for i := 0; i < PairingVaultHostLimit; i++ {
		id := fmt.Sprintf("host-%02d", i)
		if err := st.SavePairingVault(ctx, "user-a", id, "ct-"+id, "nonce", "abcdef01"); err != nil {
			t.Fatalf("save %d: %v", i, err)
		}
	}
	if err := st.SavePairingVault(ctx, "user-a", "host-16", "ct", "nonce", "abcdef01"); !errors.Is(err, ErrPairingVaultHostLimit) {
		t.Fatalf("want ErrPairingVaultHostLimit, got %v", err)
	}
	if err := st.SavePairingVault(ctx, "user-a", "host-00", "ct-again", "nonce", "abcdef01"); err != nil {
		t.Fatalf("overwrite when full: %v", err)
	}
	if v, ok, err := st.LoadPairingVault(ctx, "user-a", "host-00"); err != nil || !ok || v.Ciphertext != "ct-again" {
		t.Fatalf("overwrite not applied: %+v", v)
	}
	if err := st.SavePairingVault(ctx, "user-b", "host-00", "ct-other", "nonce", "abcdef01"); err != nil {
		t.Fatalf("other user blocked: %v", err)
	}
	if err := st.DeletePairingVault(ctx, "user-a", "host-01"); err != nil {
		t.Fatalf("del 1: %v", err)
	}
	if err := st.DeletePairingVault(ctx, "user-a", "host-01"); err != nil {
		t.Fatalf("del 2: %v", err)
	}
	if err := st.SavePairingVault(ctx, "user-a", "host-16", "ct-host-16", "nonce", "abcdef01"); err != nil {
		t.Fatalf("save after del: %v", err)
	}
	if vaults, err := st.ListPairingVaults(ctx, "user-a"); err != nil || len(vaults) != PairingVaultHostLimit {
		t.Fatalf("count=%d err=%v", len(vaults), err)
	}
}

func TestMigrateTwiceKeepsMultiHostRows(t *testing.T) {
	ctx := context.Background()
	st := openTestStore(t)
	first, err := Migrate(ctx, st.DB(), testMigrationsDir)
	if err != nil || !strings.Contains(strings.Join(first, ","), "0006_multi_host_vault.sql") {
		t.Fatalf("first migrate: %v %v", first, err)
	}
	_ = st.SavePairingVault(ctx, "user-a", "host-a", "ct-a", "nonce", "abcdef01")
	if second, err := Migrate(ctx, st.DB(), testMigrationsDir); err != nil || len(second) != 0 {
		t.Fatalf("second migrate: %v %v", second, err)
	}
	if vaults, err := st.ListPairingVaults(ctx, "user-a"); err != nil || len(vaults) != 1 || vaults[0].HostID != "host-a" || vaults[0].Ciphertext != "ct-a" {
		t.Fatalf("rows mutated: %+v %v", vaults, err)
	}
}
