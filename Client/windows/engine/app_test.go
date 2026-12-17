//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"image"
	"image/png"
	"io"
	"os"
	"path/filepath"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
)

func testApplication(t *testing.T, g *fixture) *application {
	e := newApplication(t.TempDir(), testProtection, func(string, any) {})
	e.clock = fixtureClock()
	e.transport = g.transport
	e.media = func() roomMedia { return nil }
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
		defer cancel()
		e.disconnect(ctx, true)
		if e.v != nil {
			e.v.wipe()
		}
	})
	return e
}
func invoke(t *testing.T, e *application, op string, a arguments) obj {
	t.Helper()
	result, err := e.command(t.Context(), command{1, op, a})
	if err != nil {
		t.Fatalf("%s: %v", op, err)
	}
	if result == nil {
		return nil
	}
	return result.(obj)
}
func activeApp(t *testing.T, f *fixture, owner *login, name string) *application {
	t.Helper()
	e := testApplication(t, f)
	link := authorization.Invite(f.keys.Instance)
	info := invoke(t, e, "inspect", arguments{Link: link})
	if e.t != nil {
		t.Fatal("discovery before site confirmation")
	}
	invoke(t, e, "connect", arguments{Scope: info["scope"].(string)})
	en := invoke(t, e, "prepareIdentity", arguments{Action: "register", Name: name, Secret: password})
	a := arguments{Request: en["request"].(string), Account: en["account"].(string), Device: en["id"].(string), Fingerprint: en["fingerprint"].(string)}
	if _, err := e.command(t.Context(), command{1, "submitIdentity", a}); !errors.Is(err, failure("BACKUP_NOT_CONFIRMED")) {
		t.Fatal("readback bypass", err)
	}
	invoke(t, e, "readBack", arguments{Data: en["data"].([]byte), Request: a.Request, Secret: password})
	invoke(t, e, "submitIdentity", a)
	if receipt := invoke(t, e, "requestAgain", a); receipt["request"] != a.Request {
		t.Fatal("application changed on retry")
	}
	if owner == nil {
		check(t, f.db.Bootstrap(t.Context(), f.keys.Instance.Site, a.Request, a.Fingerprint))
	} else {
		intent, err := owner.prepare(t.Context(), "approve", obj{"request": a.Request, "fingerprint": a.Fingerprint})
		check(t, err)
		check(t, owner.commit(t.Context(), intent))
	}
	invoke(t, e, "login", a)
	return e
}

