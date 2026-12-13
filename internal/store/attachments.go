package store

import (
	"bytes"
	"context"
	"database/sql"
	"errors"
	"slices"
	"time"
)

// Network requests are independent of the 256 KiB authenticated encryption records.
const AttachmentChunkBytes int64 = 1024 * 1024

// Each of the 400 AES-GCM records for 100 MiB of plaintext adds one 16-byte tag.
const MaxAttachmentBytes int64 = 100<<20 + 400*16
const AttachmentRoomQuota int64 = 512 * 1024 * 1024
const AttachmentTotalQuota int64 = 4 * 1024 * 1024 * 1024
const AttachmentTransferTTL = 15 * time.Minute
const AttachmentTerminalRetention = 5 * time.Minute

var ErrAttachmentInvalid = errors.New("invalid attachment")
var ErrAttachmentQuota = errors.New("attachment quota exceeded")
var ErrAttachmentConflict = errors.New("attachment upload state changed")

type AttachmentState string

const (
	AttachmentReserved  AttachmentState = "reserved"
	AttachmentUploading AttachmentState = "uploading"
	AttachmentPaused    AttachmentState = "paused"
	AttachmentCompleted AttachmentState = "completed"
	AttachmentDelivered AttachmentState = "delivered"
	AttachmentCancelled AttachmentState = "cancelled"
	AttachmentExpired   AttachmentState = "expired"
)

func (s AttachmentState) Terminal() bool {
	return s == AttachmentCancelled || s == AttachmentExpired || s == AttachmentDelivered
}

// Only randomized ciphertext hashes are stored, never plaintext hashes, file
// names, content types, decryption keys or recoverable key wrappers.
type Attachment struct {
	TransferID string           `cbor:"transfer_id"`
	ID         string           `cbor:"id"`
	RoomID     string           `cbor:"room_id"`
	Owner      string           `cbor:"-"`
	Size       int64            `cbor:"ciphertext_size"`
	Uploaded   int64            `cbor:"uploaded_chunks"`
	Digest     string           `cbor:"ciphertext_sha384"`
	State      AttachmentState  `cbor:"state"`
	Revision   uint64           `cbor:"revision"`
	Delivery   *DeliverySummary `cbor:"delivery,omitempty"`

	UpdatedAt   int64 `cbor:"updated_at"`
	CompletedAt int64 `cbor:"completed_at"`
	TerminalAt  int64 `cbor:"-"`
	ExpiresAt   int64 `cbor:"expires_at"`
}

const attachmentColumns = "f.id,f.transfer_id,f.room_id,f.owner_identity,f.ciphertext_size,f.uploaded_chunks,f.ciphertext_sha384,f.state,f.revision,f.updated_at,f.completed_at,f.terminal_at,f.expires_at"

type attachmentScanner interface{ Scan(...any) error }

func scanAttachment(row attachmentScanner, extra ...any) (Attachment, error) {
	var a Attachment
	dest := []any{&a.ID, &a.TransferID, &a.RoomID, &a.Owner, &a.Size, &a.Uploaded, &a.Digest, &a.State, &a.Revision, &a.UpdatedAt, &a.CompletedAt, &a.TerminalAt, &a.ExpiresAt}
	err := row.Scan(append(dest, extra...)...)
	if errors.Is(err, sql.ErrNoRows) {
		err = ErrNotFound
	}
	return a, err
}

func ValidAttachmentID(id string) bool         { return validHex(id, 16) }
func ValidCiphertextDigest(digest string) bool { return validHex(digest, 48) }
func (a Attachment) ChunkCount() int64 {
	return (a.Size + AttachmentChunkBytes - 1) / AttachmentChunkBytes
}

func (a Attachment) ChunkSize(index int64) int64 {
	if index < 0 || index >= a.ChunkCount() {
		return 0
	}
	return min(AttachmentChunkBytes, a.Size-index*AttachmentChunkBytes)
}

func (a Attachment) PublicState(now time.Time) Attachment {
	if a.ExpiresAt <= now.Unix() && !a.State.Terminal() {
		a.State = AttachmentExpired
	}
	return a
}

const attachmentOwnerAllowed = `EXISTS(SELECT 1 FROM room_admissions a JOIN members m ON m.id=a.member_id
    JOIN room_settings r ON r.room_id=a.room_id WHERE a.member_id||'.'||a.login_id||'.'||a.entry_id=f.owner_identity
    AND a.room_id=f.room_id AND a.expires_at>unixepoch() AND ` + liveMember + `
    AND r.deleted=0)`

