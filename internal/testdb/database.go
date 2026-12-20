// Package testdb creates an isolated, on-disk SQLite database per test.
package testdb

import (
	"database/sql"
	"path/filepath"
	"testing"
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
