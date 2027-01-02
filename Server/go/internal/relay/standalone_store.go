package relay

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/base64"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// No shared tables, migrations, pruning, or implicit ownership on first contact.
const privateSchema = `
CREATE TABLE standalone (version INTEGER PRIMARY KEY CHECK(version=1), instance TEXT, origin TEXT, pin TEXT);
CREATE TABLE invitations (digest TEXT PRIMARY KEY, expires INTEGER NOT NULL);
CREATE TABLE bindings (id TEXT PRIMARY KEY, route TEXT UNIQUE NOT NULL, digest TEXT NOT NULL,
  expires INTEGER NOT NULL, revoked INTEGER NOT NULL DEFAULT 0);`

const StandaloneVersion = "standalone-v1"

// PrivateIdentity is fixed at first boot. Only the host limit can change in place.
type PrivateIdentity struct {
	InstanceID   string `json:"instanceId"`
	PublicOrigin string `json:"publicOrigin"`
	Pin          string `json:"pin,omitempty"`
}

func openPrivateDB(path string, identity PrivateIdentity, fresh bool) (*sql.DB, error) {
	if fresh {
		f, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_EXCL, 0600)
		if err != nil {
			return nil, err
		}
		if err := f.Close(); err != nil {
			return nil, err
		}
	}
	path = filepath.ToSlash(path)
	if !strings.HasPrefix(path, "/") {
		path = "/" + path
	}
	u := url.URL{Scheme: "file", Path: path, RawQuery: "mode=rw&_pragma=busy_timeout(5000)&_pragma=synchronous(FULL)"}
	db, err := sql.Open("sqlite", u.String())
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	fail := func(e error) (*sql.DB, error) { _ = db.Close(); return nil, e }
	if fresh {
		if _, err = db.Exec(privateSchema); err != nil {
			return fail(err)
		}
		if _, err = db.Exec("INSERT INTO standalone VALUES (1,?,?,?)", identity.InstanceID, identity.PublicOrigin, identity.Pin); err != nil {
			return fail(err)
		}
	}
	var actual PrivateIdentity
	var check string
	if err := db.QueryRow("SELECT instance,origin,pin FROM standalone WHERE version=1").Scan(&actual.InstanceID, &actual.PublicOrigin, &actual.Pin); err != nil || actual != identity {
		return fail(errors.New("独立中继数据库与本实例身份不符或缺失，请恢复原数据目录"))
	}
	if err := db.QueryRow("PRAGMA quick_check").Scan(&check); err != nil || check != "ok" {
		return fail(errors.New("独立中继数据损坏，请恢复备份"))
	}
	if _, err = db.Exec("SELECT digest,expires FROM invitations LIMIT 0; SELECT id,route,digest,expires,revoked FROM bindings LIMIT 0"); err != nil {
		return fail(err)
	}
	return db, nil
}

func randomURL(n int) (string, error) {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(b), nil
}

// Invitation is only returned to the local administrator, never by ServeHTTP.
type Invitation struct {
	PrivateIdentity
	Relay     string `json:"relay"`
	Invite    string `json:"invite"`
	ExpiresAt int64  `json:"expiresAt"`
}

func (s *Standalone) Invite() (Invitation, error) {
	token, err := randomURL(32)
	if err != nil {
		return Invitation{}, err
	}
	now := s.core.now().Unix()
	expires := now + 600
	if _, err = s.db.Exec("DELETE FROM invitations WHERE expires<=?", now); err != nil {
		return Invitation{}, err
	}
	if _, err = s.db.Exec("INSERT INTO invitations VALUES (?,?)", sha256Hex(token), expires); err != nil {
		return Invitation{}, err
	}
	return Invitation{s.identity, StandaloneVersion, token, expires}, nil
}

func (s *Standalone) CancelInvites() error {
	_, err := s.db.Exec("DELETE FROM invitations")
	return err
}

// Administrative listings deliberately have no secret or verifier field.
type Binding struct {
	ID       string
	Route    string
	Expires  int64
	Attached bool
}

