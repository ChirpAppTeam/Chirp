package store

import (
	"context"
	"errors"
	"strings"
	"time"
)

// State changes serialize with chunk commits and admission revocation through
// SQLite's write transaction. Completed content cannot be withdrawn by cancel.
func (s *Store) SetAttachmentState(ctx context.Context, member Member, roomID, entryID, id string, state AttachmentState) (Attachment, error) {
	if !ValidAttachmentID(id) || !ValidRoomID(roomID) || !ValidEntryID(entryID) || (state != AttachmentPaused && state != AttachmentCancelled && state != AttachmentCompleted) {
		return Attachment{}, ErrAttachmentInvalid
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return Attachment{}, err
	}
	defer tx.Rollback()
	a, err := scanAttachment(tx.QueryRowContext(ctx, "SELECT "+attachmentColumns+" FROM room_attachments f WHERE f.id=? AND f.room_id=?", id, roomID))
	if err != nil {
		return Attachment{}, err
	}
	if a.Owner != AdmissionIdentity(member, entryID) {
		return Attachment{}, ErrNotFound
	}
	allowed, err := admissionInTx(ctx, tx, roomID, a.Owner)
	if err != nil {
		return Attachment{}, err
	}
	if !allowed {
		return Attachment{}, ErrAdmissionChanged
	}
	if a.State == AttachmentCompleted || a.State.Terminal() || a.ExpiresAt <= time.Now().Unix() {
		if state == AttachmentCompleted && a.CompletedAt == 0 {
			return Attachment{}, ErrAttachmentConflict
		}
		return a.PublicState(time.Now()), tx.Commit()
	}
	if state == AttachmentCompleted && a.Uploaded != a.ChunkCount() {
		return Attachment{}, ErrAttachmentConflict
	}
	if a.State == state {
		return a, tx.Commit()
	}
	a.State = state
	a.Revision++
	a.UpdatedAt = time.Now().Unix()
	if state.Terminal() {
		a.TerminalAt = a.UpdatedAt
	}
	if state == AttachmentCompleted {
		a.CompletedAt = a.UpdatedAt
		// The reservation and its transfer ID share one absolute deadline.
	}
	_, err = tx.ExecContext(ctx, `UPDATE room_attachments SET state=?,revision=?,updated_at=?,completed_at=?,terminal_at=?,expires_at=? WHERE id=?`, a.State, a.Revision, a.UpdatedAt, a.CompletedAt, a.TerminalAt, a.ExpiresAt, a.ID)
	if err != nil {
		return Attachment{}, err
	}
	if state == AttachmentCompleted {
		a, err = finishAttachmentDelivery(ctx, tx, id)
		if err != nil {
			return Attachment{}, err
		}
	}
	return a, tx.Commit()
}

// A single batched read discovers expired, abandoned and inactive uploads. Only
// actual transitions acquire a write lock; a healthy idle room writes nothing.
// Each returned change is committed, even when a later operation fails.
func (s *Store) ReconcileAttachments(ctx context.Context) ([]Attachment, error) {
	changed, err := s.skipInactiveAttachmentRecipients(ctx)
	if err != nil {
		return changed, err
	}
	// SQLite evaluates unixepoch() once per statement. Re-evaluating the
	// condition in UPDATE accounts for a commit while waiting for the writer.
	const expired = "f.expires_at<=unixepoch()"
	const abandoned = "(f.state IN ('reserved','uploading','paused') AND NOT " + attachmentOwnerAllowed + ")"
	const idle = "(f.state IN ('reserved','uploading') AND f.updated_at<=unixepoch()-30)"
	const terminal = "(" + expired + " OR " + abandoned + ")"
	const condition = "f.state NOT IN ('cancelled','expired','delivered') AND (" + terminal + " OR " + idle + ")"
	rows, err := s.db.QueryContext(ctx, "SELECT f.id FROM room_attachments f WHERE "+condition)
	if err != nil {
		return changed, err
	}
	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			rows.Close()
			return changed, err
		}
		ids = append(ids, id)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return changed, err
	}
	query := `UPDATE room_attachments AS f SET
		state=CASE WHEN ` + expired + ` THEN 'expired' WHEN ` + abandoned + ` THEN 'cancelled' ELSE 'paused' END,
		revision=revision+1, updated_at=unixepoch(),
		terminal_at=CASE WHEN ` + terminal + ` THEN unixepoch() ELSE 0 END
		WHERE f.id=? AND ` + condition + ` RETURNING ` + strings.ReplaceAll(attachmentColumns, "f.", "")
	for _, id := range ids {
		tx, err := s.beginWrite(ctx)
		if err != nil {
			return changed, err
		}
		a, err := scanAttachment(tx.QueryRowContext(ctx, query, id))
		if err != nil {
			tx.Rollback()
			if errors.Is(err, ErrNotFound) {
				continue
			}
			return changed, err
		}
		if err := tx.Commit(); err != nil {
			return changed, err
		}
		changed = append(changed, a)
	}
	return changed, nil
}

// Terminal tombstones remain briefly for the original recipients to observe.
// Return the affected room for each deleted object so only its catalog wakes.
func (s *Store) ReapAttachments(ctx context.Context) ([]string, error) {
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	rows, err := tx.QueryContext(ctx, `DELETE FROM room_attachments AS f WHERE
        (state IN ('cancelled','expired','delivered') AND terminal_at<=?) OR NOT EXISTS(
        SELECT 1 FROM attachment_recipients p JOIN room_admissions a ON p.identity=a.member_id||'.'||a.login_id||'.'||a.entry_id
        JOIN members m ON m.id=a.member_id JOIN room_settings r ON r.room_id=a.room_id
        WHERE p.attachment_id=f.id AND a.room_id=f.room_id AND a.expires_at>? AND `+liveMember+` AND r.deleted=0) RETURNING room_id`, time.Now().Add(-AttachmentTerminalRetention).Unix(), time.Now().Unix())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var rooms []string
	for rows.Next() {
		var room string
		if err := rows.Scan(&room); err != nil {
			return nil, err
		}
		rooms = append(rooms, room)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return rooms, nil
}

// A sweep or a delayed terminal notification can outlive the original row.
// The caller excludes creation of this ID while checking and removing its files.
func (s *Store) AttachmentActive(ctx context.Context, id string) (bool, error) {
	var active bool
	err := s.db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM room_attachments
    WHERE id=? AND state NOT IN ('cancelled','expired','delivered'))`, id).Scan(&active)
	return active, err
}

func (s *Store) AttachmentIDs(ctx context.Context) (map[string]bool, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT id FROM room_attachments WHERE state NOT IN ('cancelled','expired','delivered')`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := map[string]bool{}
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		result[id] = true
	}
	return result, rows.Err()
}
