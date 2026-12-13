package store

import (
	"context"
	"database/sql"
	"errors"
	"time"
)

// The SFU sees a new random identity for each admission. Keep the mapping so a
// process restart can still complete a previously committed removal.
func (s *Store) MediaAlias(ctx context.Context, m Member, room, entry string) (string, error) {
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	var ok bool
	if err = tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1"+currentAdmission+")", m.ID, m.LoginID, entry, room, time.Now().Unix()).Scan(&ok); err != nil {
		return "", err
	}
	if !ok {
		return "", ErrAdmissionChanged
	}
	if _, err = tx.ExecContext(ctx, "INSERT INTO room_media_aliases(entry_id,alias) VALUES(?,?) ON CONFLICT(entry_id) DO NOTHING", entry, randomEntry()); err != nil {
		return "", err
	}
	var alias string
	if err = tx.QueryRowContext(ctx, "SELECT alias FROM room_media_aliases WHERE entry_id=?", entry).Scan(&alias); err != nil {
		return "", err
	}
	return alias, s.commitChange(tx, "room/"+room)
}

// A single worker owns retry timing. Only the queue itself needs to survive
// a restart. Each pass starts after the last attempted row, even on timeout.
type MediaCleanup struct {
	store  *Store
	remove func(context.Context, string, string) error
	after  int64
	failed map[string]mediaRetry
}

type mediaRetry struct {
	since, next time.Time
	err         error
}

func (s *Store) MediaCleanup(remove func(context.Context, string, string) error) *MediaCleanup {
	return &MediaCleanup{store: s, remove: remove, failed: make(map[string]mediaRetry)}
}

// Drain returns the remaining queue size and the age of the oldest observed
// failure. A failed removal cannot prevent another admission from being cleaned.
func (q *MediaCleanup) Drain(ctx context.Context) (int, time.Duration, error) {
	type task struct {
		row         int64
		entry, room string
		alias       sql.NullString
	}
	rows, err := q.store.db.QueryContext(ctx, `SELECT rowid,entry_id,room_id,alias,count(*) OVER ()
		FROM session_cleanup ORDER BY rowid<=?,rowid LIMIT ?`, q.after, expiryBatchSize)
	if err != nil {
		return 0, 0, err
	}
	var batch []task
	var pending int
	for rows.Next() {
		var item task
		if err := rows.Scan(&item.row, &item.entry, &item.room, &item.alias, &pending); err != nil {
			rows.Close()
			return 0, 0, err
		}
		batch = append(batch, item)
	}
	// Release the read snapshot and connection before the first network call.
	if err := errors.Join(rows.Err(), rows.Close()); err != nil {
		return 0, 0, err
	}
	for _, item := range batch {
		if ctx.Err() != nil {
			break
		}
		q.after = item.row
		retry := q.failed[item.entry]
		if time.Now().Before(retry.next) {
			continue
		}
		var err error
		if item.alias.Valid {
			call, cancel := context.WithTimeout(ctx, time.Second)
			err = q.remove(call, item.room, item.alias.String)
			cancel()
		}
		if err == nil {
			_, err = q.store.write(ctx, "DELETE FROM session_cleanup WHERE entry_id=?", item.entry)
		}
		if err != nil {
			if retry.since.IsZero() {
				retry.since = time.Now()
			}
			retry.next, retry.err = time.Now().Add(5*time.Second), err
			q.failed[item.entry] = retry
			continue
		}
		delete(q.failed, item.entry)
		pending--
	}
	if pending == 0 {
		// A previous DELETE may have committed despite a lost result.
		clear(q.failed)
		return 0, 0, nil
	}
	var age time.Duration
	err = ctx.Err()
	now := time.Now()
	for _, retry := range q.failed {
		if elapsed := now.Sub(retry.since); elapsed >= age {
			age, err = elapsed, retry.err
		}
	}
	return pending, age, err
}
