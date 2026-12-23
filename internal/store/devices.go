package store

import (
	"bytes"
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"math"
	"slices"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
)

// Each certificate is stored once. A parent ban prevents further issuance by
// that parent, but does not invalidate children already enrolled before the ban.
func status(ctx context.Context, tx *sql.Tx, id string, device []byte) (identity.DeviceStatus, error) {
	var d identity.DeviceStatus
	a, err := hex.DecodeString(id)
	if err != nil || len(a) != 32 || len(device) != 32 {
		return d, ErrInvalid
	}
	d.Account = [32]byte(a)
	d.Device = [32]byte(device)
	err = tx.QueryRowContext(ctx, `SELECT m.root,m.revision,NOT m.enabled,r.device IS NOT NULL,r.statement
 FROM members m LEFT JOIN revocations r ON r.member_id=m.id AND r.device=? WHERE m.id=? AND m.active`, device, id).
		Scan(&d.Root, &d.Revision, &d.AccountBanned, &d.DeviceRevoked, &d.Revocation)
	if err != nil {
		return d, missing(err)
	}
	for next := device; next != nil; {
		if len(d.Chain) >= identity.MaxChain {
			return d, ErrInvalid
		}
		var cert []byte
		if err = tx.QueryRowContext(ctx, "SELECT cert,parent FROM devices WHERE member_id=? AND id=?", id, next).Scan(&cert, &next); err != nil {
			return d, missing(err)
		}
		d.Chain = append(d.Chain, cert)
	}
	slices.Reverse(d.Chain)
	return d, nil
}

func (s *Store) Status(ctx context.Context, login, id string, device []byte) (identity.DeviceStatus, error) {
	var zero identity.DeviceStatus
	// Read both certificate chains and the revision from one WAL snapshot
	// without holding the writer lock while resolving the signer.
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return zero, err
	}
	defer tx.Rollback()
	if _, err = current(ctx, tx, login); err != nil {
		return zero, err
	}
	d, err := status(ctx, tx, id, device)
	if err != nil || d.Revocation == nil {
		return d, err
	}
	// The issuer may be a child or sibling of the target and may itself
	// have been revoked later. Resolve the historical certificate exactly.
	fp, err := identity.RevocationSigner(d.Revocation)
	if err != nil {
		return zero, err
	}
	rows, err := tx.QueryContext(ctx, "SELECT id,cert FROM devices WHERE member_id=?", id)
	if err != nil {
		return zero, err
	}
	defer rows.Close()
	for rows.Next() {
		var signer, cert []byte
		if err = rows.Scan(&signer, &cert); err != nil {
			return zero, err
		}
		if !bytes.Equal(identity.Hash(cert), fp) {
			continue
		}
		if err = rows.Close(); err != nil {
			return zero, err
		}
		issuer, err := status(ctx, tx, id, signer)
		if err != nil {
			return zero, err
		}
		d.SignerChain = issuer.Chain
		return d, nil
	}
	if err = rows.Err(); err != nil {
		return zero, err
	}
	return zero, identity.ErrInvalid
}

type StatusAccount struct {
	Account []byte   `cbor:"account"`
	Root    []byte   `cbor:"root"`
	Devices [][]byte `cbor:"devices"`
}

const (
	MaxDirectoryAccounts = 2048
	MaxDirectoryDevices  = 8192
)

var ErrDirectoryLimit = errors.New("authorization directory limit exceeded")

// StatusTargets is the same for every authenticated member. Keep banned
// accounts and devices in scope so clients can verify their signed denials.
// Finish the entire read here, before the HTTP layer can block on a peer.
func (s *Store) StatusTargets(ctx context.Context, login string) ([]StatusAccount, error) {
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	m, err := current(ctx, tx, login)
	if err != nil {
		return nil, err
	}
	// An active account with no device must fail the snapshot, not disappear.
	rows, err := tx.QueryContext(ctx, `SELECT unhex(m.id),m.root,d.id FROM members m
 LEFT JOIN devices d ON d.member_id=m.id WHERE m.active ORDER BY m.id,d.id LIMIT ?`, MaxDirectoryDevices+1)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []StatusAccount
	var last *StatusAccount
	foundSelf := false
	devices := 0
	for rows.Next() {
		if devices == MaxDirectoryDevices {
			return nil, ErrDirectoryLimit
		}
		var account, root, device []byte
		if err := rows.Scan(&account, &root, &device); err != nil {
			return nil, err
		}
		if len(account) != 32 || len(root) != 2592 || len(device) != 32 {
			return nil, ErrInvalid
		}
		if last == nil || !bytes.Equal(last.Account, account) {
			if len(out) == MaxDirectoryAccounts {
				return nil, ErrDirectoryLimit
			}
			if last != nil && bytes.Compare(last.Account, account) >= 0 {
				return nil, ErrInvalid
			}
			out = append(out, StatusAccount{Account: account, Root: root})
			last = &out[len(out)-1]
		} else if !bytes.Equal(last.Root, root) || bytes.Compare(last.Devices[len(last.Devices)-1], device) >= 0 {
			return nil, ErrInvalid
		}
		// devices.id is globally UNIQUE, including across accounts.
		if bytes.Equal(device, m.Device) && hex.EncodeToString(account) == m.ID {
			foundSelf = true
		}
		last.Devices = append(last.Devices, device)
		devices++
	}
	if err = rows.Err(); err != nil {
		return nil, err
	}
	if !foundSelf {
		return nil, ErrDenied
	}
	return out, nil
}

