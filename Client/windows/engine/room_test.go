//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"sync"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type roomTest struct {
	*admission
	chat, changes chan obj
	mu            sync.Mutex
	snapshots     []obj
}

func enterTest(t *testing.T, l *login) *roomTest {
	t.Helper()
	return enterRoomTest(t, l, "friends", "")
}

func enterRoomTest(t *testing.T, l *login, room, password string) *roomTest {
	t.Helper()
	return enterWithMedia(
		t,
		l,
		room,
		password,
		nil,
	)
}

func enterWithMedia(t *testing.T, l *login, room, password string, media roomMedia) *roomTest {
	t.Helper()
	ctx := t.Context()
	check(t, l.refresh(ctx))
	_, e := l.preflight(ctx, room, password, false)
	check(t, e)
	entry, e := l.preflight(ctx, room, password, true)
	check(t, e)
	out := &roomTest{chat: make(chan obj, 20), changes: make(chan obj, 20)}
	out.admission = l.admission(room, entry, media, func(kind string, v any) {
		if kind == "room" {
			out.mu.Lock()
			out.snapshots = append(out.snapshots, v.(obj))
			out.mu.Unlock()
		}
		if kind == "securityChanged" {
			out.changes <- v.(obj)
		}
		if kind == "chat" {
			select {
			case out.chat <- v.(obj):
			default:
			}
		}
	})
	out.files = newLibrary(out.admission, t.TempDir())
	out.start()
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		defer cancel()
		out.leave(ctx)
	})
	return out
}
func (r *roomTest) wait(t *testing.T, condition func(obj) bool) obj {
	t.Helper()
	limit := time.After(12 * time.Second)
	for {
		view := r.viewData()
		if condition(view) {
			return view
		}
		select {
		case <-r.ctx.Done():
			t.Fatalf("room %s: %v, state %s", r.l.user.Name, context.Cause(r.ctx), view["status"])
		case <-limit:
			t.Fatalf("room timeout: %v, %v", r.l.user.Name, view["status"])
		case <-time.After(15 * time.Millisecond):
		}
	}
}
func (r *roomTest) liveRound(t *testing.T, n int) string {
	t.Helper()
	return r.wait(t, func(view obj) bool { return view["ready"] == true && len(view["peers"].([]obj)) == n })["group"].(string)
}
func (r *roomTest) message(t *testing.T, text string, count int) {
	t.Helper()
	select {
	case item := <-r.chat:
		if item["text"] != text || len(item["audience"].([]obj)) != count {
			t.Fatal("chat audience or body changed")
		}
	case <-time.After(4 * time.Second):
		t.Fatal("missing chat", context.Cause(r.ctx))
	}
}
func TestRoomLifecycle(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	a, _ := f.register(t, "Apple", nil)
	b, _ := f.register(t, "Birch", a)
	c, _ := f.register(t, "Cherry", a)
	verifyFriends(t, a, b)
	verifyFriends(t, a, c)
	x := enterTest(t, a)
	first := x.liveRound(t, 1)
	check(t, x.sendMessage(ctx, first, chatText, []byte("before")))
	x.message(t, "before", 0)
	y := enterTest(t, b)
	second := y.liveRound(t, 2)
	if second == first || x.liveRound(t, 2) != second {
		t.Fatal("round mismatch")
	}
	if e := x.sendMessage(ctx, first, chatText, []byte("stale")); !errors.Is(e, noPermit) {
		t.Fatal("stale send")
	}
	wait, resume := holdReport(t, c)
	z := enterTest(t, c)
	wait()
	if z.viewData()["ready"] == true || z.sendMessage(ctx, second, chatText, []byte("early")) == nil {
		t.Fatal("waiting entry received permission")
	}
	check(t, x.sendMessage(ctx, second, chatText, []byte("仍可交谈")))
	x.message(t, "仍可交谈", 1)
	y.message(t, "仍可交谈", 1)
	resume()
	third := z.liveRound(t, 3)
	if third != x.liveRound(t, 3) || third != y.liveRound(t, 3) {
		t.Fatal("addition failed")
	}
	for _, r := range []*roomTest{x, y, z} {
		r.expectSecurity(t, "limited", 2, 3)
		if r != z {
			r.expectChange(t, 1, "verified", "limited", 2, 3)
		}
	}
	check(t, z.sendMessage(ctx, third, chatText, []byte("joined")))
	for _, p := range []*roomTest{x, y, z} {
		p.message(t, "joined", 2)
	}
	check(t, z.leave(ctx))
	fourth := x.liveRound(t, 2)
	if fourth == third || y.liveRound(t, 2) != fourth {
		t.Fatal("rebuild")
	}
	for _, r := range []*roomTest{x, y} {
		r.expectSecurity(t, "verified", 1, 1)
		r.expectChange(t, 2, "limited", "verified", 1, 1)
	}
	check(t, y.leave(ctx))
	x.liveRound(t, 1)
	x.expectSecurity(t, "solo", 0, 0)
	for _, r := range []*roomTest{x, y, z} {
		r.noChange(t)
	}
	check(t, x.leave(ctx))
}

