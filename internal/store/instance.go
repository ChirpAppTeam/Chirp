package store

import (
	"context"
	"database/sql"
	"errors"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
)

type Instance struct {
	Site       identity.Site
	Root       []byte
	Generation int64
}

func (s *Store) Instance(ctx context.Context) (Instance, error) {
	var i Instance
	var sid []byte
	err := s.db.QueryRowContext(ctx, "SELECT sid,origin,root,generation FROM instance WHERE id=1").Scan(&sid, &i.Site.Origin, &i.Root, &i.Generation)
	if err != nil {
		return i, err
	}
	if len(sid) != 32 {
		return i, identity.ErrInvalid
	}
	copy(i.Site.SID[:], sid)
	_, err = i.Site.ExporterContext()
	return i, err
}

// A generation becomes visible only after its complete key directory exists.
func (s *Store) Publish(ctx context.Context, i Instance) error {
	if i.Generation == 1 {
		_, err := s.write(ctx, "INSERT INTO instance VALUES(1,?,?,?,1)", i.Site.SID[:], i.Site.Origin, i.Root)
		return err
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err = changed(tx.ExecContext(ctx, "UPDATE instance SET generation=? WHERE id=1 AND sid=? AND origin=? AND root=? AND generation=?", i.Generation, i.Site.SID[:], i.Site.Origin, i.Root, i.Generation-1)); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, "UPDATE members SET login_id='', login_device=NULL WHERE login_id<>''"); err != nil {
		return err
	}
	if err = tx.Commit(); err == nil {
		s.changes.connectionsReset()
	}
	return err
}

func (s *Store) CurrentGeneration(ctx context.Context, g int64) error {
	var ok bool
	if err := s.db.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM instance WHERE generation=?)", g).Scan(&ok); err != nil {
		return err
	}
	if !ok {
		return errors.New("online key changed, restart chirp")
	}
	return nil
}

// ResetRuntime retires all state tied to the previous serving process in one
// transaction. Opening the database for a CLI command never runs this step.
func (s *Store) ResetRuntime(ctx context.Context) error {
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err := resetAttachmentTransfers(ctx, tx); err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, `UPDATE members SET login_id='', login_device=NULL WHERE login_id<>'';
		UPDATE devices SET claim=NULL,pair_box=NULL WHERE claim IS NOT NULL OR pair_box IS NOT NULL`); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	s.pairUntil.Clear()
	s.logins.Clear()
	s.changes.connectionsReset()
	return nil
}

func missing(err error) error {
	if errors.Is(err, sql.ErrNoRows) {
		return ErrNotFound
	}
	return err
}