func admissionInTx(ctx context.Context, tx *sql.Tx, roomID, identity string) (bool, error) {
	member, login, entry, ok := SplitAdmissionIdentity(identity)
	if !ok {
		return false, nil
	}
	var allowed bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM room_admissions a JOIN members m ON m.id=a.member_id
        JOIN room_settings r ON r.room_id=a.room_id WHERE a.member_id=? AND a.login_id=? AND a.entry_id=? AND a.room_id=?
        AND a.expires_at>? AND `+liveMember+` AND r.deleted=0)`, member, login, entry, roomID, time.Now().Unix()).Scan(&allowed)
	return allowed, err
}

// AttachmentRecipient pins the device seen by the active round. The map key
// fixes the account, login and entry. Online only determines delivery state.
type AttachmentRecipient struct {
	Device []byte
	Online bool
}

func (s *Store) CreateAttachment(
	ctx context.Context, member Member, roomID, entryID, id string,
	size int64, digest string, recipients map[string]AttachmentRecipient, roundEnd time.Time,
) (Attachment, error) {
	if !ValidAttachmentID(id) || !ValidRoomID(roomID) || !ValidEntryID(entryID) || !ValidCiphertextDigest(digest) || size < 16 || size > MaxAttachmentBytes || len(recipients) >= MaxRoomMembers {
		return Attachment{}, ErrAttachmentInvalid
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return Attachment{}, err
	}
	defer tx.Rollback()
	owner := AdmissionIdentity(member, entryID)
	// Recheck every formal identity under the writer lock, including on
	// retry. Unrelated reservations neither receive the file nor block it.
	roster, err := scanPlaces(tx.QueryContext(ctx, selectPlaces+" WHERE admitted", roomID, roomID))
	if err != nil {
		return Attachment{}, err
	}
	if !time.Now().Before(roundEnd) || len(roster) != len(recipients)+1 {
		return Attachment{}, ErrAdmissionChanged
	}
	seen := map[string]bool{owner: true}
	for id := range recipients {
		seen[id] = true
	}
	for _, p := range roster {
		id := p.AdmissionIdentity()
		device := recipients[id].Device
		if id == owner {
			device = member.Device
		}
		if !seen[id] || !bytes.Equal(p.Device, device) {
			return Attachment{}, ErrAdmissionChanged
		}
	}
	existing, err := scanAttachment(tx.QueryRowContext(ctx, "SELECT "+attachmentColumns+" FROM room_attachments f WHERE f.id=?", id))
	if err == nil {
		if existing.Owner != owner || existing.RoomID != roomID || existing.Size != size || existing.Digest != digest {
			return Attachment{}, ErrAttachmentConflict
		}
		rows, err := tx.QueryContext(ctx, "SELECT identity FROM attachment_recipients WHERE attachment_id=?", id)
		if err != nil {
			return Attachment{}, err
		}
		var previous []string
		for rows.Next() {
			var identity string
			if err := rows.Scan(&identity); err != nil {
				rows.Close()
				return Attachment{}, err
			}
			previous = append(previous, identity)
		}
		err = rows.Err()
		rows.Close()
		if err != nil {
			return Attachment{}, err
		}
		if len(previous) != len(seen) {
			return Attachment{}, ErrAttachmentConflict
		}
		for _, id := range previous {
			if !seen[id] {
				return Attachment{}, ErrAttachmentConflict
			}
		}
		return existing.PublicState(time.Now()), tx.Commit()
	}
	if !errors.Is(err, ErrNotFound) {
		return Attachment{}, err
	}
	// Exact retries of an existing reservation remain possible while draining.
	if err := allowNewWork(ctx, tx); err != nil {
		return Attachment{}, err
	}
	var total, roomSize, count, totalCount int64
	err = tx.QueryRowContext(ctx, `SELECT COALESCE(SUM(CASE WHEN state NOT IN ('cancelled','expired','delivered') THEN ciphertext_size ELSE 0 END),0),
        COALESCE(SUM(CASE WHEN room_id=? AND state NOT IN ('cancelled','expired','delivered') THEN ciphertext_size ELSE 0 END),0),
        COUNT(CASE WHEN room_id=? THEN 1 END),COUNT(*) FROM room_attachments`, roomID, roomID).Scan(&total, &roomSize, &count, &totalCount)
	if err != nil {
		return Attachment{}, err
	}
	if total+size > AttachmentTotalQuota || roomSize+size > AttachmentRoomQuota || count >= 256 || totalCount >= 4096 {
		return Attachment{}, ErrAttachmentQuota
	}
	now := time.Now().Unix()
	a := Attachment{ID: id, TransferID: randomEntry(), RoomID: roomID, Owner: owner, Size: size, Digest: digest, State: AttachmentReserved, Revision: 1, UpdatedAt: now, ExpiresAt: now + int64(AttachmentTransferTTL/time.Second)}
	_, err = tx.ExecContext(ctx, `INSERT INTO room_attachments(id,transfer_id,room_id,owner_identity,ciphertext_size,ciphertext_sha384,state,updated_at,expires_at) VALUES(?,?,?,?,?,?,?,?,?)`, id, a.TransferID, roomID, owner, size, digest, a.State, now, a.ExpiresAt)
	if err != nil {
		return Attachment{}, err
	}
	audience := make([]string, 0, len(seen))
	for id := range seen {
		audience = append(audience, id)
	}
	slices.Sort(audience)
	for _, id := range audience {
		state := "pending"
		if id == owner {
			state = "received" // The sender already owns the authenticated local copy.
		} else if !recipients[id].Online {
			state = "skipped"
		}
		if _, err = tx.ExecContext(ctx, `INSERT INTO attachment_recipients(attachment_id,identity,state) VALUES(?,?,?)`, a.ID, id, state); err != nil {
			return Attachment{}, err
		}
	}
	return a, tx.Commit()
}

// Terminal lookups still require a current, exact admission and immutable ACL.
func (s *Store) Attachment(ctx context.Context, member Member, roomID, entryID, id string) (Attachment, error) {
	if !ValidRoomID(roomID) || !ValidEntryID(entryID) || !ValidAttachmentID(id) {
		return Attachment{}, ErrNotFound
	}
	a, err := scanAttachment(s.db.QueryRowContext(ctx, "SELECT "+attachmentColumns+attachmentAudience+" AND f.id=?",
		entryID, member.ID, member.LoginID, roomID, AdmissionIdentity(member, entryID), id))
	if err != nil {
		return Attachment{}, err
	}
	return a.PublicState(time.Now()), nil
}

const attachmentAudience = ` FROM room_attachments f JOIN attachment_recipients p ON p.attachment_id=f.id
        JOIN room_admissions a ON a.entry_id=? AND a.member_id=? AND a.login_id=? AND a.room_id=f.room_id
        JOIN members m ON m.id=a.member_id JOIN room_settings r ON r.room_id=f.room_id
        WHERE f.room_id=? AND p.identity=? AND p.state!='skipped' AND a.expires_at>unixepoch() AND ` + liveMember + `
        AND r.deleted=0`

// AttachmentDownloadAllowed checks the original bearer, entry and delivery in
// a fresh SQLite read before each network write, including external revocations.
func (s *Store) AttachmentDownloadAllowed(ctx context.Context, member Member, roomID, entryID, id string) (bool, error) {
	var allowed bool
	err := s.db.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1"+attachmentAudience+
		" AND f.id=? AND f.state='completed' AND f.expires_at>unixepoch())",
		entryID, member.ID, member.LoginID, roomID, AdmissionIdentity(member, entryID), id).Scan(&allowed)
	return allowed, err
}

type DeliverySummary struct {
	Pending  int `cbor:"pending"`
	Received int `cbor:"received"`
	Skipped  int `cbor:"skipped"`
}

// AttachmentCatalog reads the current revision and receipt totals together.
// Only the original sender entry can see counts. Chunk IO uses Attachment
// directly and never scans the audience for totals.
func (s *Store) AttachmentCatalog(ctx context.Context, member Member, roomID, entryID, id string) ([]Attachment, error) {
	if !ValidRoomID(roomID) || !ValidEntryID(entryID) || (id != "" && !ValidAttachmentID(id)) {
		return nil, ErrNotFound
	}
	viewer := AdmissionIdentity(member, entryID)
	visible := "SELECT " + attachmentColumns + attachmentAudience
	args := []any{entryID, member.ID, member.LoginID, roomID, viewer}
	if id != "" {
		visible += " AND f.id=?"
		args = append(args, id)
	}
	query := "SELECT " + attachmentColumns + `,
        count(*) FILTER (WHERE q.state='pending'),
        count(*) FILTER (WHERE q.state='received'),
        count(*) FILTER (WHERE q.state='skipped')
        FROM (` + visible + `) f
        LEFT JOIN attachment_recipients q ON f.owner_identity=? AND q.attachment_id=f.id AND q.identity<>f.owner_identity
        GROUP BY f.id ORDER BY f.id`
	rows, err := s.db.QueryContext(ctx, query, append(args, viewer)...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	list := []Attachment{}
	now := time.Now()
	for rows.Next() {
		var counts DeliverySummary
		a, err := scanAttachment(rows, &counts.Pending, &counts.Received, &counts.Skipped)
		if err != nil {
			return nil, err
		}
		report := a.PublicState(now)
		if a.Owner == viewer {
			// Cancellation and timeout close pending deliveries without needing
			// to rewrite each recipient's immutable audience record.
			if report.State.Terminal() {
				counts.Skipped += counts.Pending
				counts.Pending = 0
			}
			report.Delivery = &counts
		}
		list = append(list, report)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if id != "" {
		if len(list) != 1 {
			return nil, ErrNotFound
		}
		return list, nil
	}
	// Reject a stale entry even when its catalog is empty.
	if _, err := s.StreamAdmission(ctx, member, roomID, entryID); err != nil {
		return nil, err
	}
	return list, nil
}

// A detail read also consults the chunk table and the filesystem. Check the
// same object and viewer again before returning, including a concurrent skip,
// login resumption or recreation of an expired ID.
func (s *Store) CheckAttachmentReport(ctx context.Context, member Member, entryID string, a Attachment) error {
	var visible bool
	err := s.db.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1"+attachmentAudience+
		" AND f.id=? AND f.owner_identity=? AND f.ciphertext_sha384=? AND f.ciphertext_size=?)",
		entryID, member.ID, member.LoginID, a.RoomID, AdmissionIdentity(member, entryID),
		a.ID, a.Owner, a.Digest, a.Size).Scan(&visible)
	if err != nil {
		return err
	}
	if !visible {
		return ErrNotFound
	}
	return nil
}

func (s *Store) AttachmentDigests(ctx context.Context, a Attachment) ([]string, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT c.chunk_index,c.sha384 FROM attachment_chunks c JOIN room_attachments f ON f.id=c.attachment_id
        WHERE c.attachment_id=? AND c.chunk_index<? AND f.room_id=? AND f.owner_identity=? AND f.ciphertext_sha384=? AND f.ciphertext_size=?
        ORDER BY c.chunk_index`, a.ID, a.Uploaded, a.RoomID, a.Owner, a.Digest, a.Size)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	result := []string{}
	for rows.Next() {
		var index int
		var hash string
		if err := rows.Scan(&index, &hash); err != nil {
			return nil, err
		}
		if index != len(result) || !ValidCiphertextDigest(hash) {
			return nil, ErrAttachmentConflict
		}
		result = append(result, hash)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if int64(len(result)) != a.Uploaded {
		return nil, ErrAttachmentConflict
	}
	return result, nil
}

