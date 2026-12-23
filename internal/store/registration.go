package store

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"errors"
	"strings"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"modernc.org/sqlite"
	sqlite3 "modernc.org/sqlite/lib"
)

var (
	ErrDenied   = errors.New("access denied")
	ErrConflict = errors.New("state changed or key already registered")
	ErrInvalid  = errors.New("invalid request")
)

func randomID(prefix string, n int) string {
	b := make([]byte, n)
	rand.Read(b)
	return prefix + hex.EncodeToString(b)
}

func conflict(err error) error {
	if e, ok := errors.AsType[*sqlite.Error](err); ok && (e.Code() == sqlite3.SQLITE_CONSTRAINT_UNIQUE || e.Code() == sqlite3.SQLITE_CONSTRAINT_PRIMARYKEY) {
		return ErrConflict
	}
	return err
}

// Application.ID is generated and persisted by the submitting device before
// the first send. A retry must carry the same ID and the same application.
type Application struct {
	ID      string `cbor:"request"`
	Account []byte `cbor:"account"`
	Root    []byte `cbor:"root"`
	Cert    []byte `cbor:"cert"`
	Name    string `cbor:"name,omitempty"`
}

type Request struct {
	ID          string `cbor:"request"`
	Kind        string `cbor:"kind"`
	Account     []byte `cbor:"account"`
	Name        string `cbor:"name"`
	Fingerprint string `cbor:"fingerprint"`
	State       string `cbor:"state"`
}

func (s *Store) Request(ctx context.Context, id string) (Request, error) {
	return request(ctx, s.db, id)
}

func request(ctx context.Context, q rowReader, id string) (Request, error) {
	var r Request
	var cert []byte
	err := q.QueryRowContext(ctx, "SELECT id,kind,unhex(member_id),name,cert,state FROM requests WHERE id=?", id).Scan(&r.ID, &r.Kind, &r.Account, &r.Name, &cert, &r.State)
	r.Fingerprint = hex.EncodeToString(identity.Hash(cert))
	return r, missing(err)
}

func (s *Store) Apply(ctx context.Context, site identity.Site, kind string, a Application) (Request, error) {
	var zero Request
	name := strings.TrimSpace(a.Name)
	if !validHex(a.ID, 32) || len(a.Account) != 32 {
		return zero, ErrInvalid
	}
	switch kind {
	case "register":
		if _, err := parseNickname(name); err != nil {
			return zero, err
		}
	case "recover":
		if name != "" {
			return zero, ErrInvalid
		}
	default:
		return zero, ErrInvalid
	}
	dev, err := site.VerifyChain([32]byte(a.Account), a.Root, [][]byte{a.Cert})
	if err != nil {
		return zero, err
	}
	id := hex.EncodeToString(a.Account)
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return zero, err
	}
	defer tx.Rollback()
	// Check a retry before admission rules: registration may have closed or
	// approval may already have enrolled the device. Recovery names are a
	// server-side snapshot, never part of the submitted form.
	var same bool
	err = tx.QueryRowContext(ctx, `SELECT kind=? AND member_id=? AND root=? AND cert=? AND (kind='recover' OR name=?)
		FROM requests WHERE id=?`, kind, id, a.Root, a.Cert, name, a.ID).Scan(&same)
	if err == nil {
		if !same {
			return zero, ErrConflict
		}
		return request(ctx, tx, a.ID)
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return zero, err
	}
	// Only certificates signed by a pre-provisioned demo account root
	// qualify. Never use an invite, nickname or client flag as authority.
	demoRecovery := kind == "recover" && s.demo.allows(site, a.Root)
	switch kind {
	case "register":
		if err := rejectRetired(ctx, tx, dev, a.Root); err != nil {
			return zero, err
		}
		var allowed bool
		if err = tx.QueryRowContext(ctx, "SELECT closed=0 AND NOT EXISTS(SELECT 1 FROM members WHERE id=? OR root=?) FROM registration_settings WHERE id=1", id, a.Root).Scan(&allowed); err != nil {
			return zero, err
		}
		if !allowed {
			return zero, ErrDenied
		}
	case "recover":
		if demoRecovery {
			// The first device and activation must commit together. The
			// authorization directory rejects active accounts without devices.
			if _, err = tx.ExecContext(ctx, `UPDATE members SET active=1
				WHERE id=? AND root=? AND enabled AND NOT active
				AND NOT EXISTS(SELECT 1 FROM devices WHERE member_id=members.id)`, id, a.Root); err != nil {
				return zero, err
			}
		}
		if err = tx.QueryRowContext(ctx, "SELECT display_name FROM members WHERE id=? AND root=? AND enabled AND active", id, a.Root).Scan(&name); err != nil {
			return zero, missing(err)
		}
	}
	var exists bool
	if err = tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM devices WHERE id=?)", dev.ID[:]).Scan(&exists); err != nil {
		return zero, err
	}
	if exists {
		return zero, ErrConflict
	}
	if _, err = tx.ExecContext(ctx, "INSERT INTO requests(id,kind,member_id,name,root,cert) VALUES(?,?,?,?,?,?)", a.ID, kind, id, name, a.Root, a.Cert); err != nil {
		return zero, conflict(err)
	}
	r, err := request(ctx, tx, a.ID)
	if err != nil {
		return zero, err
	}
	if demoRecovery {
		if err = decideRequest(ctx, tx, site, r, true, false); err != nil {
			return zero, err
		}
		r.State = "approved"
	}
	return r, tx.Commit()
}

