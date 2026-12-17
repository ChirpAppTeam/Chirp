package store

import (
	"bytes"
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"errors"
	"slices"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
)

const MaxRoomMembers = 10
const RoomHeartbeat = 2 * time.Second
const RoomTimeout = 3 * RoomHeartbeat

var ErrRoomFull = errors.New("ROOM_FULL")

// Applies to both an admission and a reservation (a) for the current login.
const liveMember = `m.login_id=a.login_id AND m.login_id<>'' AND m.enabled=1 AND m.active=1
 AND NOT EXISTS (SELECT 1 FROM revocations v WHERE v.member_id=m.id AND (v.device IS NULL OR v.device=m.login_device))`

// The lobby and the admission checks must count the same live places.
const liveAdmissions = `
 FROM room_admissions a JOIN members m ON m.id=a.member_id JOIN room_settings r ON r.room_id=a.room_id
 WHERE r.deleted=0 AND a.expires_at>unixepoch() AND ` + liveMember

const liveReservations = `
 FROM room_join_reservations a JOIN members m ON m.id=a.member_id JOIN room_settings r ON r.room_id=a.room_id
 WHERE r.deleted=0 AND a.password_revision=r.password_revision AND a.expires_at>unixepoch() AND ` + liveMember

const places = `SELECT a.entry_id,a.member_id,a.login_id,m.login_device,1 AS admitted,a.expires_at,0 AS reservation_order,
 coalesce((SELECT alias FROM room_media_aliases WHERE entry_id=a.entry_id),'') AS alias` +
	liveAdmissions + ` AND a.room_id=?
 UNION ALL SELECT a.entry_id,a.member_id,a.login_id,m.login_device,0,a.expires_at,a.join_sequence,''` + liveReservations + ` AND a.room_id=?`

type Place struct {
	Entry            string `cbor:"entry_id"`
	Account          string `cbor:"account"`
	Device           []byte `cbor:"device"`
	Platform         string `cbor:"platform,omitempty"` // Display hint from the room stream, outside the identity.
	Admitted         bool   `cbor:"admitted"`
	Login            string `cbor:"-"`
	Fingerprint      []byte `cbor:"-"` // Full certificate digest, never a substitute for the client's own check.
	Alias            string `cbor:"alias,omitempty"`
	ReservationOrder int64  `cbor:"-"` // Relative to other pending entries in this room. Zero once admitted.
}

// SameIdentity compares the frozen participant and admission role. Media
// aliases and reservation order do not change the identity of an entry.
func (p Place) SameIdentity(other Place) bool {
	return p.Entry == other.Entry && p.Account == other.Account && p.Login == other.Login &&
		bytes.Equal(p.Device, other.Device) && bytes.Equal(p.Fingerprint, other.Fingerprint) && p.Admitted == other.Admitted
}

func (p Place) AdmissionIdentity() string {
	return AdmissionIdentity(Member{ID: p.Account, LoginID: p.Login}, p.Entry)
}

const selectPlaces = `SELECT entry_id,member_id,login_id,login_device,admitted,alias,reservation_order,
 (SELECT cert FROM devices WHERE member_id=p.member_id AND id=p.login_device) FROM (` + places + ") p"
const orderedPlaces = selectPlaces + " ORDER BY entry_id"

// Places returns the entry order used by the group protocol. Scheduling
// among eligible reservations uses ReservationOrder instead.
func (s *Store) Places(ctx context.Context, room string) ([]Place, error) {
	return scanPlaces(s.db.QueryContext(ctx, orderedPlaces, room, room))
}

func scanPlaces(rows *sql.Rows, err error) ([]Place, error) {
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var result []Place
	for rows.Next() {
		var p Place
		var cert []byte
		if err := rows.Scan(&p.Entry, &p.Account, &p.Login, &p.Device, &p.Admitted, &p.Alias, &p.ReservationOrder, &cert); err != nil {
			return nil, err
		}
		if len(cert) == 0 {
			return nil, ErrAdmissionChanged
		}
		p.Fingerprint = identity.Hash(cert)
		result = append(result, p)
	}
	return result, rows.Err()
}

func checkJoin(ctx context.Context, q rowReader, m Member) error {
	owner, err := current(ctx, q, m.LoginID)
	if err != nil {
		return err
	}
	if owner.ID != m.ID || !bytes.Equal(owner.Device, m.Device) {
		return ErrDenied
	}
	return allowNewWork(ctx, q)
}

