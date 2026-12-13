//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestAdminResultBinding(t *testing.T) {
	account := id()
	form := func(a adminForm) *adminIntent {
		t.Helper()
		args, err := a.body()
		check(t, err)
		return &adminIntent{path: "/admin/" + a.Action, expected: expectedAdminResult(args)}
	}
	rename := form(adminForm{Action: "reset-name", Account: hx(account)})
	profile := store.MemberProfile{ID: account, DisplayName: "Ridge 12", ProfileRevision: 5}
	if !rename.accepts(&profile) {
		t.Fatal("valid profile")
	}
	profile.ID = id()
	if rename.accepts(&profile) || rename.accepts(nil) {
		t.Fatal("wrong account accepted")
	}

	cfg := store.RoomConfig{RoomID: "room_example", DisplayName: "🎵", Description: store.DefaultRoomDescription}
	n := form(adminForm{Action: "room/rename", Room: cfg.RoomID, Name: "  🎵  "})
	d := form(adminForm{Action: "room/description", Room: cfg.RoomID, Description: " \r\n "})
	p := form(adminForm{Action: "room/password", Room: cfg.RoomID, Password: "  1234  "})
	if !n.accepts(&cfg) || !d.accepts(&cfg) || p.accepts(&cfg) {
		t.Fatal("wrong room name, default, or password state")
	}
	cfg.PasswordRequired = true
	if !p.accepts(&cfg) {
		t.Fatal("protected room")
	}
	cfg.Description = ""
	if d.accepts(&cfg) {
		t.Fatal("empty instead of restored default")
	}
	cfg.RoomID = "another"
	if n.accepts(&cfg) || p.accepts(&cfg) {
		t.Fatal("result for another room")
	}
	if !validRoomName(strings.Repeat("🥝", 80)) || validRoomName(strings.Repeat("🥝", 81)) || validRoomName("bad\ttext") {
		t.Fatal("room name scalar limits")
	}
	w := form(adminForm{Action: "maintenance", Revision: 9, Minutes: 5})
	window := store.MaintenanceWindow{Active: true, Revision: 10, StartedAt: 101, DeadlineAt: 401}
	if !w.accepts(&window) {
		t.Fatal("valid window")
	}
	window.DeadlineAt--
	if w.accepts(&window) {
		t.Fatal("shorter than requested")
	}
	window.DeadlineAt++
	window.Revision++
	if w.accepts(&window) {
		t.Fatal("unrelated revision")
	}
	// Even when logout wins before commit, the consumed password is wiped.
	l := &login{ctx: t.Context()}
	p.owner = l
	p.body = []byte("secret")
	if !errors.Is(l.commit(t.Context(), p), denied) || !bytes.Equal(p.body, make([]byte, len(p.body))) {
		t.Fatal("retained an interrupted confirmation")
	}
}

func TestDeviceListBinding(t *testing.T) {
	l := &login{own: &device{ID: id(), Account: id(), Chain: [][]byte{id()}}}
	self := store.DeviceInfo{Account: l.own.Account, Name: "Cove", Device: l.own.ID, Fingerprint: l.own.fingerprint()}
	other := store.DeviceInfo{Account: id(), Name: "Sea", Device: id(), Fingerprint: digest(id())}
	_, err := l.deviceRows([]store.DeviceInfo{self, other}, true)
	check(t, err)
	if _, err = l.deviceRows([]store.DeviceInfo{self, other}, false); !errors.Is(err, changed) {
		t.Fatal("another account in personal devices")
	}
	wrongCert, wrongUser := self, self
	wrongCert.Fingerprint = digest(id())
	wrongUser.Account = other.Account
	for _, list := range [][]store.DeviceInfo{{self, self}, {other}, {wrongCert}, {wrongUser}, nil} {
		if _, err = l.deviceRows(list, true); !errors.Is(err, changed) {
			t.Fatal("unbound device list")
		}
	}
}

