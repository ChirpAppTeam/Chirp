//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"maps"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
)

// Drive the same commands and completion messages as the control pipe, with
// access to the real room's encrypted media path and the gateway fault hooks.
type sasMember struct {
	*roomTest
	app   *application
	event obj
}

func sasClient(t *testing.T, r *roomTest) *sasMember {
	t.Helper()
	l := r.l
	p := &sasMember{roomTest: r}
	p.app = &application{l: l, site: &l.t.site, t: l.t, v: l.v, clock: l.t.clock, notify: func(kind string, data any) {
		if kind == "verification" {
			p.event = data.(obj)
		}
	}}
	p.app.room.Store(r.admission)
	t.Cleanup(p.app.cancelSAS)
	return p
}

func sasPair(t *testing.T, a, b *login) (*sasMember, *sasMember) {
	t.Helper()
	x := sasClient(t, enterTest(t, a))
	x.liveRound(t, 1)
	y := sasClient(t, enterTest(t, b))
	if x.liveRound(t, 2) != y.liveRound(t, 2) {
		t.Fatal("different active groups")
	}
	return x, y
}

func (p *sasMember) target(t *testing.T, other *sasMember) arguments {
	t.Helper()
	for _, m := range p.viewData()["peers"].([]obj) {
		if m["id"] != other.entry {
			continue
		}
		token, _ := m["verification"].(string)
		me, peer := p.l.own, other.l.own
		s := p.l.t.site
		want := hx(digest(array("sas-room", []any{httpapi.ApplicationProfile, s.SID, s.Origin, p.room, p.view.Load().Session},
			[]any{key(p.entry), me.Account, me.ID, me.fingerprint()}, []any{key(other.entry), peer.Account, peer.ID, peer.fingerprint()})))
		if token != want || m["confirmed"] != true || m["formal"] != true {
			t.Fatal("missing or incorrect room token")
		}
		return arguments{Action: "friend", Verification: token, Account: m["account"].(string), Device: m["device"].(string), Fingerprint: m["fingerprint"].(string)}
	}
	t.Fatal("no formal peer")
	return arguments{}
}

func (p *sasMember) checkEvent(t *testing.T, data obj, other *sasMember, a arguments, stage string, saved bool) {
	t.Helper()
	if data["source"] != "room" || data["room"] != p.room || data["session"] != hx(p.view.Load().Session) ||
		data["entry"] != p.entry || data["peerEntry"] != other.entry || data["verification"] != a.Verification ||
		data["account"] != a.Account || data["device"] != a.Device || data["fingerprint"] != a.Fingerprint ||
		data["stage"] != stage || data["saved"] != saved || data["result"] != nil || data["purpose"] != "friend" || data["id"] != a.ID {
		t.Fatalf("misbound %s update, stage=%v saved=%v", stage, data["stage"], data["saved"])
	}
}

func beginRoomSAS(t *testing.T, x, y *sasMember) (arguments, arguments) {
	t.Helper()
	a, b := x.target(t, y), y.target(t, x)
	start := invoke(t, x.app, "startSAS", a)
	a.ID = start["id"].(string)
	x.checkEvent(t, start, y, a, "exchanging", false)
	b.Action, b.ID = "accept", a.ID
	joined := invoke(t, y.app, "startSAS", b)
	y.checkEvent(t, joined, x, b, "exchanging", false)
	if start["qr"] != nil || joined["qr"] != nil {
		t.Fatal("friend verification returned a QR code")
	}
	if start["accepted"] != false || joined["accepted"] != true || a.Verification == b.Verification {
		t.Fatal("invitation direction lost")
	}
	advanceSAS(t, x.app, "exchanging", true)
	advanceSAS(t, y.app, "exchanging", true)
	x.checkEvent(t, x.event, y, a, "compare", false)
	y.checkEvent(t, y.event, x, b, "compare", false)
	a.Code, b.Code = x.event["code"].(string), y.event["code"].(string)
	if len(a.Code) != 14 || a.Code != b.Code || a.Code[4] != '-' || a.Code[9] != '-' {
		t.Fatal("short codes differ")
	}
	a.Label, b.Label = "Friend", "Friend"
	return a, b
}

func finishRoomSAS(t *testing.T, x, y *sasMember, a, b arguments) {
	t.Helper()
	invoke(t, x.app, "confirmSAS", a)
	invoke(t, y.app, "confirmSAS", b)
	advanceSAS(t, x.app, "confirming", true)
	advanceSAS(t, y.app, "confirming", true)
	x.checkEvent(t, x.event, y, a, "complete", true)
	y.checkEvent(t, y.event, x, b, "complete", true)
}