func (s *Standalone) Bindings() ([]Binding, error) {
	rows, err := s.db.Query("SELECT id,route,expires FROM bindings WHERE revoked=0 ORDER BY rowid")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var list []Binding
	for rows.Next() {
		var b Binding
		if err := rows.Scan(&b.ID, &b.Route, &b.Expires); err != nil {
			return nil, err
		}
		inst := s.core.bridge.lookup(b.ID)
		b.Attached = inst != nil && inst.current() != nil
		list = append(list, b)
	}
	return list, rows.Err()
}

var (
	errInvitation = errors.New("invite-invalid")
	errCapacity   = errors.New("capacity")
	errAuth       = errors.New(errorCodeAuthFailed)
	errUnknown    = errors.New(errorCodeUnknownID)
)

// Mutations and attachment are serialized by policy. The DB transaction also
// covers a crash between consuming the invite and installing the binding.
func (s *Standalone) claim(ctx context.Context, id, secret, invite string) (Binding, error) {
	s.policy.Lock()
	defer s.policy.Unlock()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Binding{}, err
	}
	defer tx.Rollback()
	now := s.core.now().Unix()
	b := Binding{ID: id, Expires: now + int64(ClaimTTL/time.Second)}
	var digest string
	var revoked bool
	err = tx.QueryRowContext(ctx, "SELECT route,digest,revoked FROM bindings WHERE id=?", id).Scan(&b.Route, &digest, &revoked)
	switch {
	case err == nil:
		if revoked || !secretMatches(digest, secret) {
			return Binding{}, errAuth
		}
		_, err = tx.ExecContext(ctx, "UPDATE bindings SET expires=? WHERE id=?", b.Expires, id)
	case errors.Is(err, sql.ErrNoRows):
		if invite == "" {
			return Binding{}, errUnknown
		}
		res, errDelete := tx.ExecContext(ctx, "DELETE FROM invitations WHERE digest=? AND expires>?", sha256Hex(invite), now)
		if errDelete != nil {
			return Binding{}, errDelete
		}
		if n, err := res.RowsAffected(); err != nil || n != 1 {
			return Binding{}, errInvitation
		}
		var count int
		if err := tx.QueryRowContext(ctx, "SELECT COUNT(*) FROM bindings WHERE revoked=0").Scan(&count); err != nil {
			return Binding{}, err
		}
		if count >= s.capacity {
			return Binding{}, errCapacity
		}
		b.Route, err = randomURL(16)
		if err != nil {
			return Binding{}, err
		}
		_, err = tx.ExecContext(ctx, "INSERT INTO bindings (id,route,digest,expires) VALUES (?,?,?,?)", id, b.Route, sha256Hex(secret), b.Expires)
	}
	if err != nil {
		return Binding{}, err
	}
	return b, tx.Commit()
}

// Keep tombstones: neither a released host ID nor a route can ever be recycled.
func (s *Standalone) revoke(id string) error {
	result, err := s.db.Exec("UPDATE bindings SET revoked=1, digest='' WHERE id=? AND revoked=0", id)
	if err != nil {
		return err
	}
	if n, err := result.RowsAffected(); err != nil || n != 1 {
		return errUnknown
	}
	s.core.bridge.evict(id, "lease-released")
	return nil
}

func (s *Standalone) Revoke(route string) error {
	s.policy.Lock()
	defer s.policy.Unlock()
	var id string
	if err := s.db.QueryRow("SELECT id FROM bindings WHERE route=? AND revoked=0", route).Scan(&id); err != nil {
		return fmt.Errorf("找不到有效路由：%w", err)
	}
	return s.revoke(id)
}

func (s *Standalone) release(id, secret string) error {
	s.policy.Lock()
	defer s.policy.Unlock()
	var digest string
	if err := s.db.QueryRow("SELECT digest FROM bindings WHERE id=? AND revoked=0", id).Scan(&digest); err != nil || !secretMatches(digest, secret) {
		return errAuth
	}
	return s.revoke(id)
}