// AdvanceAttachment reports whether this commit changes the public upload
// state. A pause can commit while the caller is still reading the chunk.
func (s *Store) AdvanceAttachment(ctx context.Context, a Attachment, digest string) (bool, error) {
	if !ValidCiphertextDigest(digest) || a.Uploaded >= a.ChunkCount() {
		return false, ErrAttachmentInvalid
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	var previous AttachmentState
	err = tx.QueryRowContext(ctx, "SELECT state FROM room_attachments WHERE id=? AND transfer_id=?", a.ID, a.TransferID).Scan(&previous)
	if errors.Is(err, sql.ErrNoRows) {
		return false, ErrAttachmentConflict
	}
	if err != nil {
		return false, err
	}
	result, err := tx.ExecContext(ctx, `UPDATE room_attachments AS f SET uploaded_chunks=uploaded_chunks+1,state='uploading',revision=revision+1,updated_at=unixepoch()
        WHERE id=? AND uploaded_chunks=? AND expires_at>unixepoch() AND state IN ('reserved','uploading','paused') AND `+attachmentOwnerAllowed, a.ID, a.Uploaded)
	if err != nil {
		return false, err
	}
	if n, err := result.RowsAffected(); err != nil {
		return false, err
	} else if n != 1 {
		return false, ErrAttachmentConflict
	}
	if _, err = tx.ExecContext(ctx, `INSERT INTO attachment_chunks(attachment_id,chunk_index,sha384) VALUES(?,?,?)`, a.ID, a.Uploaded, digest); err != nil {
		return false, err
	}
	if err = tx.Commit(); err != nil {
		return false, err
	}
	return previous != AttachmentUploading, nil
}