func TestRoomSASPlatformsAndAccountLabel(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	a, _ := f.register(t, "Garden", nil)
	b, _ := f.register(t, "Brook", a)
	verifyFriends(t, a, b)
	first := hx(b.own.ID)
	if r := a.auth.Load().book.devices[first]; r.Platform != "windows" || r.Label != "Friend" {
		t.Fatal("platform and private label were not saved separately")
	}

	// Pair another device for the same account, then verify it independently.
	conn, vault := f.connect(t)
	candidate, err := conn.startDevice(ctx, vault)
	check(t, err)
	issuer, err := b.joinDevice(ctx, candidate.qr)
	check(t, err)
	exchange(t, candidate, issuer)
	child := vault.snapshot().Accounts[f.s.slot(b.own.Account)].Pending
	second, err := conn.signIn(ctx, vault, child, loginCondition{})
	check(t, err)
	x, y := sasPair(t, a, second)
	for _, row := range x.viewData()["peers"].([]obj) {
		if row["platform"] != "windows" {
			t.Fatal("room card omitted the current platform")
		}
		if row["id"] == y.entry && (row["trust"] != "newDevice" || row["label"] != "") {
			t.Fatal("new device inherited its sibling's verification")
		}
	}
	l, r := beginRoomSAS(t, x, y)
	if x.event["name"] != "Brook" || x.event["platform"] != "windows" {
		t.Fatal("SAS editor missing nickname or platform")
	}
	l.Label = strings.Repeat("林", 80)
	finishRoomSAS(t, x, y, l, r)
	check(t, a.refreshTrust(ctx))
	rows := a.friendsView()["friends"].([]obj)
	if len(rows) != 2 || rows[0]["id"] == rows[1]["id"] {
		t.Fatal("lost a device with the same platform")
	}
	for _, row := range rows {
		if row["account"] != l.Account || row["platform"] != "windows" || row["label"] != l.Label {
			t.Fatal("incorrect account label or platform after sync")
		}
	}

	// A stored platform may disagree with the live one. Neither identity
	// nor mutual verification changes, and renaming keeps both platform tags.
	devices := maps.Clone(a.auth.Load().book.devices)
	other := devices[l.Device]
	other.Platform = "android"
	devices[l.Device] = other
	writeTrust(t, a, devices)
	check(t, a.refreshTrust(ctx))
	x.expectSecurity(t, "verified", 1, 1)
	check(t, a.editFriend(ctx, "rename", a.auth.Load().friends[0], "新备注"))
	book, err := a.readTrust(ctx)
	check(t, err)
	one, two := book.devices[first], book.devices[l.Device]
	if one.Label != "新备注" || two.Label != one.Label || one.Platform != "windows" || two.Platform != "android" {
		t.Fatal("rename changed a device or missed a sibling")
	}
	l, r = beginRoomSAS(t, x, y)
	if x.event["platform"] != "windows" {
		t.Fatal("used stored platform instead of the current report")
	}
	l.Label = "新备注"
	finishRoomSAS(t, x, y, l, r)
	if a.auth.Load().book.devices[l.Device].Platform != "windows" {
		t.Fatal("reverification failed to update only the platform")
	}
	invoke(t, x.app, "friend", arguments{
		Action: "remove", Account: l.Account, Device: l.Device, Fingerprint: l.Fingerprint,
	})
	remaining := a.friendsView()["friends"].([]obj)
	if len(remaining) != 1 || remaining[0]["id"] != first || remaining[0]["label"] != "新备注" {
		t.Fatal("local removal affected another device")
	}
}