const PairingLifetime = 5 * time.Minute

// The clients derive a one-use box key during SAS. Enrollment commits
// independently of delivery of the sealed sync key.
func (s *Store) Pair(ctx context.Context, site identity.Site, login string, cert, box []byte) ([]byte, error) {
	if len(box) != 12+32+16 {
		return nil, ErrInvalid
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	m, err := current(ctx, tx, login)
	if err != nil {
		return nil, err
	}
	parent, err := status(ctx, tx, m.ID, m.Device)
	if err != nil {
		return nil, err
	}
	child, err := site.VerifyChain(parent.Account, parent.Root, append(parent.Chain, cert))
	if err != nil {
		return nil, err
	}
	claim := make([]byte, 32)
	rand.Read(claim)
	digest := identity.Hash(claim)
	if err = enroll(ctx, tx, child, parent.Root, cert, m.Device, box, digest); err != nil {
		return nil, err
	}
	if err = changed(tx.ExecContext(ctx, "UPDATE members SET revision=revision+1 WHERE id=?", m.ID)); err != nil {
		return nil, err
	}
	// Publish before releasing the SQLite writer lock. Even an uncertain
	// commit leaves a cleanup deadline for exactly this delivery.
	s.pairUntil.Store([48]byte(digest), time.Now().Add(PairingLifetime))
	return claim, tx.Commit()
}

type Pairing struct {
	Account []byte   `cbor:"account"`
	Root    []byte   `cbor:"root"`
	Chain   [][]byte `cbor:"chain"`
	Box     []byte   `cbor:"box"`
}

func (s *Store) Pickup(ctx context.Context, claim []byte) (Pairing, error) {
	var p Pairing
	if len(claim) != 32 {
		return p, ErrInvalid
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return p, err
	}
	defer tx.Rollback()
	var id string
	var device []byte
	digest := identity.Hash(claim)
	until, ok := s.pairUntil.Load([48]byte(digest))
	if !ok || !time.Now().Before(until.(time.Time)) {
		return Pairing{}, ErrNotFound
	}
	if err = tx.QueryRowContext(ctx, "SELECT member_id,id,pair_box FROM devices WHERE claim=?", digest).Scan(&id, &device, &p.Box); err != nil {
		return Pairing{}, missing(err)
	}
	d, err := status(ctx, tx, id, device)
	if err != nil {
		return Pairing{}, err
	}
	if d.AccountBanned || d.DeviceRevoked {
		return Pairing{}, ErrDenied
	}
	p.Account = d.Account[:]
	p.Root = d.Root
	p.Chain = d.Chain
	return p, nil
}

func (s *Store) Revoke(ctx context.Context, site identity.Site, login string, target, wire []byte) error {
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	m, err := current(ctx, tx, login)
	if err != nil {
		return err
	}
	if bytes.Equal(m.Device, target) {
		return ErrDenied
	}
	signer, err := status(ctx, tx, m.ID, m.Device)
	if err != nil {
		return err
	}
	victim, err := status(ctx, tx, m.ID, target)
	if err != nil {
		return err
	}
	from, err := site.VerifyChain(signer.Account, signer.Root, signer.Chain)
	if err != nil {
		return err
	}
	to, err := site.VerifyChain(victim.Account, victim.Root, victim.Chain)
	if err != nil {
		return err
	}
	if err = from.VerifyRevocation(to, wire); err != nil {
		return err
	}
	return s.ban(ctx, tx, m.ID, target, wire)
}

func (s *Store) Ban(ctx context.Context, login, id string, device []byte) error {
	if device != nil && len(device) != 32 {
		return ErrInvalid
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err = requireAdminSession(ctx, tx, login); err != nil {
		return err
	}
	return s.ban(ctx, tx, id, device, nil)
}

var ErrLastAdmin = fmt.Errorf("last usable administrator: %w", ErrDenied)

func (s *Store) ban(ctx context.Context, tx *sql.Tx, id string, device, statement []byte) error {
	if device != nil {
		// An administrator can ban an approved first device even before
		// the owner has confirmed the backup and activated the account.
		var exists bool
		if err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM devices WHERE member_id=? AND id=?)", id, device).Scan(&exists); err != nil {
			return err
		}
		if !exists {
			return ErrNotFound
		}
	}
	var revision int64
	err := tx.QueryRowContext(ctx, `UPDATE members SET revision=revision+1,
 enabled=CASE WHEN ?1 IS NULL THEN 0 ELSE enabled END,
 login_id=CASE WHEN ?1 IS NULL OR login_device=?1 THEN '' ELSE login_id END,
 login_device=CASE WHEN ?1 IS NULL OR login_device=?1 THEN NULL ELSE login_device END
 WHERE id=?2 AND enabled RETURNING revision`, device, id).Scan(&revision)
	if err != nil {
		return missing(err)
	}
	if _, err = tx.ExecContext(ctx, "INSERT INTO revocations VALUES(?,?,?,?)", id, device, revision, statement); err != nil {
		return conflict(err)
	}
	// Inspect the resulting state while holding the same SQLite writer lock.
	// A denied ban rolls back the revision, login, entry and cleanup changes.
	if err = requireUsableAdmin(ctx, tx); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, "UPDATE devices SET claim=NULL,pair_box=NULL WHERE member_id=? AND (? IS NULL OR id=?)", id, device, device); err != nil {
		return err
	}
	return s.commitChange(tx, "member/"+id)
}