// Exercise the same two RPCs as the desktop confirmation dialog. Neither
// changing the UI form nor replaying its ID may change an approved write.
func adminChallenge(t *testing.T, e *application, form adminForm) string {
	t.Helper()
	body, err := form.body()
	check(t, err)
	canonical, err := enc.Marshal(body)
	check(t, err)
	defer clear(canonical)
	started := ticks()
	reply := invoke(t, e, "challenge", arguments{Form: form})
	token := reply["id"].(string)
	deadline := reply["deadline"].(int64)
	if key(token) == nil || reply["action"] != form.Action || reply["digest"] != hx(digest(canonical)) ||
		deadline < started+60000 || deadline > ticks()+60000 {
		t.Fatal("confirmation not bound to expected body and deadline")
	}
	return token
}
func adminWrite(t *testing.T, e *application, form adminForm) {
	t.Helper()
	token := adminChallenge(t, e, form)
	payload := e.admin.body
	invoke(t, e, "commit", arguments{ID: token, Form: adminForm{Action: "registration", Open: false}})
	if !bytes.Equal(payload, make([]byte, len(payload))) {
		t.Fatal("retained completed confirmation")
	}
	if _, err := e.command(t.Context(), command{1, "commit", arguments{ID: token}}); !errors.Is(err, failure("CONFIRMATION_EXPIRED")) {
		t.Fatal("confirmation was reusable", err)
	}
}