func TestRoomSASCall(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Garden", nil)
	b, _ := f.register(t, "Brook", a)
	c, _ := f.register(t, "Lane", a)
	x, y := sasPair(t, a, b)
	old := x.liveRound(t, 2)
	check(t, x.sendMessage(t.Context(), old, chatText, []byte("before verification")))
	y.message(t, "before verification", 1)
	x.expectSecurity(t, "limited", 0, 1)
	check(t, x.intent(old, "mute", false))
	l, r := beginRoomSAS(t, x, y)
	check(t, y.intent(old, "mute", false))
	voicePath(t, x.roomTest, y.roomTest, old)
	voicePath(t, y.roomTest, x.roomTest, old)
	check(t, y.intent(old, "mute", true))
	bad := l
	bad.Verification = r.Verification
	if x.app.confirmSAS(bad) == nil {
		t.Fatal("accepted the reverse token")
	}
	finishRoomSAS(t, x, y, l, r)
	for _, p := range []*sasMember{x, y} {
		p.expectSecurity(t, "verified", 1, 1)
		p.expectChange(t, 1, "limited", "verified", 1, 1)
		v := p.viewData()
		if v["group"] != old || v["muted"] != (p == y) || v["listening"] != true {
			t.Fatal("verification changed the call")
		}
	}
	voicePath(t, x.roomTest, y.roomTest, old)
	// A second comparison stays bound to these two places across an
	// addition and a rebuild. It must not issue a second grade event.
	l, r = beginRoomSAS(t, x, y)
	z := enterTest(t, c)
	z.liveRound(t, 3)
	z.expectSecurity(t, "limited", 1, 3)
	for _, p := range []*sasMember{x, y} {
		p.expectSecurity(t, "limited", 1, 3)
		p.expectChange(t, 2, "verified", "limited", 1, 3)
	}
	z.noChange(t)
	if x.target(t, y).Verification != l.Verification || y.target(t, x).Verification != r.Verification {
		t.Fatal("third member changed the verification target")
	}
	check(t, z.leave(t.Context()))
	for _, p := range []*sasMember{x, y} {
		p.liveRound(t, 2)
		p.expectSecurity(t, "verified", 1, 1)
		p.expectChange(t, 3, "limited", "verified", 1, 1)
		if p.viewData()["muted"] != (p == y) {
			t.Fatal("rebuild during verification changed microphone choice")
		}
	}
	voicePath(t, x.roomTest, y.roomTest, x.liveRound(t, 2))
	finishRoomSAS(t, x, y, l, r)
	check(t, y.leave(t.Context()))
	x.liveRound(t, 1)
	x.expectSecurity(t, "solo", 0, 0)
	x.noChange(t)
	y.noChange(t)
}

func TestRoomSASInvitation(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Light", nil)
	b, _ := f.register(t, "Water", a)
	c, _ := f.register(t, "Rain", a)
	x, y := sasPair(t, a, b)
	z := sasClient(t, enterTest(t, c))
	for _, p := range []*sasMember{x, y, z} {
		p.liveRound(t, 3)
	}
	old := x.liveRound(t, 3)
	check(t, x.intent(old, "mute", false))
	toB, toA := x.target(t, y), y.target(t, x)

	type reply struct {
		p    *sasMember
		data any
		err  error
	}
	replies := make(chan reply, 2)
	send := func(p *sasMember, a arguments) {
		data, err := p.app.command(t.Context(), command{1, "startSAS", a})
		replies <- reply{p, data, err}
	}
	go send(x, toB)
	go send(y, toA)
	win, cross := <-replies, <-replies
	check(t, win.err)
	check(t, cross.err)
	if win.data.(obj)["incoming"] != nil {
		win, cross = cross, win
	}
	incoming, ok := cross.data.(obj)["incoming"].(obj)
	if !ok || incoming["source"] != "room" || incoming["id"] != win.data.(obj)["id"] ||
		incoming["verification"] != cross.p.target(t, win.p).Verification || cross.p.app.sas != nil {
		t.Fatal("crossed invitation auto-joined or lost the original binding")
	}
	other := z.target(t, win.p)
	if invoke(t, z.app, "startSAS", other)["busy"] != true {
		t.Fatal("busy participant was available")
	}
	decline := cross.p.target(t, win.p)
	decline.Action, decline.ID = "decline", incoming["id"].(string)
	plain := decline
	plain.Verification = ""
	for _, action := range []string{"accept", "decline"} {
		plain.Action = action
		if _, err := cross.p.app.startSAS(t.Context(), plain); !errors.Is(err, verificationEnded) {
			t.Fatal("invitation was actionable without its room token", err)
		}
	}
	invoke(t, cross.p.app, "startSAS", decline)
	advanceSAS(t, win.p.app, "exchanging", false)
	plain = toB
	plain.Verification = ""
	if _, err := x.app.startSAS(t.Context(), plain); !errors.Is(err, verificationEnded) {
		t.Fatal("accepted a room target without its token", err)
	}
	// Neither the lobby nor the room may adopt an unbound invitation.
	unbound := httpapi.FriendInvitation{ID: id(), Account: a.own.Account, Device: a.own.ID, Fingerprint: a.own.fingerprint()}
	snap := b.lobby.Load().LobbyState
	snap.Invitations = []httpapi.FriendInvitation{unbound}
	if b.validateLobby(snap) != invalid || b.invitationView(unbound) != nil {
		t.Fatal("accepted an unbound invitation")
	}
	upgrade := toA
	upgrade.Action, upgrade.ID = "accept", hx(unbound.ID)
	if _, err := y.app.startSAS(t.Context(), upgrade); !errors.Is(err, verificationEnded) {
		t.Fatal("attached an unknown invitation to the room", err)
	}
	l, r := beginRoomSAS(t, x, y)
	invoke(t, x.app, "cancelSAS", l)
	advanceSAS(t, y.app, "compare", false)
	x.checkEvent(t, x.event, y, l, "cancelled", false)
	y.checkEvent(t, y.event, x, r, "failed", false)
	for _, p := range []*sasMember{x, y, z} {
		p.expectSecurity(t, "limited", 0, 3)
		p.noChange(t)
		if len(p.l.localUnverified()) != 0 || len(p.l.auth.Load().friends) != 0 || p.viewData()["muted"] != (p != x) {
			t.Fatal("cancel changed trust or microphone")
		}
	}
	voicePath(t, x.roomTest, y.roomTest, old)
}

