package main

import (
	"bytes"
	"context"
	"crypto/sha512"
	"database/sql"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/testdb"
)

func TestServeRecoversOnlyAfterStartupChecks(t *testing.T) {
	t.Chdir(t.TempDir())
	t.Setenv("CHIRP_DATABASE_PATH", "data/chirp.db")
	t.Setenv("CHIRP_LISTEN_ADDR", "127.0.0.1:0")
	t.Setenv("CHIRP_LOG_LEVEL", "info")
	t.Setenv("CHIRP_ROOM_WAIT_IDLE", "")
	t.Setenv("CHIRP_ROOM_WAIT_BUILD", "")
	command(t, true, "a strong offline password", "init", "--origin", "https://fixture.test:443")
	ctx := t.Context()
	db, err := store.Open(ctx, "data/chirp.db")
	ok(t, err)
	defer db.Close()
	raw, err := sql.Open("sqlite", db.Path())
	ok(t, err)
	defer raw.Close()
	const room = store.DefaultRoomID
	join := func(login string) (store.Member, string) {
		testdb.SeedLogin(t, raw, strings.Repeat(login, 64), login)
		m, err := db.Current(ctx, login)
		ok(t, err)
		entry, err := db.Reserve(ctx, m, room, 0)
		ok(t, err)
		places, err := db.Places(ctx, room)
		ok(t, err)
		ok(t, db.AdmitRound(ctx, room, places, time.Now().Add(time.Minute)))
		return m, entry
	}
	owner, entry := join("a")
	peer, recipient := join("b")
	id := strings.Repeat("f", 32)
	ciphertext := bytes.Repeat([]byte{0xa7}, 64)
	digest := fmt.Sprintf("%x", sha512.Sum384(ciphertext))
	a, err := db.CreateAttachment(ctx, owner, room, entry, id, 64, digest, map[string]store.AttachmentRecipient{
		store.AdmissionIdentity(peer, recipient): {Device: peer.Device, Online: true},
	}, time.Now().Add(time.Minute))
	ok(t, err)
	dir := filepath.Join("data", "attachments", id)
	ok(t, os.MkdirAll(dir, 0700))
	file := filepath.Join(dir, "ciphertext")
	ok(t, os.WriteFile(file, ciphertext, 0600))
	_, err = db.AdvanceAttachment(ctx, a, digest)
	ok(t, err)

	checkState := func(t *testing.T, logins, admitted, uploading, pending int) {
		t.Helper()
		var l, a, u, p int
		ok(t, raw.QueryRow(`SELECT (SELECT count(*) FROM members WHERE login_id<>''),
			(SELECT count(*) FROM room_admissions), (SELECT count(*) FROM room_attachments WHERE state='uploading' AND uploaded_chunks=1),
			(SELECT count(*) FROM attachment_recipients WHERE state='pending')`).Scan(&l, &a, &u, &p))
		if l != logins || a != admitted || u != uploading || p != pending {
			t.Fatalf("unexpected runtime state: logins %d, admissions %d, uploads %d, pending %d", l, a, u, p)
		}
		if uploading != 0 && !bytes.Equal(read(t, file), ciphertext) {
			t.Fatal("failed startup changed the ciphertext")
		}
	}
	t.Run("bad log level", func(t *testing.T) {
		t.Setenv("CHIRP_LOG_LEVEL", "invalid")
		command(t, false, "", "serve")
		checkState(t, 2, 2, 1, 1)
	})
	t.Run("busy address", func(t *testing.T) {
		l, err := net.Listen("tcp", "127.0.0.1:0")
		ok(t, err)
		defer l.Close()
		t.Setenv("CHIRP_LISTEN_ADDR", l.Addr().String())
		err = serve(t.Context(), db)
		var op *net.OpError
		if !errors.As(err, &op) || op.Op != "listen" {
			t.Fatal("expected a listen failure", err)
		}
		checkState(t, 2, 2, 1, 1)
	})
	t.Run("same directory other port", func(t *testing.T) {
		lock, err := lockDataDir("data")
		ok(t, err)
		defer lock.Close()
		command(t, true, "", "invite")
		ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second)
		defer cancel()
		if err = serve(ctx, db); err == nil || !strings.Contains(err.Error(), "lock data directory") {
			t.Fatal("second serve was not excluded", err)
		}
		checkState(t, 2, 2, 1, 1)
	})
	t.Run("invalid room configuration", func(t *testing.T) {
		t.Setenv("CHIRP_ROOM_WAIT_IDLE", "invalid")
		command(t, false, "", "serve")
		checkState(t, 2, 2, 1, 1)
	})
	t.Run("recovery rollback", func(t *testing.T) {
		_, err := raw.Exec("CREATE TRIGGER fail_reset BEFORE UPDATE OF login_id ON members BEGIN SELECT RAISE(ABORT, 'interrupted reset'); END")
		ok(t, err)
		err = serve(t.Context(), db)
		if err == nil || !strings.Contains(err.Error(), "interrupted reset") {
			t.Fatal("expected reset failure", err)
		}
		_, err = raw.Exec("DROP TRIGGER fail_reset")
		ok(t, err)
		checkState(t, 2, 2, 1, 1)
	})
	t.Run("normal restart", func(t *testing.T) {
		ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
		defer cancel()
		done := make(chan error, 1)
		go func() { done <- serve(ctx, db) }()
		for {
			if _, err := os.Stat(file); errors.Is(err, os.ErrNotExist) {
				break
			}
			select {
			case err := <-done:
				t.Fatal("server exited before recovery", err)
			case <-time.After(10 * time.Millisecond):
			}
		}
		cancel()
		ok(t, <-done)
		checkState(t, 0, 0, 0, 0)
		logs, err := filepath.Glob("log/chirp-*.log")
		ok(t, err)
		var output []byte
		for _, path := range logs {
			output = append(output, read(t, path)...)
		}
		for _, want := range []string{`"event":"service.failed"`, `"operation":"listen"`, `"operation":"gateway.initialize"`, `"event":"attachment.reclaimed"`} {
			if !bytes.Contains(output, []byte(want)) {
				t.Errorf("configured application log missing %s", want)
			}
		}
		if bytes.Contains(output, []byte("interrupted reset")) {
			t.Error("database error text included in application log")
		}
	})
}
