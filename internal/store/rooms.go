package store

import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

var ErrAdmissionChanged = errors.New("room admission changed or expired")
var ErrInvalidRoomDescription = errors.New("room description exceeds 280 characters or contains invalid text")

func ValidRoomID(id string) bool {
	return id != "" && len(id) <= 64 && !strings.ContainsFunc(id, func(r rune) bool {
		return !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '_' || r == '-')
	})
}

func (s *Store) Rooms(ctx context.Context) ([]RoomConfig, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT room_id, display_name, description, password_hash IS NOT NULL, room_id = ?
		FROM room_settings WHERE deleted = 0 ORDER BY room_id = ? DESC, sort_order`, DefaultRoomID, DefaultRoomID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	rooms := []RoomConfig{}
	for rows.Next() {
		var r RoomConfig
		if err := rows.Scan(&r.RoomID, &r.DisplayName, &r.Description, &r.PasswordRequired, &r.IsDefault); err != nil {
			return nil, err
		}
		rooms = append(rooms, r)
	}
	return rooms, rows.Err()
}

func (s *Store) Room(ctx context.Context, id string) (RoomConfig, error) {
	cfg := RoomConfig{RoomID: id}
	if !ValidRoomID(id) {
		return cfg, ErrNotFound
	}
	err := s.db.QueryRowContext(ctx, `
		SELECT display_name, description, password_hash IS NOT NULL, room_id = ?
		FROM room_settings WHERE room_id = ? AND deleted = 0`, DefaultRoomID, id).
		Scan(&cfg.DisplayName, &cfg.Description, &cfg.PasswordRequired, &cfg.IsDefault)
	if errors.Is(err, sql.ErrNoRows) {
		err = ErrNotFound
	}
	return cfg, err
}

func (s *Store) RenameRoom(ctx context.Context, login string, id, name string) (RoomConfig, error) {
	if !ValidRoomID(id) {
		return RoomConfig{}, ErrNotFound
	}
	name = strings.TrimSpace(name)
	if !validName(name) {
		return RoomConfig{}, ErrInvalidName
	}
	result, err := s.adminWrite(ctx, login, "UPDATE room_settings SET display_name = ? WHERE room_id = ? AND deleted = 0", name, id)
	if err = changed(result, err); err != nil {
		return RoomConfig{}, err
	}
	s.changes.StateChanged()
	return s.Room(ctx, id)
}

func (s *Store) CreateRoom(ctx context.Context, login string, name string) (RoomConfig, error) {
	name = strings.TrimSpace(name)
	if !validName(name) {
		return RoomConfig{}, ErrInvalidName
	}
	id := randomID("room_", 18)
	if _, err := s.adminWrite(ctx, login, "INSERT INTO room_settings(room_id,display_name) VALUES(?,?)", id, name); err != nil {
		return RoomConfig{}, err
	}
	s.changes.StateChanged()
	return s.Room(ctx, id)
}

func (s *Store) SetRoomDescription(ctx context.Context, login string, id, description string) (RoomConfig, error) {
	if !ValidRoomID(id) {
		return RoomConfig{}, ErrNotFound
	}
	description = strings.TrimSpace(strings.ReplaceAll(description, "\r\n", "\n"))
	if description == "" {
		description = DefaultRoomDescription
	}
	if !utf8.ValidString(description) || utf8.RuneCountInString(description) > 280 ||
		strings.ContainsFunc(description, func(r rune) bool { return r != '\n' && unicode.IsControl(r) }) {
		return RoomConfig{}, ErrInvalidRoomDescription
	}
	result, err := s.adminWrite(ctx, login, "UPDATE room_settings SET description = ? WHERE room_id = ? AND deleted = 0", description, id)
	if err = changed(result, err); err != nil {
		return RoomConfig{}, err
	}
	s.changes.StateChanged()
	return s.Room(ctx, id)
}

func (s *Store) DeleteRoom(ctx context.Context, login string, id string) error {
	if id == DefaultRoomID {
		return ErrDefaultRoom
	}
	if !ValidRoomID(id) {
		return ErrNotFound
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err = requireAdminSession(ctx, tx, login); err != nil {
		return err
	}
	result, err := tx.ExecContext(ctx, "UPDATE room_settings SET deleted = 1, password_salt = NULL, password_hash = NULL WHERE room_id = ? AND deleted = 0", id)
	if err = changed(result, err); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, "DELETE FROM room_join_reservations WHERE room_id=?", id); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, "DELETE FROM room_admissions WHERE room_id = ?", id); err != nil {
		return err
	}
	return s.commitChange(tx, "room/"+id)
}

func AdmissionIdentity(member Member, entryID string) string {
	return member.ID + "." + member.LoginID + "." + entryID
}

func SplitAdmissionIdentity(identity string) (memberID, loginID, entryID string, ok bool) {
	parts := strings.Split(identity, ".")
	if len(parts) != 3 || parts[0] == "" || parts[1] == "" || !ValidEntryID(parts[2]) {
		return "", "", "", false
	}
	return parts[0], parts[1], parts[2], true
}

func ValidEntryID(id string) bool {
	return validHex(id, 32)
}

// RemoveAdmission ends the selected entry, even if it crossed from
// reservation to admission while the administrator confirmed removal.
func (s *Store) RemoveAdmission(ctx context.Context, admin string, m Member, roomID, entryID string) error {
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err := requireAdminSession(ctx, tx, admin); err != nil {
		return err
	}
	_, err = s.removePlace(ctx, tx, m, roomID, entryID)
	return err
}

const currentAdmission = `
 FROM room_admissions a JOIN members m ON m.id=a.member_id
 WHERE a.member_id=? AND a.login_id=? AND a.entry_id=? AND a.room_id=? AND a.expires_at>?
 AND ` + liveMember

func (s *Store) StreamAdmission(ctx context.Context, m Member, roomID, entryID string) (time.Time, error) {
	now := time.Now().Unix()
	var deadline int64
	err := s.db.QueryRowContext(ctx, "SELECT a.expires_at"+currentAdmission,
		m.ID, m.LoginID, entryID, roomID, now).Scan(&deadline)
	if errors.Is(err, sql.ErrNoRows) {
		err = ErrAdmissionChanged
	}
	return time.Unix(deadline, 0), err
}

type RoomMember struct {
	RoomID      string `cbor:"-"`
	Account     []byte `cbor:"account"`
	EntryID     string `cbor:"entry_id"`
	DisplayName string `cbor:"display_name"`
}

type LobbyRoom struct {
	RoomConfig
	MaxMembers   int          `cbor:"max_members"`
	Members      []RoomMember `cbor:"members"`
	WaitingCount int          `cbor:"waiting_count"`
	HasPlace     bool         `cbor:"has_place"`
}

// Use one SQLite snapshot so promotion cannot count someone twice or miss
// them entirely. Only admitted identities and the viewer's own flag leave SQL.
func (s *Store) LobbyRooms(ctx context.Context, login string) ([]LobbyRoom, error) {
	rows, err := s.db.QueryContext(ctx, `
 WITH waiting AS (
   SELECT a.room_id,count(*) AS n,max(a.login_id=?1) AS mine`+liveReservations+`
   GROUP BY a.room_id
 ), admitted AS (
   SELECT a.room_id,a.rowid AS pos,unhex(m.id) AS account,a.entry_id,m.display_name,a.login_id=?1 AS mine`+liveAdmissions+`
 )
 SELECT r.room_id,r.display_name,r.description,r.password_hash IS NOT NULL,r.room_id=?2,
        coalesce(w.n,0),coalesce(w.mine,0) OR coalesce(p.mine,0),
        p.account,coalesce(p.entry_id,''),coalesce(p.display_name,'')
 FROM room_settings r
 LEFT JOIN waiting w ON w.room_id=r.room_id
 LEFT JOIN admitted p ON p.room_id=r.room_id
 WHERE r.deleted=0 ORDER BY r.room_id=?2 DESC,r.sort_order,p.pos`, login, DefaultRoomID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	rooms := []LobbyRoom{}
	for rows.Next() {
		var r LobbyRoom
		var m RoomMember
		var mine bool
		if err := rows.Scan(&r.RoomID, &r.DisplayName, &r.Description, &r.PasswordRequired, &r.IsDefault,
			&r.WaitingCount, &mine, &m.Account, &m.EntryID, &m.DisplayName); err != nil {
			return nil, err
		}
		if len(rooms) == 0 || rooms[len(rooms)-1].RoomID != r.RoomID {
			r.MaxMembers = MaxRoomMembers
			r.Members = []RoomMember{}
			rooms = append(rooms, r)
		}
		room := &rooms[len(rooms)-1]
		room.HasPlace = room.HasPlace || mine
		if m.EntryID != "" {
			m.RoomID = r.RoomID
			room.Members = append(room.Members, m)
		}
	}
	return rooms, rows.Err()
}

func (s *Store) ActiveRoomMembers(ctx context.Context) ([]RoomMember, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT a.room_id,unhex(m.id),a.entry_id,m.display_name`+liveAdmissions+`
 ORDER BY a.room_id,a.rowid`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	members := []RoomMember{}
	for rows.Next() {
		var m RoomMember
		if err := rows.Scan(&m.RoomID, &m.Account, &m.EntryID, &m.DisplayName); err != nil {
			return nil, err
		}
		members = append(members, m)
	}
	return members, rows.Err()
}
