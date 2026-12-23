package store

import (
	"bytes"
	"context"
	"database/sql"
	"errors"

	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/testdb"
)

func TestOpenRejectsUnsupportedAndIncompleteDatabasesWithoutWriting(t *testing.T) {
	for name, ddl := range map[string]string{
		"unrelated":               "CREATE TABLE other(data); INSERT INTO other VALUES('keep')",
		"other application":       "PRAGMA application_id=37",
		"other version marker":    "PRAGMA user_version=1",
		"unversioned":             schemaDDL,
		"V5":                      "CREATE TABLE passkey_accounts(id TEXT); INSERT INTO passkey_accounts VALUES ('preserve'); PRAGMA user_version=26",
		"previous":                schemaSQL + "PRAGMA user_version=101",
		"future":                  schemaSQL + "PRAGMA user_version=103",
		"missing table":           schemaSQL + "DROP TABLE account_sync",
		"missing index":           schemaSQL + "DROP INDEX revoked_device",
		"missing trigger":         schemaSQL + "DROP TRIGGER no_unrevoke",
		"missing erase trigger":   schemaSQL + "DROP TRIGGER erase_member",
		"missing cleanup trigger": schemaSQL + "DROP TRIGGER queue_cleanup",
		"unknown table":           schemaSQL + "CREATE TABLE extra(data)",
		"unexpected constraint":   strings.Replace(schemaSQL, "length(sid)=32", "length(sid)=31", 1),
		"missing setting":         schemaSQL + "DELETE FROM registration_settings",
		"missing maintenance":     schemaSQL + "DELETE FROM maintenance_window",
		"missing default room":    schemaSQL + "DELETE FROM room_settings",
	} {
		t.Run(name, func(t *testing.T) {
			path := testdb.Path(t)
			db, err := sql.Open("sqlite", path)
			if err != nil {
				t.Fatal(err)
			}
			if _, err := db.ExecContext(t.Context(), ddl); err != nil {
				db.Close()
				t.Fatal(err)
			}
			if err := db.Close(); err != nil {
				t.Fatal(err)
			}
			before, err := os.ReadFile(path)
			if err != nil {
				t.Fatal(err)
			}
			if s, err := Open(t.Context(), path); err == nil {
				s.Close()
				t.Fatal("invalid schema accepted")
			}
			after, err := os.ReadFile(path)
			if err != nil || !bytes.Equal(before, after) {
				t.Fatal("rejected database changed", err)
			}
		})
	}
}

func TestSQLiteOpensEscapedDatabasePath(t *testing.T) {
	path := filepath.Join(t.TempDir(), "Chirp 数据 # 100%.db")
	s, err := Open(context.Background(), path)
	if err != nil {
		t.Fatal(err)
	}
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(string(data), "SQLite format 3\x00") {
		t.Fatal("SQLite initialized a different file")
	}
}

func TestConcurrentInitializationAndRestart(t *testing.T) {
	dsn := testdb.Path(t)
	var group sync.WaitGroup
	for range 6 {
		group.Go(func() {
			s, err := Open(context.Background(), dsn)
			if err != nil {
				t.Error(err)
				return
			}
			defer s.Close()
			var version int
			if err := s.db.QueryRow("PRAGMA user_version").Scan(&version); err != nil || version != SchemaVersion {
				t.Errorf("wrong schema version: got %d, error=%v", version, err)
			}
		})
	}
	group.Wait()
}

func TestSQLitePragmasOnEveryConnection(t *testing.T) {
	s := openTestStore(t)
	ctx := context.Background()
	for range 2 {
		var connections []*sql.Conn
		for range 4 {
			conn, err := s.db.Conn(ctx)
			if err != nil {
				t.Fatal(err)
			}
			connections = append(connections, conn)
			for pragma, want := range map[string]string{
				"journal_mode": "wal", "foreign_keys": "1", "busy_timeout": "10000", "synchronous": "2", "locking_mode": "normal",
				"journal_size_limit": strconv.Itoa(walRetentionBytes), "wal_autocheckpoint": "1000", "secure_delete": "1",
			} {
				var got string
				if err := conn.QueryRowContext(ctx, "PRAGMA "+pragma).Scan(&got); err != nil || got != want {
					t.Errorf("%s = %s, want %s: %v", pragma, got, want, err)
				}
			}
			if _, err := conn.ExecContext(ctx, "INSERT INTO account_sync VALUES(?,1,zeroblob(28))", "missing"); err == nil {
				t.Error("foreign key violation accepted")
			}
		}
		// Force fresh physical connections for the second pass.
		s.db.SetMaxIdleConns(0)
		for _, conn := range connections {
			conn.Close()
		}
		s.db.SetMaxIdleConns(4)
	}
}

func TestSQLiteWaitingWriterHonorsCancellation(t *testing.T) {
	ctx := context.Background()
	s := openTestStore(t)
	tx, err := s.beginWrite(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	waitCtx, cancel := context.WithTimeout(ctx, 100*time.Millisecond)
	defer cancel()
	started := time.Now()
	err = s.write(waitCtx, "UPDATE registration_settings SET closed=1")
	if !errors.Is(err, context.DeadlineExceeded) || time.Since(started) > 2*time.Second {
		t.Fatal("waiting writer did not honor cancellation", time.Since(started), err)
	}
	if err := tx.Rollback(); err != nil {
		t.Fatal(err)
	}
	if err := s.write(ctx, "UPDATE registration_settings SET closed=0"); err != nil {
		t.Fatal("cancellation leaked a transaction or connection", err)
	}
}

func openTestStore(t *testing.T) *Store {
	t.Helper()
	s, err := Open(t.Context(), testdb.Path(t))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := s.Close(); err != nil {
			t.Error(err)
		}
	})
	return s
}
