package store

import (
	"context"
	"errors"
	"time"
)

var (
	ErrMaintenance   = errors.New("maintenance in progress")
	ErrWindowChanged = errors.New("maintenance settings changed")
	ErrWindowInvalid = errors.New("invalid maintenance duration or revision")
)

// DeadlineAt is a reminder for the operator. Neither the clock nor a restart
// can end a call, reopen admissions, or mark deployment complete.
type MaintenanceWindow struct {
	Revision   int64 `cbor:"revision"`
	Active     bool  `cbor:"active"`
	StartedAt  int64 `cbor:"started_at"`
	DeadlineAt int64 `cbor:"deadline_at"`
}

func readWindow(ctx context.Context, q rowReader) (MaintenanceWindow, error) {
	var w MaintenanceWindow
	err := q.QueryRowContext(ctx, "SELECT revision, started_at, deadline_at FROM maintenance_window WHERE id=1").Scan(&w.Revision, &w.StartedAt, &w.DeadlineAt)
	w.Active = w.StartedAt != 0
	return w, err
}

func (s *Store) Maintenance(ctx context.Context) (MaintenanceWindow, error) {
	return readWindow(ctx, s.db)
}

// Call inside the same IMMEDIATE transaction that grants new work.
func allowNewWork(ctx context.Context, q rowReader) error {
	w, err := readWindow(ctx, q)
	if err != nil {
		return err
	}
	if w.Active {
		return ErrMaintenance
	}
	return nil
}

// SetMaintenance serializes the gate with admissions and file reservations.
// A stale tab cannot cancel or extend a newer window. Zero explicitly reopens.
func (s *Store) SetMaintenance(ctx context.Context, adminSession string, revision int64, minutes int) (MaintenanceWindow, error) {
	var zero MaintenanceWindow
	if revision < 0 || minutes < 0 || minutes > 1440 {
		return zero, ErrWindowInvalid
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return zero, err
	}
	defer tx.Rollback()
	if err := requireAdminSession(ctx, tx, adminSession); err != nil {
		return zero, err
	}
	w, err := readWindow(ctx, tx)
	if err != nil {
		return zero, err
	}
	if w.Revision != revision {
		return zero, ErrWindowChanged
	}
	if minutes == 0 {
		w.StartedAt, w.DeadlineAt = 0, 0
	} else {
		now := time.Now().Unix()
		if !w.Active {
			w.StartedAt = now
		}
		w.DeadlineAt = now + int64(minutes)*60
		// Never revive a pre-maintenance candidate when the operator reopens.
		if _, err = tx.ExecContext(ctx, "DELETE FROM room_join_reservations"); err != nil {
			return zero, err
		}
	}
	w.Active = minutes != 0
	w.Revision++
	if _, err = tx.ExecContext(ctx, "UPDATE maintenance_window SET revision=?,started_at=?,deadline_at=? WHERE id=1", w.Revision, w.StartedAt, w.DeadlineAt); err != nil {
		return zero, err
	}
	if err = tx.Commit(); err != nil {
		return zero, err
	}
	s.changes.mu.Lock()
	invalidate(&s.changes.state)
	invalidate(&s.changes.admissions)
	s.changes.mu.Unlock()
	return w, nil
}