func requireUsableAdmin(ctx context.Context, tx *sql.Tx) error {
	var usableAdmin bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS(
		SELECT 1 FROM members m JOIN devices d ON d.member_id=m.id
		WHERE m.enabled=1 AND m.active=1 AND m.is_admin=1
		AND NOT EXISTS (SELECT 1 FROM revocations r WHERE r.member_id=m.id
			AND (r.device IS NULL OR r.device=d.id)))`).Scan(&usableAdmin)
	if err != nil {
		return err
	}
	if !usableAdmin {
		return ErrLastAdmin
	}
	return nil
}

type DeviceInfo struct {
	Account     []byte `cbor:"account"`
	Name        string `cbor:"name"`
	Device      []byte `cbor:"device"`
	Fingerprint []byte `cbor:"fingerprint"`
	Banned      bool   `cbor:"banned"`
	Revoked     bool   `cbor:"revoked"`
}

func (s *Store) Devices(ctx context.Context, login string, all bool) ([]DeviceInfo, error) {
	m, err := s.Current(ctx, login)
	if err != nil {
		return nil, err
	}
	if all && !m.IsAdmin {
		return nil, ErrDenied
	}
	rows, err := s.db.QueryContext(ctx, `SELECT unhex(m.id),m.display_name,d.id,d.cert,NOT m.enabled,r.device IS NOT NULL
 FROM members m JOIN devices d ON d.member_id=m.id LEFT JOIN revocations r ON r.device=d.id
 WHERE (? OR m.id=?) ORDER BY m.id,d.id`, all, m.ID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []DeviceInfo{}
	for rows.Next() {
		var v DeviceInfo
		var cert []byte
		if err = rows.Scan(&v.Account, &v.Name, &v.Device, &cert, &v.Banned, &v.Revoked); err != nil {
			return nil, err
		}
		v.Fingerprint = identity.Hash(cert)
		out = append(out, v)
	}
	return out, rows.Err()
}

type Sync struct {
	Version int64  `cbor:"version"`
	Sealed  []byte `cbor:"sealed"`
}

// Only the client can authenticate the GCM tag. The server enforces framing,
// ownership, and the exact previous version under the SQLite writer lock.
func (s *Store) Sync(ctx context.Context, login string, update *Sync) (Sync, error) {
	var v Sync
	// Both reads use one snapshot. Only a versioned update needs the writer.
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: update == nil})
	if err != nil {
		return v, err
	}
	defer tx.Rollback()
	m, err := current(ctx, tx, login)
	if err != nil {
		return v, err
	}
	err = tx.QueryRowContext(ctx, "SELECT version,sealed FROM account_sync WHERE member_id=?", m.ID).Scan(&v.Version, &v.Sealed)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return v, err
	}
	if update == nil {
		return v, nil
	}
	if len(update.Sealed) < 28 || len(update.Sealed) > 256<<10 || update.Version < 0 || update.Version == math.MaxInt64 {
		return Sync{}, ErrInvalid
	}
	if v.Version != update.Version {
		return Sync{}, ErrConflict
	}
	v.Version++
	v.Sealed = update.Sealed
	_, err = tx.ExecContext(ctx, `INSERT INTO account_sync VALUES(?,?,?) ON CONFLICT(member_id)
 DO UPDATE SET version=excluded.version,sealed=excluded.sealed`, m.ID, v.Version, v.Sealed)
	if err != nil {
		return Sync{}, err
	}
	return v, tx.Commit()
}