func TestApplicationRecovery(t *testing.T) {
	g := gateway(t)
	owner := activeApp(t, g, nil, "北海")
	e := testApplication(t, g)
	info := invoke(t, e, "inspect", arguments{Link: authorization.Invite(g.keys.Instance)})
	siteArgs := arguments{Scope: info["scope"].(string)}
	invoke(t, e, "connect", siteArgs)
	en := invoke(t, e, "prepareIdentity", arguments{Action: "register", Name: "Admin", Secret: password})
	sel := arguments{Request: en["request"].(string), Account: en["account"].(string), Device: en["id"].(string), Fingerprint: en["fingerprint"].(string)}
	invoke(t, e, "readBack", arguments{Data: en["data"].([]byte), Request: sel.Request, Secret: password})
	// Lose the connection after the atomic local write but before sending.
	check(t, e.v.stage(*e.site, e.enroll.device, identityReplacement{}))
	reload := func(correctable bool) {
		t.Helper()
		invoke(t, e, "lock", arguments{})
		rows := invoke(t, e, "connect", siteArgs)["accounts"].([]obj)
		if len(rows) != 1 || rows[0]["correctable"] != correctable || rows[0]["fingerprint"] != sel.Fingerprint ||
			rows[0]["request"] != sel.Request || rows[0]["id"] != sel.Device || rows[0]["pending"] != true {
			t.Fatal("lost staged registration")
		}
	}
	retry := func(name string) error {
		a := sel
		a.Name = name
		_, err := e.command(t.Context(), command{1, "requestAgain", a})
		return err
	}
	reload(false)
	if _, err := e.applicationStatus(t.Context(), "requestStatus", sel); !errors.Is(err, failure("APPLICATION_NOT_RECEIVED")) {
		t.Fatal("missing request was reported as a failed login", err)
	}
	if err := retry("南海"); !errors.Is(err, invalid) {
		t.Fatal("edited an ambiguous form", err)
	}
	if err := retry("Admin"); !status(err, 400) || !errors.Is(err, failure("RESERVED_NICKNAME")) {
		t.Fatal("missing explicit form rejection", err)
	}
	reload(true)
	if err := retry("Admin"); !errors.Is(err, invalid) {
		t.Fatal("submitted the same invalid name", err)
	}
	check(t, retry("南海"))
	// A lost reply must not duplicate the server application on reconnect.
	reload(false)
	r := invoke(t, e, "requestAgain", sel)
	if r["name"] != "南海" || r["request"] != sel.Request || r["state"] != "pending" || r["fingerprint"] != sel.Fingerprint {
		t.Fatal("unexpected corrected application")
	}
	if err := e.forgetPending(t.Context(), sel); !errors.Is(err, failure("ACTIVATION_REQUIRED")) {
		t.Fatal("discarded a pending first activation without explicit confirmation", err)
	}
	old := sel
	old.Action = "discard-pending-registration"
	cancelled, cancel := context.WithCancel(t.Context())
	cancel()
	if err := e.forgetPending(cancelled, old); err == nil {
		t.Fatal("discarded registration when the receipt could not be checked")
	}
	adminWrite(t, owner, adminForm{Action: "reject", Request: sel.Request, Fingerprint: sel.Fingerprint})
	r = invoke(t, e, "requestAgain", sel)
	if r["request"] != sel.Request || r["state"] != "rejected" || r["fingerprint"] != sel.Fingerprint || r["name"] != "南海" {
		t.Fatal("resubmission changed a rejected application")
	}
	reload(false)
	if rows := invoke(t, owner, "admin", arguments{})["requests"].([]obj); len(rows) != 0 {
		t.Fatal("rejected request reappeared in the approval queue")
	}
	invoke(t, e, "discardPending", sel)
	en = invoke(t, e, "prepareIdentity", arguments{Action: "register", Name: "南海", Secret: password})
	sel = arguments{Request: en["request"].(string), Account: en["account"].(string), Device: en["id"].(string), Fingerprint: en["fingerprint"].(string)}
	invoke(t, e, "readBack", arguments{Data: en["data"].([]byte), Request: sel.Request, Secret: password})
	invoke(t, e, "submitIdentity", sel)
	if err := e.forgetPending(t.Context(), old); !errors.Is(err, changed) {
		t.Fatal("a stale confirmation targeted a new registration", err)
	}
	// The administrator approves while the discard dialog is open.
	confirmed := sel
	confirmed.Action = "discard-pending-registration"
	adminWrite(t, owner, adminForm{Action: "approve", Request: sel.Request, Fingerprint: sel.Fingerprint})
	if r = invoke(t, e, "requestAgain", sel); r["state"] != "approved" || r["request"] != sel.Request {
		t.Fatal("resubmission changed an approved application")
	}
	if err := e.forgetPending(t.Context(), confirmed); !errors.Is(err, failure("ACTIVATION_REQUIRED")) {
		t.Fatal("discarded an approved first activation", err)
	}
	invoke(t, e, "login", sel)
	if e.l == nil {
		t.Fatal("approved application did not activate")
	}
}

