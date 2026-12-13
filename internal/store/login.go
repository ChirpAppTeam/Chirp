package store

import (
	"bytes"
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
)

// login_id is generated inside the server for one TLS connection. It is never
// sent as a credential. Every protected operation resolves the current owner.
func current(ctx context.Context, q rowReader, login string) (Member, error) {
	var m Member
	err := q.QueryRowContext(ctx, `SELECT id,login_device,display_name,is_admin FROM members
 WHERE login_id=? AND login_id<>'' AND enabled AND active AND NOT EXISTS
 (SELECT 1 FROM revocations WHERE member_id=members.id AND (device IS NULL OR device=members.login_device))`, login).Scan(&m.ID, &m.Device, &m.DisplayName, &m.IsAdmin)
	if errors.Is(err, sql.ErrNoRows) {
		return m, ErrDenied
	}
	m.LoginID = login
	return m, err
}

func (s *Store) Current(ctx context.Context, login string) (Member, error) {
	return current(ctx, s.db, login)
}

func requireAdminSession(ctx context.Context, q rowReader, login string) error {
	m, err := current(ctx, q, login)
	if err != nil {
		return err
	}
	if !m.IsAdmin {
		return ErrDenied
	}
	return nil
}

type LoginProof struct {
	account    string
	device     []byte
	expected   []byte
	activation bool
	generation int64
	until      time.Time
}

func (p *LoginProof) Clear() { clear(p.expected); p.expected = nil }

type loginContinuity struct {
	device, marker, login string
}

// Only a verified device can learn that the server has forgotten its login.
var ErrLoginExpired = fmt.Errorf("login expired: %w", ErrDenied)

// A normal login may replace another device. Automatic recovery must either
// match the previous login or, after local unlock, find the account unclaimed.
type LoginCondition struct {
	Previous   []byte `cbor:"previous,omitempty"`
	OnlyIfIdle bool   `cbor:"only_if_idle,omitempty"`
}

// Check under the same writer lock as the login update. Even a disconnected
// login matters if it arrived while the user was unlocking another device.
func (s *Store) checkLoginCondition(ctx context.Context, tx *sql.Tx, account string, device []byte, condition LoginCondition) error {
	if condition.Previous == nil && !condition.OnlyIfIdle {
		return nil
	}
	var current string
	if err := tx.QueryRowContext(ctx, "SELECT login_id FROM members WHERE id=?", account).Scan(&current); err != nil {
		return err
	}
	value, ok := s.logins.Load(account)
	if condition.OnlyIfIdle {
		if condition.Previous != nil || ok || current != "" {
			return ErrDenied
		}
		return nil
	}
	if len(condition.Previous) != 32 {
		return ErrDenied
	}
	if !ok {
		if current != "" {
			return ErrDenied
		}
		return ErrLoginExpired
	}
	last := value.(loginContinuity)
	if last.device != string(device) || last.marker != string(condition.Previous) || (current != "" && current != last.login) {
		return ErrDenied
	}
	return nil
}

func (s *Store) Challenge(ctx context.Context, instance Instance, account, device, binding []byte, activate bool) ([]byte, *LoginProof, error) {
	if len(account) != 32 || len(device) != 32 {
		return nil, nil, ErrInvalid
	}
	id := hex.EncodeToString(account)
	var key []byte
	err := s.db.QueryRowContext(ctx, `SELECT d.login_key FROM devices d JOIN members m ON m.id=d.member_id
 WHERE m.id=? AND d.id=? AND m.enabled AND m.active=? AND NOT EXISTS
 (SELECT 1 FROM revocations WHERE member_id=m.id AND (device IS NULL OR device=d.id))`, id, device, !activate).Scan(&key)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil, ErrDenied
	}
	if err != nil {
		return nil, nil, err
	}
	ct, expected, err := instance.Site.LoginChallenge([32]byte(account), [32]byte(device), key, binding)
	if err != nil {
		return nil, nil, err
	}
	return ct, &LoginProof{account: id, device: bytes.Clone(device), expected: expected, activation: activate, generation: instance.Generation, until: time.Now().Add(time.Minute)}, nil
}

