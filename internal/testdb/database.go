// Package testdb creates an isolated, on-disk SQLite database per test.
package testdb

import (
	"database/sql"
	"net/url"
	"path/filepath"
	"testing"

	_ "modernc.org/sqlite"
)

func Path(t testing.TB) string {
	t.Helper()
	return filepath.Join(t.TempDir(), "chirp.db")
}

// SeedLogin installs a synthetic signed-in member for transport/storage tests.
// Tests of registration and login use the actual application protocol.
func SeedLogin(t testing.TB, db *sql.DB, account, login string) {
	t.Helper()
	if _, err := db.Exec("INSERT INTO members(id,root,display_name,display_name_key,active) VALUES(?,randomblob(2592),?,?,1)", account, login, login); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec("INSERT INTO devices(member_id,id,cert,login_key) VALUES(?,randomblob(32),randomblob(42),randomblob(1568))", account); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec("UPDATE members SET login_id=?,login_device=(SELECT id FROM devices WHERE member_id=?) WHERE id=?", login, account, account); err != nil {
		t.Fatal(err)
	}
}

// SeedRooms supplies explicit multi-room fixtures; production initializes only
// the default room. Call after store.Open has initialized the test schema.
func SeedRooms(t *testing.T, path string) {
	t.Helper()
	u := url.URL{Scheme: "file", Host: "localhost", Path: filepath.ToSlash(path), RawQuery: "_pragma=busy_timeout(10000)&_pragma=foreign_keys(ON)"}
	db, err := sql.Open("sqlite", u.String())
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	for _, id := range []string{"room-2", "room-3", "room-4", "room-5"} {
		if _, err := db.Exec("INSERT INTO room_settings(room_id,display_name) VALUES(?,?) ON CONFLICT(room_id) DO NOTHING", id, id); err != nil {
			t.Fatal(err)
		}
	}
}