func TestRoomSASOneSided(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "West", nil)
	b, _ := f.register(t, "East", a)
	var refuse, lose atomic.Bool
	var attempts atomic.Int32
	relayRoom(t, b, func(_ context.Context, path string, _ []byte) (int, []byte) {
		if path == "/sync/put" && refuse.Load() {
			attempts.Add(1)
			return 503, pack("BUSY")
		}
		return 0, nil
	}, func(_ context.Context, path string, _ []byte) (int, []byte) {
		if path == "/sync/put" && lose.Load() {
			attempts.Add(1)
			return 503, pack("BUSY")
		}
		return 0, nil
	})
	x, y := sasPair(t, a, b)
	old := x.liveRound(t, 2)
	check(t, x.intent(old, "mute", false))
	refuse.Store(true)
	l, r := beginRoomSAS(t, x, y)
	invoke(t, x.app, "confirmSAS", l)
	invoke(t, y.app, "confirmSAS", r)
	advanceSAS(t, x.app, "confirming", true)
	advanceSAS(t, y.app, "confirming", false)
	x.checkEvent(t, x.event, y, l, "complete", true)
	y.checkEvent(t, y.event, x, r, "failed", false)
	if y.event["error"] != "BUSY" || attempts.Load() != 1 {
		t.Fatal("wrong write failure", y.event["error"])
	}
	x.wait(t, func(v obj) bool { return len(v["security"].(obj)["myPending"].([]string)) == 0 })
	if len(y.expectSecurity(t, "limited", 0, 1)["myPending"].([]string)) != 1 {
		t.Fatal("failed write set a bit")
	}
	x.expectSecurity(t, "limited", 0, 1)
	x.noChange(t)
	y.noChange(t)
	voicePath(t, x.roomTest, y.roomTest, old)
	// A cancelled retry must retain A's existing proof.
	again, _ := beginRoomSAS(t, x, y)
	invoke(t, x.app, "cancelSAS", again)
	advanceSAS(t, y.app, "compare", false)
	if len(a.auth.Load().friends) != 1 || len(b.auth.Load().friends) != 0 {
		t.Fatal("retry erased prior proof")
	}
	refuse.Store(false)
	lose.Store(true)
	l, r = beginRoomSAS(t, x, y)
	finishRoomSAS(t, x, y, l, r)
	if attempts.Load() != 2 {
		t.Fatal("lost receipt caused an extra write")
	}
	for _, p := range []*sasMember{x, y} {
		p.expectSecurity(t, "verified", 1, 1)
		p.expectChange(t, 1, "limited", "verified", 1, 1)
		if p.liveRound(t, 2) != old {
			t.Fatal("SAS changed rooms")
		}
	}
	voicePath(t, x.roomTest, y.roomTest, old)
}

