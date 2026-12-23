package store

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/hex"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
)

// DeletionProof is deliberately not a LoginProof. Only a fresh challenge for
// the currently signed-in device on this exact login can authorize deletion.
type DeletionProof struct {
	login string
	proof *LoginProof
}

func (p *DeletionProof) Clear() { p.proof.Clear() }

func (s *Store) DeletionChallenge(ctx context.Context, instance Instance, login string, binding []byte) ([]byte, *DeletionProof, error) {
	m, err := s.Current(ctx, login)
	if err != nil {
		return nil, nil, err
	}
	account, err := hex.DecodeString(m.ID)
	if err != nil {
		return nil, nil, ErrDenied
	}
	ct, proof, err := s.Challenge(ctx, instance, account, m.Device, binding, false)
	if err != nil {
		return nil, nil, err
	}
	return ct, &DeletionProof{login: login, proof: proof}, nil
}

// AccountDeletion identifies the post-commit work for the serving process.
// It is never returned to the client.
type AccountDeletion struct {
	MemberID  string
	Transfers []Attachment
}

// DeleteAccount consumes the tunnel's single-use proof, then resolves the
// target again under the same writer lock as erasure and the last-admin check.
func (s *Store) DeleteAccount(ctx context.Context, login string, deletion *DeletionProof, mac []byte) (*AccountDeletion, error) {
	if deletion == nil || deletion.proof == nil {
		return nil, ErrDenied
	}
	p := deletion.proof
	defer deletion.Clear()
	if login == "" || login != deletion.login || identity.VerifyLogin(p.expected, mac) != nil {
		return nil, ErrDenied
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
	var generation int64
	if err = tx.QueryRowContext(ctx, "SELECT generation FROM instance WHERE id=1").Scan(&generation); err != nil {
		return nil, err
	}
	if m.ID != p.account || !bytes.Equal(m.Device, p.device) || generation != p.generation || !time.Now().Before(p.until) {
		return nil, ErrDenied
	}
	claims, err := retireIdentifiers(ctx, tx, m.ID)
	if err != nil {
		return nil, err
	}
	work, err := accountTransfers(ctx, tx, m.ID)
	if err != nil {
		return nil, err
	}
	if err = changed(tx.ExecContext(ctx, "DELETE FROM members WHERE id=? AND login_id=?", m.ID, login)); err != nil {
		return nil, err
	}
	if err = requireUsableAdmin(ctx, tx); err != nil {
		return nil, err
	}
	// The trigger has removed the recipient rows. Finish only transfers whose
	// last pending recipient disappeared, and notify the other senders too.
	for i, a := range work.Transfers {
		if a.State == AttachmentCancelled {
			continue
		}
		if _, err = tx.ExecContext(ctx, "UPDATE room_attachments SET revision=revision+1,updated_at=unixepoch() WHERE id=?", a.ID); err != nil {
			return nil, err
		}
		if work.Transfers[i], err = finishAttachmentDelivery(ctx, tx, a.ID); err != nil {
			return nil, err
		}
	}
	if err = s.commitChange(tx, "member/"+m.ID); err != nil {
		return nil, err
	}
	s.logins.Delete(m.ID)
	for _, claim := range claims {
		s.pairUntil.Delete(claim)
	}
	return work, nil
}

// Record only the identifiers needed to reject reuse. The raw values
// and their associations disappear when the parent account is deleted.
func retireIdentifiers(ctx context.Context, tx *sql.Tx, id string) ([][48]byte, error) {
	rows, err := tx.QueryContext(ctx, `SELECT unhex(id), NULL FROM members WHERE id=?1
		UNION ALL SELECT public_key, NULL FROM registered_keys WHERE member_id=?1
		UNION ALL SELECT id, claim FROM devices WHERE member_id=?1`, id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var claims [][48]byte
	for rows.Next() {
		var key, claim []byte
		if err = rows.Scan(&key, &claim); err != nil {
			return nil, err
		}
		if _, err = tx.ExecContext(ctx, "INSERT INTO retired_identifiers VALUES(?) ON CONFLICT DO NOTHING", identity.Hash(key)); err != nil {
			return nil, err
		}
		if len(claim) == 48 {
			claims = append(claims, [48]byte(claim))
		}
	}
	return claims, rows.Err()
}

// Capture file IDs before erasure. A file sent by somebody else must
// remain available to its other recipients.
func accountTransfers(ctx context.Context, tx *sql.Tx, id string) (*AccountDeletion, error) {
	rows, err := tx.QueryContext(ctx, `SELECT id,transfer_id,room_id,substr(owner_identity,1,65)=?1
		FROM room_attachments WHERE substr(owner_identity,1,65)=?1 OR
		(state NOT IN ('cancelled','expired','delivered') AND id IN (
			SELECT attachment_id FROM attachment_recipients
			WHERE state='pending' AND substr(identity,1,65)=?1))`, id+".")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	work := &AccountDeletion{MemberID: id}
	for rows.Next() {
		var a Attachment
		var uploaded bool
		if err := rows.Scan(&a.ID, &a.TransferID, &a.RoomID, &uploaded); err != nil {
			return nil, err
		}
		if !ValidAttachmentID(a.ID) {
			return nil, ErrAttachmentInvalid
		}
		if uploaded {
			a.State = AttachmentCancelled
		}
		work.Transfers = append(work.Transfers, a)
	}
	return work, rows.Err()
}