func TestWindowsPasswordRoomTargets(t *testing.T) {
	ctx := t.Context()
	f := gateway(t)
	a, _ := f.register(t, "Pine", nil)
	b, _ := f.register(t, "Maple", a)
	c, _ := f.register(t, "Spruce", a)
	create, err := a.prepare(ctx, "room/create", obj{"name": "Forest"})
	check(t, err)
	check(t, a.commit(ctx, create))
	panel, err := a.admin(ctx)
	check(t, err)
	var room string
	for _, row := range panel["rooms"].([]obj) {
		if row["name"] == "Forest" {
			room = row["room"].(string)
		}
	}
	if room == "" || room == "friends" {
		t.Fatal("expected a separate room")
	}
	const password = "synthetic-forest-passphrase"
	set, err := a.prepare(ctx, "room/password", obj{"room": room, "password": password})
	check(t, err)
	check(t, a.commit(ctx, set))
	if _, err := b.preflight(ctx, room, "wrong-passphrase", false); errorCode(err) != "DENIED" {
		t.Fatal("wrong password did not fail at preflight", err)
	}

	x := enterRoomTest(t, a, room, password)
	previous := x.liveRound(t, 1)
	y := enterRoomTest(t, b, room, password)
	confirmed := func(done int, peers ...*roomTest) {
		t.Helper()
		n := len(peers)
		round := x.liveRound(t, n)
		if round == previous {
			t.Fatal("reused the previous round after membership change")
		}
		previous = round
		for _, p := range peers {
			if p.liveRound(t, n) != round {
				t.Fatal("different rounds in the password room")
			}
			p.expectSecurity(t, "limited", done, n*(n-1)/2)
			p.noChange(t)
		}
	}
	confirmed(0, x, y)
	z := enterRoomTest(t, c, room, password)
	confirmed(0, x, y, z)
	check(t, z.sendMessage(ctx, previous, chatText, []byte("forest")))
	for _, p := range []*roomTest{x, y, z} {
		p.message(t, "forest", 2)
	}
	left, right := sasClient(t, x), sasClient(t, z)
	l, r := beginRoomSAS(t, left, right)
	finishRoomSAS(t, left, right, l, r)
	for _, p := range []*roomTest{x, y, z} {
		p.expectSecurity(t, "limited", 1, 3)
	}
	check(t, z.leave(ctx))
	confirmed(0, x, y)
	rejoined := enterRoomTest(t, c, room, password)
	if rejoined.entry == z.entry {
		t.Fatal("reused an old entry")
	}
	confirmed(1, x, y, rejoined)
}

func TestGroupBoundaries(t *testing.T) {
	self := store.Place{Account: hx(id()), Entry: hx(id()), Device: id(), Admitted: true}
	d := &device{Account: key(self.Account), ID: self.Device}
	s := group.State{VoiceProfile: group.VoiceProfile, Revision: 1, Session: id(), Members: []store.Place{self}, Waiting: []group.WaitingEntry{}, Active: hx(id()), Hash: digest(id())}
	if _, e := validateState(&s, self.Entry, d); e != nil {
		t.Fatal(e)
	}
	for i, change := range []func(*group.State){
		func(v *group.State) { v.Revision = 0 },
		func(v *group.State) { v.Members = append(v.Members, self) },
		func(v *group.State) { v.Base = v.Active },
		func(v *group.State) { v.Hash = bytes.Repeat([]byte{1}, 47) },
		func(v *group.State) { v.VoiceProfile = "chirp-voice-tree-v1" },
		func(v *group.State) { v.VoiceProfile = "" }} {
		x := s
		change(&x)
		if _, e := validateState(&x, self.Entry, d); e == nil {
			t.Fatal(fmt.Sprintf("invalid state %d", i))
		}
	}
}

