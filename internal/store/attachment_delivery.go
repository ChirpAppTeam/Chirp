package store

import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"time"
)

// A receipt acknowledges this entry's verified local copy, never somebody
// else's. Keeping received rows makes a lost receipt response safely retryable.
// The bool reports whether the receipt changed the catalog.
func (s *Store) ReceiveAttachment(ctx context.Context, member Member, roomID, entryID, id, digest string) (Attachment, bool, error) {
	if !ValidRoomID(roomID) || !ValidEntryID(entryID) || !ValidAttachmentID(id) || !ValidCiphertextDigest(digest) {
		return Attachment{}, false, ErrAttachmentInvalid
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return Attachment{}, false, err
	}
	defer tx.Rollback()
	identity := AdmissionIdentity(member, entryID)
	allowed, err := admissionInTx(ctx, tx, roomID, identity)
	if err != nil {
		return Attachment{}, false, err
	}
	if !allowed {
		return Attachment{}, false, ErrAdmissionChanged
	}
	a, err := scanAttachment(tx.QueryRowContext(ctx, "SELECT "+attachmentColumns+" FROM room_attachments f WHERE f.id=? AND f.room_id=?", id, roomID))
	if err != nil {
		return Attachment{}, false, err
	}
	var state string
	if err = tx.QueryRowContext(ctx, "SELECT state FROM attachment_recipients WHERE attachment_id=? AND identity=?", id, identity).Scan(&state); errors.Is(err, sql.ErrNoRows) || state == "skipped" {
		return Attachment{}, false, ErrNotFound
	} else if err != nil {
		return Attachment{}, false, err
	}
	if a.Digest != digest {
		return Attachment{}, false, ErrAttachmentInvalid
	}
	if state == "received" && a.CompletedAt > 0 {
		return a.PublicState(time.Now()), false, tx.Commit()
	}
	if a.State != AttachmentCompleted || a.ExpiresAt <= time.Now().Unix() {
		return Attachment{}, false, ErrAttachmentConflict
	}
	if _, err = tx.ExecContext(ctx, "UPDATE attachment_recipients SET state='received' WHERE attachment_id=? AND identity=? AND state='pending'", id, identity); err != nil {
		return Attachment{}, false, err
	}
	if _, err = tx.ExecContext(ctx, "UPDATE room_attachments SET revision=revision+1,updated_at=? WHERE id=?", time.Now().Unix(), id); err != nil {
		return Attachment{}, false, err
	}
	a, err = finishAttachmentDelivery(ctx, tx, id)
	if err != nil {
		return Attachment{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return Attachment{}, false, err
	}
	return a, true, nil
}

func finishAttachmentDelivery(ctx context.Context, tx *sql.Tx, id string) (Attachment, error) {
	now := time.Now().Unix()
	// The catalog already projects expiry at the deadline. A last departure
	// in the same sweep must never turn that terminal result into delivery.
	_, err := tx.ExecContext(ctx, `UPDATE room_attachments SET
        state=CASE WHEN expires_at<=?1 THEN 'expired' ELSE 'delivered' END,
        revision=revision+1,updated_at=?1,terminal_at=?1
        WHERE id=?2 AND state NOT IN ('cancelled','expired','delivered') AND
        (expires_at<=?1 OR (state='completed' AND NOT EXISTS(
            SELECT 1 FROM attachment_recipients WHERE attachment_id=?2 AND state='pending')))`, now, id)
	if err != nil {
		return Attachment{}, err
	}
	return scanAttachment(tx.QueryRowContext(ctx, "SELECT "+attachmentColumns+" FROM room_attachments f WHERE f.id=?", id))
}

const attachmentRecipientAllowed = `EXISTS(SELECT 1 FROM room_admissions a JOIN members m ON m.id=a.member_id
    JOIN room_attachments f ON f.id=p.attachment_id JOIN room_settings r ON r.room_id=f.room_id
    WHERE p.identity=a.member_id||'.'||a.login_id||'.'||a.entry_id AND a.room_id=f.room_id
    AND a.expires_at>? AND ` + liveMember + ` AND r.deleted=0)`

func (s *Store) SkipAttachmentRecipients(ctx context.Context, identities []string) ([]Attachment, error) {
	if len(identities) == 0 {
		return nil, nil
	}
	args := make([]any, len(identities))
	for i, identity := range identities {
		args[i] = identity
	}
	return s.skipAttachmentRecipients(ctx, "p.identity IN ("+strings.TrimSuffix(strings.Repeat("?,", len(args)), ",")+")", args...)
}

func (s *Store) skipInactiveAttachmentRecipients(ctx context.Context) ([]Attachment, error) {
	now := time.Now().Unix()
	return s.skipAttachmentRecipients(ctx, "NOT "+attachmentRecipientAllowed, now)
}

func (s *Store) skipAttachmentRecipients(ctx context.Context, condition string, args ...any) ([]Attachment, error) {
	// Healthy idle rooms don't acquire the SQLite write lock on every tick.
	rows, err := s.db.QueryContext(ctx, `SELECT DISTINCT p.attachment_id FROM attachment_recipients p
        JOIN room_attachments f ON f.id=p.attachment_id WHERE p.state='pending'
        AND f.state NOT IN ('cancelled','expired','delivered') AND `+condition, args...)
	if err != nil {
		return nil, err
	}
	var ids []string
	for rows.Next() {
		var id string
		if err = rows.Scan(&id); err != nil {
			rows.Close()
			return nil, err
		}
		ids = append(ids, id)
	}
	err = rows.Err()
	rows.Close()
	if err != nil || len(ids) == 0 {
		return nil, err
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	var changed []Attachment
	for _, id := range ids {
		params := append([]any{id}, args...)
		result, err := tx.ExecContext(ctx, `UPDATE attachment_recipients AS p SET state='skipped'
            WHERE p.attachment_id=? AND p.state='pending' AND EXISTS(
                SELECT 1 FROM room_attachments f WHERE f.id=p.attachment_id AND f.state NOT IN ('cancelled','expired','delivered'))
            AND `+condition, params...)
		if err != nil {
			return nil, err
		}
		if n, err := result.RowsAffected(); err != nil {
			return nil, err
		} else if n == 0 {
			continue
		}
		if _, err = tx.ExecContext(ctx, "UPDATE room_attachments SET revision=revision+1,updated_at=? WHERE id=?", time.Now().Unix(), id); err != nil {
			return nil, err
		}
		a, err := finishAttachmentDelivery(ctx, tx, id)
		if err != nil {
			return nil, err
		}
		changed = append(changed, a)
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return changed, nil
}

// All attachment connections ended with the old API process. A restart cannot
// re-enrol those entries, even if their room admission hasn't expired yet.
func resetAttachmentTransfers(ctx context.Context, tx *sql.Tx) error {
	if _, err := tx.ExecContext(ctx, "UPDATE attachment_recipients SET state='skipped' WHERE state='pending'"); err != nil {
		return err
	}
	now := time.Now().Unix()
	_, err := tx.ExecContext(ctx, `UPDATE room_attachments SET state=CASE WHEN expires_at<=? THEN 'expired' WHEN completed_at>0 THEN 'delivered' ELSE 'cancelled' END,
        revision=revision+1,updated_at=?,terminal_at=? WHERE state NOT IN ('cancelled','expired','delivered')`, now, now, now)
	return err
}
