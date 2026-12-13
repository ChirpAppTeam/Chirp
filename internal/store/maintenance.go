package store

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/logging"
)

const expiryBatchSize = 128
const walRetentionBytes = 16 << 20

// Expiry removes delivery data only. A device may already have saved its
// keys and can log in later. Retry failed writes on the next maintenance pass.
func (s *Store) prunePairings(ctx context.Context, now time.Time) error {
	var err error
	s.pairUntil.Range(func(key, value any) bool {
		if now.Before(value.(time.Time)) {
			return true
		}
		digest := key.([48]byte)
		_, err = s.write(ctx, "UPDATE devices SET claim=NULL,pair_box=NULL WHERE claim=?", digest[:])
		if err != nil {
			return false
		}
		s.pairUntil.Delete(digest)
		return true
	})
	return err
}

func (s *Store) pruneExpired(ctx context.Context) (bool, error) {
	var expired bool
	err := s.db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM room_admissions WHERE expires_at<=unixepoch())
	OR EXISTS(SELECT 1 FROM room_join_reservations WHERE expires_at<=unixepoch())`).Scan(&expired)
	if err != nil || !expired {
		return false, err
	}
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	cutoff := time.Now().Unix()
	var more bool
	for _, table := range [...]string{"room_admissions", "room_join_reservations"} {
		query := "DELETE FROM " + table + " WHERE rowid IN (SELECT rowid FROM " + table + " WHERE expires_at <= ? ORDER BY expires_at LIMIT ?)"
		result, err := tx.ExecContext(ctx, query, cutoff, expiryBatchSize)
		if err != nil {
			return false, fmt.Errorf("prune %s: %w", table, err)
		}
		n, err := result.RowsAffected()
		if err != nil {
			return false, err
		}
		more = more || n == expiryBatchSize
	}
	if err := tx.Commit(); err != nil {
		return false, err
	}
	s.changes.mu.Lock()
	invalidate(&s.changes.state)
	invalidate(&s.changes.admissions)
	s.changes.mu.Unlock()
	return more, nil
}

type walCheckpoint struct {
	busy, frames, checkpointed int
}

func (s *Store) maintainSQLite(ctx context.Context) (walCheckpoint, error) {
	var wal walCheckpoint
	// A pooled connection might not have observed the foreground query plans.
	if _, err := s.db.ExecContext(ctx, "PRAGMA main.optimize(0x10002)"); err != nil {
		return wal, fmt.Errorf("optimize: %w", err)
	}
	err := s.db.QueryRowContext(ctx, "PRAGMA main.wal_checkpoint(PASSIVE)").Scan(&wal.busy, &wal.frames, &wal.checkpointed)
	return wal, err
}

// MonitorMaintenance runs only with the serving application. Each round is
// bounded and stops before the caller closes the business database.
func (s *Store) MonitorMaintenance(ctx context.Context, logger *slog.Logger) {
	logger = logger.With("module", "database")
	prune := logging.FailureTracker{Logger: logger, Event: "database.prune"}
	upkeep := logging.FailureTracker{Logger: logger, Event: "database.maintenance"}
	cleanup := time.NewTimer(0)
	defer cleanup.Stop()
	checkpoint := time.NewTimer(0)
	defer checkpoint.Stop()
	for ctx.Err() == nil {
		select {
		case <-ctx.Done():
			return
		case <-cleanup.C:
			work, cancel := context.WithTimeout(ctx, 3*time.Second)
			more, err := s.pruneExpired(work)
			err = errors.Join(err, s.prunePairings(work, time.Now()))
			cancel()
			prune.Observe(ctx, err)
			delay := RoomHeartbeat
			if err == nil && more {
				delay = 0
			}
			cleanup.Reset(delay)
		case <-checkpoint.C:
			work, cancel := context.WithTimeout(ctx, 3*time.Second)
			wal, err := s.maintainSQLite(work)
			cancel()
			upkeep.Observe(ctx, err)
			if err == nil && (wal.busy != 0 || wal.frames > wal.checkpointed) {
				logger.InfoContext(ctx, "SQLite checkpoint deferred remaining frames", "event", "database.checkpoint_pending",
					"wal_frames", wal.frames, "checkpointed_frames", wal.checkpointed)
			}
			checkpoint.Reset(time.Hour)
		}
	}
}