func TestRoomSASAmbiguousInvitation(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "East", nil)
	b, _ := f.register(t, "West", a)
	relayRoom(t, b, nil, func(_ context.Context, path string, data []byte) (int, []byte) {
		if path != "/state" {
			return 0, nil
		}
		var snap httpapi.LobbyState
		if dec.Unmarshal(data, &snap) != nil || len(snap.Invitations) != 1 {
			return 0, nil
		}
		duplicate := snap.Invitations[0]
		duplicate.ID = id()
		snap.Invitations = append(snap.Invitations, duplicate)
		return 200, pack(snap)
	})
	x, y := sasPair(t, a, b)
	start := invoke(t, x.app, "startSAS", x.target(t, y))
	request := y.target(t, x)
	for _, action := range []string{"friend", "accept", "decline"} {
		request.Action = action
		if action != "friend" {
			request.ID = start["id"].(string)
		}
		if _, err := y.app.startSAS(t.Context(), request); !errors.Is(err, verificationEnded) || y.app.sas != nil {
			t.Fatal("ambiguous invitation was actionable", action, err)
		}
	}
}

func TestRoomSASNoServerGrade(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Morning", nil)
	b, _ := f.register(t, "Evening", a)
	var forge atomic.Bool
	relayRoom(t, b, nil, func(_ context.Context, path string, data []byte) (int, []byte) {
		if path == "/state" && forge.Load() {
			var snap obj
			if dec.Unmarshal(data, &snap) != nil {
				t.Error("bad state fixture")
			}
			snap["verified"] = true
			snap["security"] = obj{"level": "verified", "done": 1, "total": 1}
			return 200, pack(snap)
		}
		return 0, nil
	})
	x, y := sasPair(t, a, b)
	start := invoke(t, x.app, "startSAS", x.target(t, y))
	accept := y.target(t, x)
	accept.Action, accept.ID = "accept", start["id"].(string)
	forge.Store(true)
	if _, err := y.app.startSAS(t.Context(), accept); err != invalid || y.app.sas != nil {
		t.Fatal("server assertion was accepted", err)
	}
	forge.Store(false)
	invoke(t, x.app, "cancelSAS", arguments{ID: accept.ID})
	for _, p := range []*sasMember{x, y} {
		p.expectSecurity(t, "limited", 0, 1)
		p.noChange(t)
		if len(p.l.auth.Load().friends) != 0 {
			t.Fatal("server asserted a friend")
		}
	}
}

func TestRoomSASRemoveTrust(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Elm", nil)
	b, _ := f.register(t, "Ash", a)
	x, y := sasPair(t, a, b)
	old := x.liveRound(t, 2)
	l, r := beginRoomSAS(t, x, y)
	finishRoomSAS(t, x, y, l, r)
	for _, p := range []*sasMember{x, y} {
		p.expectSecurity(t, "verified", 1, 1)
		p.expectChange(t, 1, "limited", "verified", 1, 1)
		check(t, p.intent(old, "mute", false))
	}

	invoke(t, x.app, "friend", arguments{Action: "remove", Account: l.Account, Device: l.Device, Fingerprint: l.Fingerprint})
	for _, p := range []*sasMember{x, y} {
		s := p.expectSecurity(t, "limited", 0, 1)
		change := p.expectChange(t, 2, "verified", "limited", 0, 1)
		// As in the client, acknowledge the downgrade cue if still waiting for it.
		_ = p.securityAck(arguments{Room: p.room, Entry: p.entry, Session: change["session"].(string),
			RosterRevision: change["rosterRevision"].(uint64), EventID: 2, Result: "started"})
		pending := s["myPending"].([]string)
		if p == x && (len(pending) != 1 || pending[0] != y.entry) || p == y && len(pending) != 0 {
			t.Fatal("removal changed the wrong direction", pending)
		}
		v := p.viewData()
		if v["group"] != old || v["muted"] != false || v["listening"] != true {
			t.Fatal("removal changed the call")
		}
	}
	d := a.auth.Load()
	if state, label := d.deviceTrust(d.peers[l.Device]); len(d.friends) != 0 || state != "seen" || label != "" || !d.pinned(d.peers[l.Device]) ||
		len(b.auth.Load().friends) != 1 || b.auth.Load().friends[0].Label != r.Label {
		t.Fatal("wrong trust or private label after removal")
	}
	check(t, x.sendMessage(t.Context(), old, chatText, []byte("after removal")))
	y.message(t, "after removal", 1)
	voicePath(t, x.roomTest, y.roomTest, old)
	voicePath(t, y.roomTest, x.roomTest, old)

	// The remote record is still verified. A failed retry and a refresh
	// must leave this device's decision in force.
	l, _ = beginRoomSAS(t, x, y)
	check(t, x.reportMismatch(l))
	advanceSAS(t, x.app, "compare", false)
	advanceSAS(t, y.app, "compare", false)
	check(t, a.refreshTrust(t.Context()))
	if len(a.auth.Load().friends) != 0 || a.localUnverified()[l.Device] != l.Fingerprint {
		t.Fatal("failed retry restored locally removed trust")
	}
	for _, p := range []*sasMember{x, y} {
		p.expectSecurity(t, "limited", 0, 1)
		p.noChange(t)
	}

	l, r = beginRoomSAS(t, x, y)
	finishRoomSAS(t, x, y, l, r)
	if len(a.localUnverified()) != 0 {
		t.Fatal("repeating the same label did not restore local verification")
	}
	for _, p := range []*sasMember{x, y} {
		p.expectSecurity(t, "verified", 1, 1)
		p.expectChange(t, 3, "limited", "verified", 1, 1)
		if p.liveRound(t, 2) != old {
			t.Fatal("reverification rebuilt the room")
		}
	}
}

