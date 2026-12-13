package store

import (
	"context"
	"database/sql"
	"errors"
)

// checkSettings verifies required rows without restoring defaults over operator choices.
func checkSettings(ctx context.Context, tx *sql.Tx) error {
	var complete bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM registration_settings WHERE id=1)
		AND EXISTS(SELECT 1 FROM maintenance_window WHERE id=1)
		AND EXISTS(SELECT 1 FROM room_settings WHERE room_id=? AND deleted=0)
		AND NOT EXISTS(SELECT 1 FROM pragma_foreign_key_check)`, DefaultRoomID).Scan(&complete)
	if err != nil {
		return err
	}
	if !complete {
		return errors.New("missing required business database settings")
	}
	return nil
}

type rowReader interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}