func TestRemovalBeforeRosterEvent(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	admin, _ := f.register(t, "海星", nil)
	b, _ := f.register(t, "潮汐", admin)
	c, _ := f.register(t, "水鸟", admin)
	verifyFriends(t, admin, b)
	verifyFriends(t, admin, c)
	verifyFriends(t, b, c)
	x := enterTest(t, admin)
	x.liveRound(t, 1)
	y := enterTest(t, b)
	y.liveRound(t, 2)
	z := enterTest(t, c)
	old := z.liveRound(t, 3)
	if x.liveRound(t, 3) != old || y.liveRound(t, 3) != old {
		t.Fatal("different active memberships")
	}
	check(t, x.intent(old, "mute", false))
	kick, err := admin.prepare(ctx, "room/kick", obj{"room": "friends", "entry_id": z.entry})
	check(t, err)
	// Force the local withdrawal to win over /room/events. The real commit
	// below also processes the receipt and exercises duplicate notification.
	x.withdraw(func(p store.Place) bool { return p.Entry == z.entry })
	if x.viewData()["ready"] == true || x.viewData()["playbackDeadline"] != int64(0) && x.viewData()["playbackDeadline"] != nil {
		t.Fatal("permit or receive grace survived attempted removal")
	}
	if x.sealVoice(old, []byte{0xf8, 0xff, 0xfe}, func([]byte) { t.Fatal("voice delivered after removal") }) ||
		!errors.Is(x.sendMessage(ctx, old, chatText, []byte("retired")), noPermit) {
		t.Fatal("still authorized after removal")
	}
	check(t, admin.commit(ctx, kick))
	round := x.liveRound(t, 2)
	if round == old || round != y.liveRound(t, 2) {
		t.Fatal("remaining members failed to rebuild")
	}
	check(t, y.sendMessage(ctx, round, chatText, []byte("新名单")))
	x.message(t, "新名单", 1)
	select {
	case <-z.ctx.Done():
	case <-time.After(5 * time.Second):
		t.Fatal("removed admission still active")
	}
}

func TestActiveRoundPinsVerifiedBundle(t *testing.T) {
	l := &login{own: &device{Account: id(), ID: id()}}
	self := store.Place{Entry: hx(id()), Account: hx(l.own.Account), Device: l.own.ID}
	peerID := id()
	other := store.Place{Entry: hx(id()), Account: hx(id()), Device: peerID}
	own := peer{friend: friend{Account: l.own.Account, ID: l.own.ID, Hash: l.own.fingerprint()}, bundle: l.own.bundle()}
	expected := peer{friend: friend{ID: peerID, Account: key(other.Account), Hash: digest(id()), Root: make([]byte, 2592)}, bundle: id()}
	pins := map[string]peer{other.Entry: expected}
	r := &admission{l: l, entry: self.Entry, ctx: t.Context()}
	members := []store.Place{self, other}
	install := func(p peer) {
		l.install(&directory{until: ticks() + 30000, wall: nowMS() + 30000,
			peers: map[string]peer{hx(self.Device): own, hx(peerID): p}, book: trustBook{devices: map[string]trustRecord{hx(peerID): pinOf(p.friend, verifiedDevice)}, roots: map[string][]byte{other.Account: digest(p.Root)}}})
	}
	install(expected)
	if !r.trustsRoster(members, pins) {
		t.Fatal("matching pins failed")
	}
	swapped := expected
	swapped.bundle = id()
	install(swapped)
	if r.trustsRoster(members, pins) {
		t.Fatal("different bundle passed the active round")
	}
	swapped = expected
	swapped.Hash = digest(id())
	install(swapped)
	if r.trustsRoster(members, pins) {
		t.Fatal("newer directory replaced the active certificate")
	}
}