func TestRoomSASConcurrentLocalRemoval(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Delta", nil)
	b, _ := f.register(t, "Cloud", a)
	verifyFriends(t, a, b)
	x, y := sasPair(t, a, b)
	old := x.liveRound(t, 2)
	l, r := beginRoomSAS(t, x, y)
	check(t, a.editFriend(t.Context(), "remove", a.auth.Load().friends[0], ""))
	invoke(t, x.app, "confirmSAS", l)
	invoke(t, y.app, "confirmSAS", r)
	advanceSAS(t, x.app, "confirming", false)
	advanceSAS(t, y.app, "confirming", true)
	if x.event["error"] != string(trustChanged) || x.event["saved"] != false || len(a.auth.Load().friends) != 0 ||
		x.liveRound(t, 2) != old || y.liveRound(t, 2) != old {
		t.Fatal("old SAS overrode the newer local decision or ended the call", x.event["error"])
	}
}

func TestRoomSASMismatch(t *testing.T) {
	for _, tc := range []struct {
		level string
		done  int
	}{{"limited", 0}, {"verified", 1}} {
		t.Run(tc.level, func(t *testing.T) {
			f := gateway(t)
			a, _ := f.register(t, "Elm", nil)
			b, _ := f.register(t, "Ash", a)
			if tc.done == 1 {
				verifyFriends(t, a, b)
			}
			x, y := sasPair(t, a, b)
			old := x.liveRound(t, 2)
			check(t, x.intent(old, "mute", false))
			for _, p := range []*sasMember{x, y} {
				p.expectSecurity(t, tc.level, tc.done, 1)
			}
			beforeA, beforeB := a.auth.Load().book, b.auth.Load().book
			l, r := beginRoomSAS(t, x, y)
			if _, err := x.app.immediate(command{1, "mismatchSAS", arguments{ID: l.ID}}); err == nil {
				t.Fatal("accepted unbound mismatch")
			}
			action := command{1, "mismatchSAS", arguments{ID: l.ID, Verification: l.Verification}}
			if handled, err := x.app.immediate(action); !handled || err != nil || x.ctx.Err() != nil {
				t.Fatal("mismatch failed or stopped the call", err)
			}
			if _, err := x.app.immediate(action); err == nil || x.app.confirmSAS(l) == nil {
				t.Fatal("accepted a second decision")
			}
			advanceSAS(t, x.app, "compare", false)
			advanceSAS(t, y.app, "compare", false)
			x.checkEvent(t, x.event, y, l, "failed", false)
			y.checkEvent(t, y.event, x, r, "failed", false)
			if x.event["error"] != "SAS_MISMATCH" || x.event["rejected"] != nil || x.event["code"] != nil {
				t.Fatal("missing or misleading comparison warning")
			}
			for p, before := range map[*sasMember]trustBook{x: beforeA, y: beforeB} {
				p.expectSecurity(t, tc.level, tc.done, 1)
				p.noChange(t)
				after := p.l.auth.Load().book
				if len(p.l.localUnverified()) != 0 || after.version != before.version || !maps.EqualFunc(before.devices, after.devices, sameRecord) ||
					p.liveRound(t, 2) != old || p.viewData()["muted"] != (p != x) {
					t.Fatal("failed comparison changed trust or the call")
				}
			}
			check(t, x.sendMessage(t.Context(), old, chatText, []byte("after mismatch")))
			y.message(t, "after mismatch", 1)
			voicePath(t, x.roomTest, y.roomTest, old)
			l, r = beginRoomSAS(t, x, y)
			finishRoomSAS(t, x, y, l, r)
			for _, p := range []*sasMember{x, y} {
				p.expectSecurity(t, "verified", 1, 1)
			}
		})
	}
}