// Read capacity and the caller's place together. A concurrent reservation
// of the last place by this login must not make its own preflight fail.
func availableEntry(ctx context.Context, q rowReader, m Member, room string) (string, error) {
	var count int
	var own string
	err := q.QueryRowContext(ctx, `SELECT count(*),coalesce(max(entry_id) FILTER (WHERE member_id=? AND login_id=?),'')
 FROM (`+places+")", m.ID, m.LoginID, room, room).Scan(&count, &own)
	if err != nil {
		return "", err
	}
	if own == "" && count >= MaxRoomMembers {
		return "", ErrRoomFull
	}
	return own, nil
}

func (s *Store) Preflight(ctx context.Context, m Member, room, password string) (int64, error) {
	revision, err := s.CheckRoomPassword(ctx, room, password)
	if err != nil {
		return 0, err
	}
	if err := checkJoin(ctx, s.db, m); err != nil {
		return 0, err
	}
	_, err = availableEntry(ctx, s.db, m, room)
	return revision, err
}

func randomEntry() string { var b [32]byte; rand.Read(b[:]); return hex.EncodeToString(b[:]) }

// The password check runs outside the write lock. Its revision is passed here
// by the server, never accepted as proof of a password from the wire.
func (s *Store) Reserve(ctx context.Context, m Member, room string, revision int64) (string, error) {
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	if err = checkJoin(ctx, tx, m); err != nil {
		return "", err
	}
	var currentRevision int64
	err = tx.QueryRowContext(ctx, "SELECT password_revision FROM room_settings WHERE room_id=? AND deleted=0", room).Scan(&currentRevision)
	if errors.Is(err, sql.ErrNoRows) {
		return "", ErrNotFound
	}
	if err != nil {
		return "", err
	}
	if currentRevision != revision {
		return "", ErrRoomPasswordChanged
	}
	entry, err := availableEntry(ctx, tx, m, room)
	if err != nil {
		return "", err
	}
	if entry != "" {
		return entry, tx.Commit()
	}
	entry = randomEntry()
	// The writer lock orders even simultaneous reservations. Only a new
	// entry joins the back of the queue, including one replacing a stale row.
	_, err = tx.ExecContext(ctx, `INSERT INTO room_join_reservations(member_id,login_id,room_id,entry_id,join_sequence,password_revision,expires_at)
	 VALUES(?1,?2,?3,?4,(SELECT coalesce(max(join_sequence),0)+1 FROM room_join_reservations WHERE room_id=?3),?5,unixepoch()+?6)
	 ON CONFLICT(member_id) DO UPDATE SET login_id=excluded.login_id,room_id=excluded.room_id,entry_id=excluded.entry_id,
	 join_sequence=excluded.join_sequence,password_revision=excluded.password_revision,expires_at=excluded.expires_at`, m.ID, m.LoginID, room, entry, revision, int(RoomTimeout.Seconds()))
	if err != nil {
		return "", err
	}
	return entry, s.commitChange(tx, "member/"+m.ID)
}

