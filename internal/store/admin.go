package store

import (
	"context"
	"database/sql"
)

func (s *Store) adminWrite(ctx context.Context, login, query string, args ...any) (sql.Result, error) {
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	if err = requireAdminSession(ctx, tx, login); err != nil {
		return nil, err
	}
	r, err := tx.ExecContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	return r, tx.Commit()
}

func (s *Store) Registration(ctx context.Context) (bool, error) {
	var open bool
	err := s.db.QueryRowContext(ctx, "SELECT NOT closed FROM registration_settings WHERE id=1").Scan(&open)
	return open, err
}

func (s *Store) SetRegistration(ctx context.Context, login string, open bool) error {
	return changed(s.adminWrite(ctx, login, "UPDATE registration_settings SET closed=? WHERE id=1", !open))
}