func TestRoomSASExpired(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Juniper", nil)
	b, _ := f.register(t, "Pine", a)
	x, y := sasPair(t, a, b)
	old := x.liveRound(t, 2)
	check(t, x.intent(old, "mute", false))
	left, right := x.target(t, y), y.target(t, x)
	start := invoke(t, x.app, "startSAS", left)
	right.Action, right.ID = "accept", start["id"].(string)
	invoke(t, y.app, "startSAS", right)
	advanceSAS(t, y.app, "exchanging", true)
	// Expire the actual exchange before the actor can present its result.
	select {
	case result := <-x.app.sas.done:
		check(t, result.err)
		x.app.sas.x.until = ticks()
		x.app.nextSAS(result)
	case <-time.After(5 * time.Second):
		t.Fatal("exchange stalled")
	}
	advanceSAS(t, y.app, "compare", false)
	if x.event["stage"] != "failed" || x.event["error"] != "VERIFICATION_EXPIRED" || x.event["saved"] != false ||
		x.event["code"] != nil || a.auth.Load().book.devices[hx(b.own.ID)].State != seenDevice {
		t.Fatal("expired exchange disclosed digits or changed trust")
	}
	voicePath(t, x.roomTest, y.roomTest, old)
	x.noChange(t)
	y.noChange(t)
}

func TestRoomSASReentry(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Delta", nil)
	b, _ := f.register(t, "Echo", a)
	x, y := sasPair(t, a, b)
	left, right := beginRoomSAS(t, x, y)
	invoke(t, y.app, "leave", arguments{Entry: y.entry})
	x.liveRound(t, 1)
	next := sasClient(t, enterTest(t, b))
	next.liveRound(t, 2)
	x.liveRound(t, 2)
	if next.entry == y.entry || x.target(t, next).Verification == left.Verification || next.target(t, x).Verification == right.Verification {
		t.Fatal("entry lost from verification token")
	}
	if x.app.confirmSAS(left) == nil || x.reportMismatch(left) == nil {
		t.Fatal("stale choice reached replacement")
	}
	advanceSAS(t, x.app, "compare", false)
	if x.event["peerEntry"] != y.entry || x.event["saved"] != false || y.event["saved"] != false {
		t.Fatal("terminal result rebound to replacement")
	}
	left.Action, left.ID = "friend", ""
	if _, err := x.app.startSAS(t.Context(), left); !errors.Is(err, verificationEnded) {
		t.Fatal("old token opened a new exchange", err)
	}
	l, r := beginRoomSAS(t, x, next)
	if _, err := x.app.command(t.Context(), command{1, "cancelSAS", right}); !errors.Is(err, verificationEnded) {
		t.Fatal("late cancellation ended new comparison")
	}
	finishRoomSAS(t, x, next, l, r)
	x.expectSecurity(t, "verified", 1, 1)
}

func TestRoomSASWriteDuringLeave(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Sky", nil)
	b, _ := f.register(t, "Sand", a)
	var hold atomic.Bool
	written, release := make(chan struct{}), make(chan struct{})
	unblock := sync.OnceFunc(func() { close(release) })
	defer unblock()
	relayRoom(t, a, nil, func(ctx context.Context, path string, _ []byte) (int, []byte) {
		if path == "/sync/put" && hold.CompareAndSwap(true, false) {
			close(written)
			select {
			case <-ctx.Done():
				return 503, pack("BUSY")
			case <-release:
				return 503, pack("BUSY") // committed, receipt lost
			}
		}
		return 0, nil
	})
	x, y := sasPair(t, a, b)
	l, r := beginRoomSAS(t, x, y)
	hold.Store(true)
	invoke(t, x.app, "confirmSAS", l)
	invoke(t, y.app, "confirmSAS", r)
	select {
	case <-written:
	case <-time.After(5 * time.Second):
		t.Fatal("no submitted save")
	}
	advanceSAS(t, y.app, "confirming", true)
	check(t, y.leave(t.Context()))
	select {
	case <-x.app.sas.x.room.ctx.Done():
	case <-time.After(5 * time.Second):
		t.Fatal("leave did not invalidate the comparison")
	}
	unblock()
	advanceSAS(t, x.app, "confirming", false)
	x.checkEvent(t, x.event, y, l, "failed", true)
	if len(a.auth.Load().friends) != 1 || x.event["error"] != "VERIFICATION_ENDED" {
		t.Fatal("lost durable result or reported late completion", x.event["error"])
	}
	x.liveRound(t, 1)
	x.noChange(t)
}