// A deleted identity cannot be re-enrolled under another nickname, nor can
// old key material be recycled for another account or device.
func rejectRetired(ctx context.Context, tx *sql.Tx, d identity.Device, root []byte) error {
	var retired bool
	err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM retired_identifiers WHERE digest IN (?,?,?,?,?,?))",
		identity.Hash(d.Account[:]), identity.Hash(root), identity.Hash(d.ID[:]),
		identity.Hash(d.Keys.Sig), identity.Hash(d.Keys.Login), identity.Hash(d.Keys.Peer)).Scan(&retired)
	if err != nil {
		return err
	}
	if retired {
		return ErrDenied
	}
	return nil
}

func enroll(ctx context.Context, tx *sql.Tx, d identity.Device, root, cert, parent, box, claim []byte) error {
	if err := rejectRetired(ctx, tx, d, root); err != nil {
		return err
	}
	id := hex.EncodeToString(d.Account[:])
	for _, k := range [][]byte{d.Keys.Sig, d.Keys.Login, d.Keys.Peer} {
		if _, err := tx.ExecContext(ctx, "INSERT INTO registered_keys VALUES(?,?)", k, id); err != nil {
			return conflict(err)
		}
	}
	_, err := tx.ExecContext(ctx, "INSERT INTO devices(member_id,id,cert,parent,login_key,pair_box,claim) VALUES(?,?,?,?,?,?,?)", id, d.ID[:], cert, parent, d.Keys.Login, box, claim)
	return conflict(err)
}

func (s *Store) Bootstrap(ctx context.Context, site identity.Site, id, fingerprint string) error {
	return s.decide(ctx, site, "", id, fingerprint, true, true)
}

func (s *Store) Decide(ctx context.Context, site identity.Site, login, id, fingerprint string, approve bool) error {
	return s.decide(ctx, site, login, id, fingerprint, approve, false)
}

func (s *Store) decide(ctx context.Context, site identity.Site, login, id, fingerprint string, approve, bootstrap bool) error {
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if !bootstrap {
		if err = requireAdminSession(ctx, tx, login); err != nil {
			return err
		}
	}
	r, err := request(ctx, tx, id)
	if err != nil {
		return err
	}
	if r.State != "pending" || fingerprint != r.Fingerprint {
		return ErrConflict
	}
	if err = decideRequest(ctx, tx, site, r, approve, bootstrap); err != nil {
		return err
	}
	return tx.Commit()
}

func decideRequest(ctx context.Context, tx *sql.Tx, site identity.Site, r Request, approve, bootstrap bool) error {
	var err error
	if bootstrap {
		if r.Kind != "register" {
			return ErrDenied
		}
		if err = changed(tx.ExecContext(ctx, "UPDATE registration_settings SET admin_bootstrapped=1 WHERE id=1 AND admin_bootstrapped=0")); err != nil {
			return err
		}
	}
	state := "rejected"
	if approve {
		state = "approved"
		var root, cert []byte
		if err = tx.QueryRowContext(ctx, "SELECT root,cert FROM requests WHERE id=?", r.ID).Scan(&root, &cert); err != nil {
			return err
		}
		memberID := hex.EncodeToString(r.Account)
		if len(r.Account) != 32 {
			return ErrInvalid
		}
		d, err := site.VerifyChain([32]byte(r.Account), root, [][]byte{cert})
		if err != nil {
			return err
		}
		if r.Kind == "register" {
			// Keep the submitted name immutable for retries. Only the member
			// profile holds the actual name allocated at approval.
			requested, err := parseNickname(r.Name)
			if err != nil {
				return err
			}
			n, err := availableNickname(ctx, tx, "", requested)
			if err != nil {
				return err
			}
			if _, err = tx.ExecContext(ctx, "INSERT INTO members(id,root,display_name,display_name_key,is_admin) VALUES(?,?,?,?,?)", memberID, root, n.name, n.key, bootstrap); err != nil {
				return conflict(err)
			}
			if _, err = tx.ExecContext(ctx, "INSERT INTO registered_keys VALUES(?,?)", root, memberID); err != nil {
				return conflict(err)
			}
		} else {
			if err = changed(tx.ExecContext(ctx, "UPDATE members SET revision=revision+1 WHERE id=? AND root=? AND enabled AND active", memberID, root)); err != nil {
				return err
			}
		}
		if err = enroll(ctx, tx, d, root, cert, nil, nil, nil); err != nil {
			return err
		}
	}
	return changed(tx.ExecContext(ctx, "UPDATE requests SET state=? WHERE id=? AND state='pending'", state, r.ID))
}

func (s *Store) Pending(ctx context.Context) ([]Request, error) {
	rows, err := s.db.QueryContext(ctx, "SELECT id,kind,unhex(member_id),name,cert,state FROM requests WHERE state='pending' ORDER BY rowid")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []Request{}
	for rows.Next() {
		var r Request
		var cert []byte
		if err = rows.Scan(&r.ID, &r.Kind, &r.Account, &r.Name, &cert, &r.State); err != nil {
			return nil, err
		}
		r.Fingerprint = hex.EncodeToString(identity.Hash(cert))
		out = append(out, r)
	}
	return out, rows.Err()
}
