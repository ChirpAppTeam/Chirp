//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type roomTest struct {
	*admission
	chat chan obj
}

func enterTest(t *testing.T, l *login) *roomTest {
	ctx := t.Context()
	check(t, l.refresh(ctx))
	_, e := l.preflight(ctx, "friends", "", false)
	check(t, e)
	entry, e := l.preflight(ctx, "friends", "", true)
	check(t, e)
	out := &roomTest{chat: make(chan obj, 20)}
	out.admission = l.admission("friends", entry, nil, func(kind string, v any) {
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
			t.Fatalf("room %s: %v, state %s, candidate %v", r.l.user.Name, context.Cause(r.ctx), view["status"], view["candidate"])
		case <-limit:
			t.Fatalf("room timeout: %v, %v, %v", r.l.user.Name, view["status"], view["candidate"])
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
	z := enterTest(t, c)
	z.wait(t, func(v obj) bool { return v["status"] == "verification" })
	check(t, x.sendMessage(ctx, second, chatText, []byte("仍可交谈")))
	x.message(t, "仍可交谈", 1)
	y.message(t, "仍可交谈", 1)
	verifyFriends(t, a, c)
	verifyFriends(t, b, c)
	third := z.liveRound(t, 3)
	if third != x.liveRound(t, 3) || third != y.liveRound(t, 3) {
		t.Fatal("addition failed")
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
	check(t, y.leave(ctx))
	x.liveRound(t, 1)
	check(t, x.leave(ctx))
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
	own := peer{friend: friend{Account: l.own.Account, ID: l.own.ID}}
	expected := peer{friend: friend{ID: peerID, Account: key(other.Account), Hash: digest(id()), Root: id()}, bundle: id()}
	pins := map[string]peer{other.Entry: expected}
	r := &admission{l: l, entry: self.Entry, ctx: t.Context()}
	members := []store.Place{self, other}
	install := func(p peer) {
		l.install(&directory{until: ticks() + 30000, wall: nowMS() + 30000,
			peers: map[string]peer{hx(self.Device): own, hx(peerID): p}, friends: []friend{p.friend}})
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