func TestRoomSASInvalidTag(t *testing.T) {
	for _, name := range []string{"modified", "truncated", "missing"} {
		t.Run(name, func(t *testing.T) { rejectRoomTag(t, name) })
	}
}

func rejectRoomTag(t *testing.T, name string) {
	f := gateway(t)
	a, _ := f.register(t, "East", nil)
	b, _ := f.register(t, "West", a)
	var forged atomic.Bool
	relayRoom(t, a, nil, func(_ context.Context, path string, data []byte) (int, []byte) {
		if path == "/sas/next" {
			var m struct {
				Kind string `cbor:"kind"`
				Wire []byte `cbor:"wire,omitempty"`
			}
			if unpack(data, &m) == nil && m.Kind == "tag" && len(m.Wire) == 48 {
				switch name {
				case "modified":
					m.Wire[0] ^= 1
				case "truncated":
					m.Wire = m.Wire[:47]
				case "missing":
					m.Wire = nil
				}
				forged.Store(true)
				return 200, pack(m)
			}
		}
		return 0, nil
	})
	x, y := sasPair(t, a, b)
	l, r := beginRoomSAS(t, x, y)
	invoke(t, x.app, "confirmSAS", l)
	invoke(t, y.app, "confirmSAS", r)
	advanceSAS(t, x.app, "confirming", false)
	if !forged.Load() || x.event["error"] != "SAS_TAG_INVALID" || x.event["saved"] != false || x.ctx.Err() != nil ||
		a.auth.Load().book.devices[hx(b.own.ID)].State != seenDevice || len(a.localUnverified()) != 0 {
		t.Fatal("invalid tag changed trust or ended the call", x.event["error"])
	}
	old := x.liveRound(t, 2)
	check(t, x.intent(old, "mute", false))
	voicePath(t, x.roomTest, y.roomTest, old)
	check(t, x.sendMessage(t.Context(), old, chatText, []byte("after failed confirmation")))
	y.message(t, "after failed confirmation", 1)
	x.noChange(t)
	y.noChange(t)
}

func TestRoomSASIdentity(t *testing.T) {
	for _, name := range []string{"root", "certificate", "chain", "device", "revoked"} {
		t.Run(name, func(t *testing.T) {
			f := gateway(t)
			a, _ := f.register(t, "Cypress", nil)
			b, _ := f.register(t, "Jade", a)
			x, y := sasPair(t, a, b)
			l, _ := beginRoomSAS(t, x, y)
			k := hx(b.own.ID)
			if name == "revoked" {
				adminWrite(t, x.app, adminForm{Action: "ban-device", Account: hx(b.own.Account), Device: k})
				if !a.v.snapshot().History[f.s.slot(b.own.Account)].Revoked[k] {
					t.Fatal("revocation not durable")
				}
			} else {
				d := *a.auth.Load()
				d.peers = maps.Clone(d.peers)
				p := d.peers[k]
				alter := func(v []byte) []byte { v = bytes.Clone(v); v[0] ^= 1; return v }
				switch name {
				case "root":
					p.Root = alter(p.Root)
				case "certificate":
					p.Hash = alter(p.Hash)
				case "device":
					p.ID = alter(p.ID)
				case "chain":
					p.bundle = alter(p.bundle)
				}
				d.peers[k] = p
				a.install(&d)
			}
			if x.app.confirmSAS(l) == nil {
				t.Fatal("old comparison survived replacement")
			}
			advanceSAS(t, x.app, "compare", false)
			if x.event["saved"] != false || a.auth.Load().book.devices[k].State != seenDevice {
				t.Fatal("stale result saved")
			}
			if name == "revoked" {
				if _, state := a.auth.Load().eligibility(hx(b.own.Account), b.own.ID); state != "blocked" {
					t.Fatal("revocation lost")
				}
			}
		})
	}
}