func previewRoom(t *testing.T, a *application, room, entry string) arguments {
	t.Helper()
	end := time.Now().Add(4 * time.Second)
	for time.Now().Before(end) {
		for _, v := range a.l.lobby.Load().Rooms {
			if v.RoomID == room && !v.PasswordRequired {
				attempt := hx(id()[:16])
				p := invoke(t, a, "preflight", arguments{Room: room, Entry: entry, Attempt: attempt, Name: v.DisplayName})
				return arguments{ID: p["id"].(string), Attempt: attempt}
			}
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("missing lobby update")
	return arguments{}
}

func TestDesktopCommands(t *testing.T) {
	f := gateway(t)
	a := activeApp(t, f, nil, "鳴")
	ctx := t.Context()
	if len(invoke(t, a, "admin", arguments{})["rooms"].([]obj)) == 0 {
		t.Fatal("missing default room")
	}
	var avatar bytes.Buffer
	check(t, png.Encode(&avatar, image.NewRGBA(image.Rect(0, 0, 240, 240))))
	prof := invoke(t, a, "profile", arguments{Action: "avatar/set", Data: avatar.Bytes()})
	photo := invoke(t, a, "avatar", arguments{Account: prof["account"].(string), Revision: prof["avatar"].(string)})
	if !validAvatar(photo["data"].([]byte)) {
		t.Fatal("avatar")
	}
	invoke(t, a, "profile", arguments{Action: "avatar/delete"})
	invoke(t, a, "profile", arguments{Action: "name", Name: "青鸟"})
	chal := invoke(t, a, "challenge", arguments{Form: adminForm{Action: "room/create", Name: "Practice"}})
	invoke(t, a, "commit", arguments{ID: chal["id"].(string)})
	var other string
	for _, room := range invoke(t, a, "admin", arguments{})["rooms"].([]obj) {
		if room["name"] == "Practice" {
			other = room["room"].(string)
		}
	}
	if other == "" {
		t.Fatal("missing room")
	}
	join := func(room, entry string) string {
		result := invoke(t, a, "enter", previewRoom(t, a, room, entry))
		current := &roomTest{admission: a.room.Load()}
		current.liveRound(t, 1)
		return result["entry"].(string)
	}
	first := join("friends", "")
	erase := command{1, "erase", arguments{Action: "erase-all-local-identities"}}
	if handled, _ := a.immediate(erase); handled || erase.urgent() {
		t.Fatal("a stale clear command preempted the call")
	}
	if _, err := a.command(ctx, erase); !errors.Is(err, busy) || a.room.Load().ctx.Err() != nil {
		t.Fatal("clear command interrupted the signed-in account")
	}
	p := previewRoom(t, a, other, first)
	chal = invoke(t, a, "challenge", arguments{Form: adminForm{Action: "room/password", Room: other, Password: "synthetic-room-passphrase"}})
	invoke(t, a, "commit", arguments{ID: chal["id"].(string)})
	if _, err := a.command(ctx, command{1, "enter", p}); err == nil || a.room.Load() == nil || a.room.Load().entry != first {
		t.Fatal("password changed after preflight")
	}
	chal = invoke(t, a, "challenge", arguments{Form: adminForm{Action: "room/clear-password", Room: other}})
	invoke(t, a, "commit", arguments{ID: chal["id"].(string)})
	second := join(other, first)
	if second == first || a.room.Load().viewData()["muted"] != true {
		t.Fatal("switch reused an admission")
	}
	prev := bytes.Clone(a.l.marker)
	a.l.cancel(offline)
	a.loginEnded()
	if a.room.Load() != nil || a.resume == nil {
		t.Fatal("room survived failed login")
	}
	check(t, a.reconnect(ctx, false))
	if !bytes.Equal(prev, a.l.marker) || a.room.Load() != nil {
		t.Fatal("continuity not preserved")
	}
	invoke(t, a, "logout", arguments{})
	if a.v.snapshot().Last == nil || len(a.v.snapshot().Accounts) != 1 || a.t != nil {
		t.Fatal("logout erased identity")
	}
	invoke(t, a, "erase", arguments{Action: "erase-all-local-identities"})
	if len(a.v.snapshot().Accounts) != 0 {
		t.Fatal("erase retained identity")
	}
}

func TestControlPipe(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	input, send := io.Pipe()
	recv, output := io.Pipe()
	defer send.Close()
	defer recv.Close()
	w := &writer{dst: output, stop: cancel}
	e := newApplication(t.TempDir(), testProtection, w.event)
	done := make(chan struct{})
	go func() { e.serve(ctx, input, w); close(done) }()
	decoder := json.NewDecoder(recv)
	for i, op := range []string{"state", "malformed", "unknown", "state", "shutdown"} {
		payload := obj{"id": i + 1, "op": op}
		if op == "malformed" {
			payload["args"] = obj{"unexpected": true}
		}
		check(t, json.NewEncoder(send).Encode(payload))
		var reply obj
		check(t, decoder.Decode(&reply))
		if reply["id"] != float64(i+1) || op == "unknown" && reply["error"] != "LOGIN_REQUIRED" || op == "malformed" && reply["error"] != invalid.Error() || op == "state" && reply["data"] == nil {
			t.Fatal("IPC response")
		}
	}
	select {
	case <-time.After(time.Second):
		t.Fatal("process shutdown")
	case <-done:
	}
	if _, err := decodeCommand([]byte(`{"id":1,"op":"state","args":{"unknown":true}}`)); err == nil {
		t.Fatal("malformed IPC")
	}
}
func TestLocalDiagnostics(t *testing.T) {
	dir := t.TempDir()
	now := time.Now()
	logs := openClientLog(dir, dir, func() time.Time { return now })
	defer logs.shutdown()
	e := &application{log: logs}
	if _, err := logs.export(t.Context(), dir); !errors.Is(err, failure("LOG_EMPTY")) {
		t.Fatal("default diagnostics", err)
	}
	invoke(t, e, "logs", arguments{Action: "set", Enabled: true})
	done := logs.measure(logActions["chat"])
	done(errors.New("sensitive-synthetic-path-and-password"))
	done = logs.measure(logActions["login"])
	done(nil)
	invoke(t, e, "logs", arguments{Action: "set", Enabled: false})
	name, err := logs.export(t.Context(), dir)
	check(t, err)
	path := filepath.Join(dir, name)
	raw, err := os.ReadFile(path)
	check(t, err)
	if bytes.Contains(raw, []byte("sensitive-synthetic")) {
		t.Fatal("raw error in logs")
	}
	db, err := openLogDB(path, false)
	check(t, err)
	defer db.Close()
	var protocol int
	var profile string
	check(t, db.QueryRow(`SELECT json_extract(details,'$.protocol'),json_extract(details,'$.profile')
		FROM settings WHERE event='recordingEnabled'`).Scan(&protocol, &profile))
	if protocol != 6 || profile != "chirp-room-security-v1" {
		t.Fatal("wrong protocol diagnostics", protocol, profile)
	}
	var n int
	check(t, db.QueryRow("SELECT count(*) FROM chat WHERE outcome='failed'").Scan(&n))
	if n != 1 {
		t.Fatal("missing diagnostic")
	}
	invoke(t, e, "logs", arguments{Action: "clear"})
	if _, err = logs.export(t.Context(), dir); !errors.Is(err, failure("LOG_EMPTY")) {
		t.Fatal("clear logs", err)
	}
}

func TestCancelledReservationIsReleased(t *testing.T) {
	f := gateway(t)
	a := activeApp(t, f, nil, "盘")
	plan := previewRoom(t, a, "friends", "")
	staleAttempt := plan
	staleAttempt.Attempt = hx(id()[:16])
	if _, err := a.enter(t.Context(), staleAttempt); !errors.Is(err, failure("CONFIRMATION_EXPIRED")) {
		t.Fatal("a delayed user action consumed another preflight", err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	// Force cancellation exactly between the reserve receipt and local
	// publication. The server must have no outstanding place afterwards.
	a.media = func() roomMedia { cancel(); return nil }
	if _, err := a.enter(ctx, plan); !errors.Is(err, context.Canceled) || a.room.Load() != nil || a.plan != nil {
		t.Fatal("published a cancelled reservation", err)
	}
	seats, err := f.db.Places(t.Context(), "friends")
	check(t, err)
	if len(seats) != 0 {
		t.Fatal("leaked reservation", len(seats))
	}
}
