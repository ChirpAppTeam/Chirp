package store

import (
	"context"
	"crypto/sha512"
	"database/sql"
	"encoding/hex"
	"errors"
	"time"
)

const MaxAvatarBytes = 240 << 10 // Same PNG limit in both directions, below the 256 KiB CBOR limit.

var ErrProfileSessionChanged = errors.New("profile login is no longer current")

// MemberProfile contains display data only. Avatar bytes never enter member,
// session, room directory, or cryptographic membership responses.
type MemberProfile struct {
	ID              []byte `cbor:"account"`
	DisplayName     string `cbor:"display_name"`
	ProfileRevision int64  `cbor:"profile_revision"`
	AvatarRevision  string `cbor:"avatar_revision,omitempty"`
}

const profileSelect = "SELECT unhex(m.id), m.display_name, m.profile_revision, COALESCE(a.revision, '') FROM members m LEFT JOIN member_avatars a ON a.member_id = m.id"

func scanProfile(row *sql.Row) (MemberProfile, error) {
	var p MemberProfile
	err := row.Scan(&p.ID, &p.DisplayName, &p.ProfileRevision, &p.AvatarRevision)
	if errors.Is(err, sql.ErrNoRows) {
		err = ErrNotFound
	}
	return p, err
}

func (s *Store) MemberProfile(ctx context.Context, id string) (MemberProfile, error) {
	return scanProfile(s.db.QueryRowContext(ctx, profileSelect+" WHERE m.id = ? AND m.enabled = 1", id))
}

func (s *Store) MemberProfiles(ctx context.Context) ([]MemberProfile, error) {
	rows, err := s.db.QueryContext(ctx, profileSelect+" WHERE m.enabled = 1 AND m.active ORDER BY m.id")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	profiles := []MemberProfile{}
	for rows.Next() {
		var p MemberProfile
		if err := rows.Scan(&p.ID, &p.DisplayName, &p.ProfileRevision, &p.AvatarRevision); err != nil {
			return nil, err
		}
		profiles = append(profiles, p)
	}
	return profiles, rows.Err()
}

func (s *Store) MemberAvatar(ctx context.Context, id, revision string) ([]byte, error) {
	var data []byte
	err := s.db.QueryRowContext(ctx, "SELECT a.image_data FROM member_avatars a JOIN members m ON m.id = a.member_id WHERE a.member_id = ? AND a.revision = ? AND m.enabled = 1", id, revision).Scan(&data)
	if errors.Is(err, sql.ErrNoRows) {
		err = ErrNotFound
	}
	return data, err
}

func (s *Store) UpdateOwnDisplayName(ctx context.Context, member Member, name string) (MemberProfile, error) {
	requested, err := parseNickname(name)
	if err != nil {
		return MemberProfile{}, err
	}
	return s.updateOwnProfile(ctx, member, func(tx *sql.Tx) error {
		return setNickname(ctx, tx, member.ID, requested)
	})
}

func (s *Store) ResetDisplayName(ctx context.Context, login, id string) (MemberProfile, error) {
	return s.updateProfile(ctx, id, func(tx *sql.Tx) error {
		if err := requireAdminSession(ctx, tx, login); err != nil {
			return err
		}
		return setNickname(ctx, tx, id, nickname{})
	})
}

func setNickname(ctx context.Context, tx *sql.Tx, id string, requested nickname) error {
	n, err := availableNickname(ctx, tx, id, requested)
	if err != nil {
		return err
	}
	return changed(tx.ExecContext(ctx, "UPDATE members SET display_name=?, display_name_key=? WHERE id=?", n.name, n.key, id))
}

// data is the validated, re-encoded PNG produced by the HTTP image processor.
func (s *Store) SetOwnAvatar(ctx context.Context, member Member, data []byte) (MemberProfile, error) {
	if len(data) == 0 || len(data) > MaxAvatarBytes {
		return MemberProfile{}, errors.New("invalid normalized avatar size")
	}
	hash := sha512.Sum384(data)
	revision := hex.EncodeToString(hash[:])
	return s.updateOwnProfile(ctx, member, func(tx *sql.Tx) error {
		_, err := tx.ExecContext(ctx, "INSERT INTO member_avatars(member_id, image_data, revision) VALUES(?, ?, ?) ON CONFLICT(member_id) DO UPDATE SET image_data = excluded.image_data, revision = excluded.revision", member.ID, data, revision)
		return err
	})
}

func (s *Store) DeleteOwnAvatar(ctx context.Context, member Member) (MemberProfile, error) {
	return s.updateOwnProfile(ctx, member, func(tx *sql.Tx) error {
		_, err := tx.ExecContext(ctx, "DELETE FROM member_avatars WHERE member_id = ?", member.ID)
		return err
	})
}

func (s *Store) updateOwnProfile(ctx context.Context, member Member, update func(*sql.Tx) error) (MemberProfile, error) {
	return s.updateProfile(ctx, member.ID, func(tx *sql.Tx) error {
		// A profile write may outlive logout, disable or another device taking over.
		currentMember, err := current(ctx, tx, member.LoginID)
		if err != nil && !errors.Is(err, ErrDenied) {
			return err
		}
		if err != nil || currentMember.ID != member.ID {
			return ErrProfileSessionChanged
		}
		return update(tx)
	})
}

func (s *Store) updateProfile(ctx context.Context, id string, update func(*sql.Tx) error) (MemberProfile, error) {
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return MemberProfile{}, err
	}
	defer tx.Rollback()
	if err := update(tx); err != nil {
		return MemberProfile{}, err
	}
	if _, err := tx.ExecContext(ctx, "UPDATE members SET profile_revision = profile_revision + 1, updated_at = ? WHERE id = ?", time.Now().UTC().Format(time.RFC3339), id); err != nil {
		return MemberProfile{}, err
	}
	p, err := scanProfile(tx.QueryRowContext(ctx, profileSelect+" WHERE m.id = ?", id))
	if err != nil {
		return p, err
	}
	return p, s.commitChange(tx, "")
}