// AdmitRound is called after unanimous confirmation, even for the first
// member. The frozen target contains every admission and at most one new entry.
func (s *Store) AdmitRound(ctx context.Context, room string, target []Place, before time.Time) error {
	if len(target) == 0 {
		return ErrAdmissionChanged
	}
	if len(target) > MaxRoomMembers {
		return ErrRoomFull
	}
	var joining Place
	seen := make(map[string]bool, len(target))
	for i, p := range target {
		if !ValidEntryID(p.Entry) || (i > 0 && target[i-1].Entry >= p.Entry) || seen[p.Account] {
			return ErrAdmissionChanged
		}
		seen[p.Account] = true
		if !p.Admitted {
			if joining.Entry != "" {
				return ErrAdmissionChanged
			}
			joining = p
		}
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	// Other reservations count only towards capacity. Never filter the
	// admissions by target IDs: that would miss a newly admitted member.
	var occupied int
	if err = tx.QueryRowContext(ctx, "SELECT count(*) FROM ("+places+")", room, room).Scan(&occupied); err != nil {
		return err
	}
	if occupied > MaxRoomMembers {
		return ErrRoomFull
	}
	current, err := scanPlaces(tx.QueryContext(ctx, selectPlaces+" WHERE admitted OR entry_id=? ORDER BY entry_id", room, room, joining.Entry))
	if err != nil {
		return err
	}
	// The live queries check expiry, revocation and the reservation's
	// password revision. Allocating an alias does not change membership.
	// BEGIN IMMEDIATE may have waited behind another writer. Decide before
	// changing any place. A successful commit is final even if it finishes late.
	if !time.Now().Before(before) || !slices.EqualFunc(current, target, Place.SameIdentity) {
		return ErrAdmissionChanged
	}
	if joining.Entry == "" {
		return tx.Commit()
	}
	if err = allowNewWork(ctx, tx); err != nil {
		return err
	}
	var seq int64
	err = tx.QueryRowContext(ctx, `DELETE FROM room_join_reservations
		WHERE member_id=? AND login_id=? AND room_id=? AND entry_id=? AND expires_at>unixepoch()
		RETURNING join_sequence`, joining.Account, joining.Login, room, joining.Entry).Scan(&seq)
	if errors.Is(err, sql.ErrNoRows) {
		return ErrAdmissionChanged
	}
	if err != nil {
		return err
	}
	// Switching rooms queues cleanup for the previous admission atomically.
	if _, err = tx.ExecContext(ctx, "DELETE FROM room_admissions WHERE member_id=?", joining.Account); err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO room_admissions(member_id,login_id,entry_id,room_id,join_sequence,expires_at)
		VALUES(?,?,?,?,?,unixepoch()+?)`, joining.Account, joining.Login, joining.Entry, room, seq, int(RoomTimeout.Seconds()))
	if err != nil {
		return err
	}
	return s.commitChange(tx, "member/"+joining.Account)
}

func (s *Store) Heartbeat(ctx context.Context, m Member, room, entry string) error {
	// A cutover moves the entry between tables. Check both under the
	// same write lock so a heartbeat cannot miss it during promotion.
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var admitted bool
	err = tx.QueryRowContext(ctx, "SELECT admitted FROM ("+places+") WHERE member_id=? AND login_id=? AND login_device=? AND entry_id=?",
		room, room, m.ID, m.LoginID, m.Device, entry).Scan(&admitted)
	if errors.Is(err, sql.ErrNoRows) {
		return ErrAdmissionChanged
	}
	if err != nil {
		return err
	}
	table := "room_join_reservations"
	if admitted {
		table = "room_admissions"
	}
	err = changed(tx.ExecContext(ctx, "UPDATE "+table+" SET expires_at=unixepoch()+? WHERE entry_id=? AND expires_at>unixepoch()",
		int(RoomTimeout.Seconds()), entry))
	if errors.Is(err, ErrNotFound) {
		return ErrAdmissionChanged
	}
	if err != nil {
		return err
	}
	return tx.Commit()
}

// ReleaseReservation cannot remove a formal member, even if a delayed
// timeout races promotion. The entry is unique to this request.
func (s *Store) ReleaseReservation(ctx context.Context, room string, p Place) error {
	result, err := s.db.ExecContext(ctx, `DELETE FROM room_join_reservations
  WHERE room_id=? AND member_id=? AND login_id=? AND entry_id=?`, room, p.Account, p.Login, p.Entry)
	return s.notifyAccessRows(result, err, "member/"+p.Account)
}

// Leave reports what this transaction released. An absent entry may have
// already left through the event stream or an earlier attempt.
func (s *Store) Leave(ctx context.Context, m Member, room, entry string) (string, error) {
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	released, err := s.removePlace(ctx, tx, m, room, entry)
	if errors.Is(err, ErrNotFound) {
		return "absent", nil
	}
	return released, err
}

// Withdrawal and administrative removal serialize with promotion. If it
// won, deleting the exact admission also queues its media cleanup.
func (s *Store) removePlace(ctx context.Context, tx *sql.Tx, m Member, room, entry string) (string, error) {
	for _, place := range []struct{ table, kind string }{
		{table: "room_join_reservations", kind: "reservation"},
		{table: "room_admissions", kind: "admission"},
	} {
		query := "DELETE FROM " + place.table + " WHERE member_id=? AND login_id=? AND room_id=? AND entry_id=?"
		err := changed(tx.ExecContext(ctx, query, m.ID, m.LoginID, room, entry))
		if errors.Is(err, ErrNotFound) {
			continue
		}
		if err != nil {
			return "", err
		}
		if err := s.commitChange(tx, "member/"+m.ID); err != nil {
			return "", err
		}
		return place.kind, nil
	}
	return "", ErrNotFound
}
