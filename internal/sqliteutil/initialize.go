// Package sqliteutil initializes and validates Chirp's SQLite database.
package sqliteutil

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"time"

	"modernc.org/sqlite"
	sqlite3 "modernc.org/sqlite/lib"
)

// Initialize creates the schema in an empty database or checks that the existing
// database matches it. The caller configures BEGIN IMMEDIATE to serialize first
// opens and supplies a check for required rows in the same transaction.
func Initialize(ctx context.Context, db *sql.DB, schema string, check func(context.Context, *sql.Tx) error) error {
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()

	var empty bool
	var version, appID int
	err = tx.QueryRowContext(ctx, `SELECT NOT EXISTS(SELECT 1 FROM sqlite_schema), user_version, application_id
		FROM pragma_user_version, pragma_application_id`).Scan(&empty, &version, &appID)
	if err != nil {
		return err
	}
	if appID != 0 {
		return fmt.Errorf("unrecognized SQLite application ID %d", appID)
	}
	if empty && version == 0 {
		if _, err := tx.ExecContext(ctx, schema); err != nil {
			return fmt.Errorf("create SQLite schema: %w", err)
		}
	} else if err := checkLayout(ctx, tx, schema, version); err != nil {
		return err
	}
	if err := check(ctx, tx); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	// Journal mode is persistent. Changing it earlier would modify rejected files.
	return enableWAL(ctx, db)
}

func checkLayout(ctx context.Context, tx *sql.Tx, schema string, version int) error {
	// SQLite parses the same embedded DDL used at creation, including trigger
	// bodies and constraints. No DDL is run against the existing file.
	ref, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		return err
	}
	defer ref.Close()
	ref.SetMaxOpenConns(1)
	if _, err := ref.ExecContext(ctx, schema); err != nil {
		return err
	}
	var expectedVersion int
	if err := ref.QueryRowContext(ctx, "PRAGMA user_version").Scan(&expectedVersion); err != nil {
		return err
	}
	if version != expectedVersion {
		return fmt.Errorf("unsupported SQLite schema %d, expected %d or an empty database", version, expectedVersion)
	}
	// Compare object names, types and definitions. Ignore SQLite's own indexes
	// and statistics, and normalize line endings from Windows checkouts.
	const definitions = `SELECT json_group_array(
		json_array(type, name, tbl_name, replace(sql, char(13)||char(10), char(10))) ORDER BY type, name)
		FROM sqlite_schema WHERE name NOT GLOB 'sqlite_*'`
	var expected, actual string
	if err := ref.QueryRowContext(ctx, definitions).Scan(&expected); err != nil {
		return err
	}
	if err := tx.QueryRowContext(ctx, definitions).Scan(&actual); err != nil {
		return err
	}
	if expected != actual {
		return fmt.Errorf("SQLite database structure does not match schema %d", expectedVersion)
	}
	return nil
}

// Concurrent first opens can race while switching journal mode. Only this
// idempotent statement is retried, within Initialize's deadline.
func enableWAL(ctx context.Context, db *sql.DB) error {
	for {
		var mode string
		err := db.QueryRowContext(ctx, "PRAGMA journal_mode=WAL").Scan(&mode)
		if err == nil {
			if mode != "wal" {
				return fmt.Errorf("SQLite WAL mode is required, got %q", mode)
			}
			return nil
		}
		e, ok := errors.AsType[*sqlite.Error](err)
		if !ok || e.Code()&0xff != sqlite3.SQLITE_BUSY {
			return fmt.Errorf("enable SQLite WAL: %w", err)
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(20 * time.Millisecond):
		}
	}
}