func TestAdministration(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	a := activeApp(t, f, nil, "Sail")
	panel := func() obj { return invoke(t, a, "admin", arguments{}) }
	expectRegistration := func(open bool) {
		t.Helper()
		if panel()["registration"] != open {
			t.Fatalf("registration should be %t", open)
		}
	}
	expectRegistration(true)
	closeReg := adminForm{Action: "registration"}
	cancelled := adminChallenge(t, a, closeReg)
	invoke(t, a, "cancelChallenge", arguments{ID: cancelled})
	if _, err := a.command(ctx, command{1, "commit", arguments{ID: cancelled}}); err == nil {
		t.Fatal("cancelled confirmation succeeded")
	}
	previous := adminChallenge(t, a, closeReg)
	newer := adminChallenge(t, a, closeReg)
	if previous == newer {
		t.Fatal("reused confirmation handle")
	}
	if _, err := a.command(ctx, command{1, "commit", arguments{ID: previous}}); err == nil {
		t.Fatal("older confirmation succeeded")
	}
	a.admin.until = ticks() - 1
	if _, err := a.command(ctx, command{1, "commit", arguments{ID: newer}}); !errors.Is(err, failure("CONFIRMATION_EXPIRED")) {
		t.Fatal("expired confirmation succeeded", err)
	}
	expectRegistration(true)
	adminWrite(t, a, closeReg)
	expectRegistration(false)
	adminWrite(t, a, adminForm{Action: "registration", Open: true})
	expectRegistration(true)

	candidate := func(name string, approve bool) *login {
		t.Helper()
		conn, v := f.connect(t)
		en, err := conn.enroll(name, password, nil, false)
		check(t, err)
		check(t, en.readBack(conn, password, en.backup))
		check(t, v.stage(conn.site, en.device, identityReplacement{}))
		req, err := conn.receipt(ctx, en.device, true)
		check(t, err)
		visible := panel()["requests"].([]obj)
		if len(visible) != 1 || visible[0]["kind"] != "register" || visible[0]["request"] != req.ID ||
			visible[0]["fingerprint"] != hx(en.device.fingerprint()) || visible[0]["account"] != hx(en.device.Account) {
			t.Fatal("request review changed the applicant")
		}
		action, want := "reject", "rejected"
		if approve {
			action, want = "approve", "approved"
		}
		adminWrite(t, a, adminForm{Action: action, Request: req.ID, Fingerprint: req.Fingerprint})
		state, err := conn.receipt(ctx, en.device, false)
		check(t, err)
		if state.State != want || len(panel()["requests"].([]obj)) != 0 {
			t.Fatal("decision not visible to applicant or operator")
		}
		if !approve {
			return nil
		}
		l, err := conn.signIn(ctx, v, en.device, loginCondition{})
		check(t, err)
		t.Cleanup(func() { l.cancel(context.Canceled); l.wg.Wait() })
		return l
	}
	candidate("Willow", false)
	b := candidate("Finch", true)
	if _, err := b.admin(ctx); !errors.Is(err, denied) {
		t.Fatal("member read admin panel", err)
	}
	if _, err := b.prepare(ctx, "registration", obj{"open": false}); !errors.Is(err, denied) {
		t.Fatal("member started admin action", err)
	}
	account, device := hx(b.own.Account), hx(b.own.ID)
	member := func() obj {
		t.Helper()
		for _, row := range panel()["members"].([]obj) {
			if row["account"] == account && row["id"] == device {
				return row
			}
		}
		t.Fatal("device absent from panel")
		return nil
	}
	if len(panel()["members"].([]obj)) != 2 || member()["name"] != "Finch" {
		t.Fatal("wrong device identity")
	}
	adminWrite(t, a, adminForm{Action: "reset-name", Account: account})
	if name := member()["name"].(string); len(name) != 8 || name == "Finch" {
		t.Fatal("display name not reset")
	}

	adminWrite(t, a, adminForm{Action: "room/create", Name: "Cloud"})
	var room string
	for _, row := range panel()["rooms"].([]obj) {
		if row["name"] == "Cloud" {
			room = row["room"].(string)
		}
	}
	if room == "" {
		t.Fatal("missing room")
	}
	adminWrite(t, a, adminForm{Action: "room/rename", Room: room, Name: "Rainbow"})
	adminWrite(t, a, adminForm{Action: "room/description", Room: room, Description: "   第一行\r\n第二行  "})
	adminWrite(t, a, adminForm{Action: "room/password", Room: room, Password: "an actual password"})
	cfg, err := f.db.Room(ctx, room)
	check(t, err)
	if cfg.DisplayName != "Rainbow" || cfg.Description != "第一行\n第二行" || !cfg.PasswordRequired {
		t.Fatal("room changes not applied")
	}
	adminWrite(t, a, adminForm{Action: "room/description", Room: room, Description: "   "})
	restored, err := f.db.Room(ctx, room)
	check(t, err)
	if restored.Description != store.DefaultRoomDescription {
		t.Fatal("did not restore default description")
	}
	if _, err = b.preflight(ctx, room, "", false); err == nil {
		t.Fatal("empty password accepted")
	}
	_, err = b.preflight(ctx, room, "an actual password", false)
	check(t, err)
	adminWrite(t, a, adminForm{Action: "room/clear-password", Room: room})
	_, err = b.preflight(ctx, room, "", false)
	check(t, err)
	adminWrite(t, a, adminForm{Action: "room/delete", Room: room})
	if _, err = b.preflight(ctx, room, "", false); err == nil {
		t.Fatal("deleted room still available")
	}
	if _, err = (adminForm{Action: "room/delete", Room: "friends"}).body(); err == nil {
		t.Fatal("default room deletion offered")
	}

	guest := enterTest(t, b)
	guest.liveRound(t, 1)
	window := func() obj { return panel()["maintenance"].(obj) }
	baseline := window()["revision"].(int64)
	adminWrite(t, a, adminForm{Action: "maintenance", Minutes: 5, Revision: baseline})
	now := window()
	if now["active"] != true || now["revision"] != baseline+1 || now["end"].(int64)-now["start"].(int64) != 300 {
		t.Fatal("wrong maintenance window")
	}
	if _, err := a.l.preflight(ctx, "friends", "", false); errorCode(err) != "MAINTENANCE" {
		t.Fatal("maintenance ignored", err)
	}
	outdated := adminChallenge(t, a, adminForm{Action: "maintenance", Revision: baseline})
	if _, err := a.command(ctx, command{1, "commit", arguments{ID: outdated}}); err == nil || window()["active"] != true {
		t.Fatal("outdated panel changed maintenance", err)
	}
	if guest.ctx.Err() != nil {
		t.Fatal("maintenance ended an existing call")
	}
	adminWrite(t, a, adminForm{Action: "maintenance", Revision: baseline + 1})
	if window()["active"] != false {
		t.Fatal("did not reopen")
	}
	adminWrite(t, a, adminForm{Action: "room/kick", Room: "friends", Entry: guest.entry})
	select {
	case <-guest.ctx.Done():
	case <-time.After(6 * time.Second):
		t.Fatal("removed guest still admitted")
	}
	if places, err := f.db.Places(ctx, "friends"); err != nil || len(places) != 0 {
		t.Fatal("place not released", err)
	}
	check(t, guest.leave(ctx))
	adminWrite(t, a, adminForm{Action: "ban-device", Account: account, Device: device})
	slot := f.s.slot(b.own.Account)
	if !a.v.snapshot().History[slot].Revoked[device] || member()["revoked"] != true || member()["banned"] != false {
		t.Fatal("device ban scope")
	}
	adminWrite(t, a, adminForm{Action: "ban-account", Account: account})
	if !a.v.snapshot().History[slot].Banned || member()["banned"] != true {
		t.Fatal("account ban not recorded")
	}
}