// The tunnel hands off exclusive ownership of the single-use proof.
// Recheck eligibility in the transaction so a revocation committed
// during the round trip always wins.
func (s *Store) Finish(ctx context.Context, login string, p *LoginProof, mac []byte, backupConfirmed bool) error {
	if backupConfirmed {
		return s.finish(ctx, login, p, mac, true, LoginCondition{}, nil)
	}
	_, err := s.FinishLogin(ctx, login, p, mac, LoginCondition{})
	return err
}

// A reconnect still proves the device key against the new TLS exporter.
// Keep the same marker through retries (including a lost successful reply).
// An explicit login replaces it, even if that login has since disconnected.
func (s *Store) FinishLogin(ctx context.Context, login string, p *LoginProof, mac []byte, condition LoginCondition) ([]byte, error) {
	marker := condition.Previous
	if marker == nil {
		marker = make([]byte, 32)
		rand.Read(marker)
	}
	if err := s.finish(ctx, login, p, mac, false, condition, marker); err != nil {
		return nil, err
	}
	return marker, nil
}

func (s *Store) finish(ctx context.Context, login string, p *LoginProof, mac []byte, backupConfirmed bool, condition LoginCondition, marker []byte) error {
	if p == nil {
		return ErrDenied
	}
	defer p.Clear()
	if login == "" || p.activation != backupConfirmed || identity.VerifyLogin(p.expected, mac) != nil {
		return ErrDenied
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var allowed bool
	err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM members m JOIN devices d ON m.id=d.member_id
 WHERE m.id=? AND m.enabled AND m.active=? AND d.id=? AND NOT EXISTS
 (SELECT 1 FROM revocations WHERE member_id=m.id AND (device IS NULL OR device=d.id))
 AND NOT EXISTS(SELECT 1 FROM members WHERE login_id=?) AND EXISTS(SELECT 1 FROM instance WHERE generation=?))`, p.account, !p.activation, p.device, login, p.generation).Scan(&allowed)
	if err != nil {
		return err
	}
	if !allowed || !time.Now().Before(p.until) {
		return ErrDenied
	}
	if err := s.checkLoginCondition(ctx, tx, p.account, p.device, condition); err != nil {
		return err
	}
	if p.activation {
		err = changed(tx.ExecContext(ctx, "UPDATE members SET active=1 WHERE id=?", p.account))
	} else {
		err = changed(tx.ExecContext(ctx, "UPDATE members SET login_id=?,login_device=? WHERE id=?", login, p.device, p.account))
	}
	if err != nil {
		return err
	}
	if !p.activation {
		// Login proves possession of the login key. The Apple client saves
		// the complete identity first and no longer needs delivery on login.
		if _, err = tx.ExecContext(ctx, "UPDATE devices SET claim=NULL,pair_box=NULL WHERE member_id=? AND id=? AND claim IS NOT NULL", p.account, p.device); err != nil {
			return err
		}
		// Publish under the SQLite writer lock, before the next login can
		// start. A failed commit can only force an explicit login.
		s.logins.Store(p.account, loginContinuity{string(p.device), string(marker), login})
	}
	return s.commitChange(tx, "member/"+p.account)
}

func (s *Store) Disconnect(ctx context.Context, login string) error {
	return s.disconnect(ctx, login, false)
}

func (s *Store) Logout(ctx context.Context, login string) error {
	return s.disconnect(ctx, login, true)
}

func (s *Store) disconnect(ctx context.Context, login string, logout bool) error {
	if login == "" {
		return ErrDenied
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var id string
	err = tx.QueryRowContext(ctx, "UPDATE members SET login_id='',login_device=NULL WHERE login_id=? RETURNING id", login).Scan(&id)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	if logout {
		s.logins.Delete(id)
	}
	return s.commitChange(tx, "member/"+id)
}
