//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"slices"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/pion/webrtc/v4"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestReportProjection(t *testing.T) {
	var full securityState
	var ten []store.Place
	for i := range 10 {
		mask := uint16(1023 ^ (1 << i))
		status := "fresh"
		if i == 4 {
			status = "local"
		}
		ten = append(ten, store.Place{Entry: hx(trustID(i + 1))})
		full.rows = append(full.rows, trustRow{Revision: 1, Mask: &mask, Remaining: 100, Status: status})
	}
	if level, done, pairs, mine := full.progress(ten, ten[4].Entry, 1); level != "verified" || done != 45 || len(pairs) != 45 || len(mine) != 0 {
		t.Fatal("incomplete ten member projection")
	}
	*full.rows[0].Mask &^= 2
	*full.rows[1].Mask &^= 1
	full.rows[0].Remaining = 30
	for _, now := range []int64{1, 30, 99, 100} {
		_, _, pairs, _ := full.progress(ten, ten[4].Entry, now)
		if now < 100 && pairs[0]["incompleteDeadline"] != int64(100) ||
			now == 100 && (pairs[0]["state"] != "pending" || pairs[0]["incompleteDeadline"] != nil) {
			t.Fatal("remote incomplete evidence expiry", now, pairs[0])
		}
	}
	a := &activeRound{rosterRevision: 4, scopeHash: digest(id())}
	for i := 1; i <= 3; i++ {
		a.members = append(a.members, store.Place{Entry: hx(trustID(i))})
	}
	entry := a.members[0].Entry
	for _, tc := range []struct {
		masks      []int
		level      string
		done, mine int
	}{
		{[]int{2, 1, 0}, "limited", 1, 1},
		{[]int{6, 1, 0}, "limited", 1, 0},
		{[]int{6, 1, 1}, "limited", 2, 0},
		{[]int{6, 5, 3}, "verified", 3, 0},
		{[]int{0, 0, 0}, "limited", 0, 2},
	} {
		rows := []any{[]any{1, tc.masks[0], 0, "local"}, []any{3, tc.masks[1], 20, "fresh"}, []any{2, tc.masks[2], 10, "fresh"}}
		verified, err := a.decodeRows(array(4, a.scopeHash, rows), entry, uint16(tc.masks[0]))
		check(t, err)
		s := securityState{rows: verified, sampled: 100}
		level, done, pairs, mine := s.progress(a.members, entry, 109)
		if level != tc.level || done != tc.done || len(mine) != tc.mine || len(pairs) != 3 ||
			pairs[1]["a"] != entry || pairs[1]["b"] != a.members[2].Entry {
			t.Fatal("bad pair projection", tc.masks, level, done, pairs, mine)
		}
		if level == "verified" {
			level, done, pairs, _ = s.progress(a.members, entry, 110)
			if level != "pending" || done != 1 || pairs[2]["state"] != "pending" {
				t.Fatal("extended remote evidence")
			}
			s.rows[2] = trustRow{Revision: 2, Status: "conflict"}
			if level, _, _, _ = s.progress(a.members, entry, 110); level != "unsafe" {
				t.Fatal("conflict presented as a stable grade")
			}
		}
	}
	local, remote := []any{1, 6, 0, "local"}, []any{1, 5, 1, "fresh"}
	all := []any{local, remote, []any{1, 3, 1, "fresh"}}
	for _, bad := range [][]byte{array(3, a.scopeHash, all), array(4, digest(id()), all), array(4, a.scopeHash, all[:2])} {
		if _, err := a.decodeRows(bad, entry, 6); err == nil {
			t.Fatal("accepted stale roster")
		}
	}
	for _, bad := range []any{[]any{1, 7, 1, "fresh"}, []any{1, 8, 1, "fresh"}, []any{1, 5, 0, "fresh"},
		[]any{0, 5, 10, "fresh"}, []any{1, 5, 0, "local"}, []any{1, 5, 0, "pending"}, []any{1, nil, 0, "other"}} {
		all[1] = bad
		if _, err := a.decodeRows(array(4, a.scopeHash, all), entry, 6); err == nil {
			t.Fatal("accepted bad peer row", bad)
		}
	}
	all[1] = remote
	if _, err := a.decodeRows(array(4, a.scopeHash, all), entry, 2); err == nil {
		t.Fatal("ignored local store")
	}
	for _, result := range []string{"trusted", "missing", "unknown", "blocked", "unavailable", "eligible"} {
		w := group.WaitingEntry{Status: "queued", Pairs: []group.PairView{{Peer: entry, WaitingResult: result, MemberResult: "eligible"}}}
		if (validateWaiting(w, a.members[:1], 1, false) == nil) != (result == "eligible") {
			t.Fatal("wrong queue eligibility", result)
		}
		w.Status = "checking"
		if (validateWaiting(w, a.members[:1], 1, false) == nil) != (result == "blocked" || result == "unavailable") {
			t.Fatal("wrong checking state", result)
		}
	}
	for _, active := range []bool{true, false} {
		if validTrustBoxes(nil, 0, active) || !validTrustBoxes([][]byte{}, 0, active) ||
			validTrustBoxes([][]byte{nil}, 1, active) != active || validTrustBoxes([][]byte{make([]byte, 42)}, 1, active) ||
			validTrustBoxes([][]byte{make([]byte, 26)}, 1, active) == active {
			t.Fatal("trust envelope accepted wrong shape")
		}
	}
}

func TestWindowsReportRecovery(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Crown", nil)
	b, _ := f.register(t, "Dune", a)
	verifyFriends(t, a, b)
	var drop atomic.Bool
	var count atomic.Int32
	var retained atomic.Pointer[[]byte]
	relayRoom(t, a, nil, func(_ context.Context, path string, data []byte) (int, []byte) {
		if path != "/room/group/permit" {
			return 0, nil
		}
		var p permit
		if unpack(data, &p) != nil || len(p.TrustBoxes) == 0 || p.TrustBoxes[0] == nil {
			return 0, nil
		}
		if !drop.Load() {
			retained.Store(&p.TrustBoxes[0])
			return 0, nil
		}
		switch count.Add(1) % 3 {
		case 0:
			p.TrustBoxes[0] = nil
		case 1:
			p.TrustBoxes[0] = *retained.Load()
		case 2:
			p.TrustBoxes[0][41] ^= 1
		}
		return 200, pack(p)
	})
	x := enterTest(t, a)
	x.liveRound(t, 1)
	y := enterTest(t, b)
	old := x.liveRound(t, 2)
	y.liveRound(t, 2)
	x.wait(t, func(_ obj) bool { return retained.Load() != nil })
	x.expectSecurity(t, "verified", 1, 1)
	drop.Store(true)
	s := x.expectSecurity(t, "pending", 0, 1)
	if len(s["myPending"].([]string)) != 0 || x.liveRound(t, 2) != old {
		t.Fatal("unknown status created a local task or stopped permissions")
	}
	x.wait(t, func(_ obj) bool { return count.Load() >= 3 })
	x.expectSecurity(t, "pending", 0, 1)
	check(t, y.intent(old, "mute", false))
	voicePath(t, y, x, old)
	check(t, x.sendMessage(t.Context(), old, chatText, []byte("reports missing")))
	y.message(t, "reports missing", 1)
	drop.Store(false)
	x.expectSecurity(t, "verified", 1, 1)
	x.noChange(t)
	y.noChange(t)
}

func voicePath(t *testing.T, from, to *roomTest, groupID string) {
	t.Helper()
	opus := []byte{0xf8, 0xff, 0xfe}
	var wire []byte
	if !from.sealVoice(groupID, opus, func(packet []byte) { wire = bytes.Clone(packet) }) || len(wire) != len(opus)+30 {
		t.Fatal("no protected uplink")
	}
	receive := func(packet []byte) bool {
		return to.openVoice(from.entry, webrtc.MimeTypeOpus, packet, func() bool { return true }, func(d voiceDelivery, plain []byte) {
			group, end := d.source, d.until
			if group != groupID || end <= ticks() || !bytes.Equal(plain, opus) {
				t.Fatal("bad downlink")
			}
		})
	}
	bad := bytes.Clone(wire)
	bad[len(bad)-1] ^= 1
	if receive(bad) || !receive(wire) || receive(wire) {
		t.Fatal("failed speech tag or replay checks")
	}
}

func TestWindowsWarningOrder(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Violet", nil)
	b, _ := f.register(t, "Gray", a)
	c, _ := f.register(t, "Blue", a)
	verifyFriends(t, a, b)
	x := enterTest(t, a)
	x.liveRound(t, 1)
	y := enterTest(t, b)
	old := x.liveRound(t, 2)
	y.liveRound(t, 2)
	for _, p := range []*roomTest{x, y} {
		check(t, p.intent(old, "mute", false))
	}
	z := enterTest(t, c)
	next := x.liveRound(t, 3)
	event := x.expectChange(t, 1, "verified", "limited", 1, 3)
	y.liveRound(t, 3)
	y.expectChange(t, 1, "verified", "limited", 1, 3)
	z.liveRound(t, 3)
	ack := arguments{Room: x.room, Entry: x.entry, Session: event["session"].(string), RosterRevision: event["rosterRevision"].(uint64), EventID: 1, Result: "started"}
	for _, alter := range []func(*arguments){
		func(a *arguments) { a.Room = "elsewhere" }, func(a *arguments) { a.Entry = z.entry },
		func(a *arguments) { a.Session = hx(id()) }, func(a *arguments) { a.RosterRevision-- },
		func(a *arguments) { a.EventID++ }, func(a *arguments) { a.Result = "invalid" },
	} {
		bad := ack
		alter(&bad)
		if x.securityAck(bad) == nil {
			t.Fatal("stale acknowledgement")
		}
	}
	deny := func(r *roomTest) {
		if r.sealVoice(next, []byte{0xf8, 0xff, 0xfe}, func([]byte) { t.Error("queued a blocked frame") }) {
			t.Fatal("first frame before warning")
		}
	}
	deny(x)
	deny(y)
	check(t, x.securityAck(ack))
	if x.securityAck(ack) == nil || z.viewData()["muted"] != true {
		t.Fatal("reused ack or automatic microphone")
	}
	voicePath(t, x, z, next)
	voicePath(t, x, y, next)
	deny(y)
	y.gate.Lock()
	cutoff := y.security.waitUntil
	wait := cutoff - ticks()
	y.gate.Unlock()
	if wait <= 0 || wait > 300 {
		t.Fatal("warning deadline outside budget", wait)
	}
	time.Sleep(time.Duration(wait+25) * time.Millisecond)
	late := ack
	late.Entry = y.entry
	if y.securityAck(late) == nil {
		t.Fatal("accepted acknowledgement after timeout")
	}
	voicePath(t, y, x, next)
	t.Logf("timeout budget 300 ms, late acknowledgement rejected, fresh authenticated frame at +%d ms", ticks()-cutoff+300)
	z.noChange(t)
	for _, p := range []*roomTest{x, y} {
		p.noChange(t)
	}
}

func TestWindowsStableLevels(t *testing.T) {
	r := &admission{live: &activeRound{session: id(), rosterRevision: 2}}
	for _, level := range []string{"solo", "pending", "verified", "pending", "verified", "pending", "limited", "limited", "pending", "verified", "solo", "limited"} {
		check(t, r.recordLevel(level, 0, 1))
	}
	if len(r.security.changes) != 2 || r.security.sequence != 2 || r.security.changes[0]["to"] != "limited" || r.security.changes[1]["to"] != "verified" {
		t.Fatal("stable levels fabricated, coalesced or replayed", r.security.changes)
	}
}

func TestWindowsWarningFallback(t *testing.T) {
	for _, result := range []string{"muted", "unavailable", "failed"} {
		t.Run(result, func(t *testing.T) {
			r := &admission{ctx: t.Context(), room: "test", entry: hx(id()), live: &activeRound{session: id(), rosterRevision: 4}}
			for _, level := range []string{"verified", "limited", "verified", "limited"} {
				check(t, r.recordLevel(level, 0, 1))
			}
			r.security.waitUntil = ticks() + 300
			ack := arguments{Room: r.room, Entry: r.entry, Session: hx(r.live.session), RosterRevision: 4, EventID: 1, Result: result}
			if r.securityAck(ack) == nil || r.security.warning != 3 {
				t.Fatal("old acknowledgement released the new warning")
			}
			ack.EventID = 3
			check(t, r.securityAck(ack))
			if r.security.warning != 0 || r.securityAck(ack) == nil || r.wantMic || r.mic || r.grant != 0 || r.voiceAllowed("") {
				t.Fatal("fallback replayed, unmuted or granted permission")
			}
		})
	}
}

func TestWindowsLimitedAddition(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Stone", nil)
	b, _ := f.register(t, "Sand", a)
	c, _ := f.register(t, "Lake", a)
	d, _ := f.register(t, "Bay", a)
	var members []*roomTest
	for _, user := range []*login{a, b, c, d} {
		members = append(members, enterTest(t, user))
		n := len(members)
		for _, p := range members {
			p.liveRound(t, n)
			if n > 1 {
				p.expectSecurity(t, "limited", 0, n*(n-1)/2)
			}
			p.noChange(t)
		}
	}
}

func TestWindowsAllVerified(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Ocean", nil)
	b, _ := f.register(t, "Forest", a)
	c, _ := f.register(t, "Peak", a)
	verifyFriends(t, a, b)
	verifyFriends(t, a, c)
	verifyFriends(t, b, c)
	var all []*roomTest
	for _, l := range []*login{a, b, c} {
		p := enterTest(t, l)
		all = append(all, p)
		p.liveRound(t, len(all))
	}
	for _, p := range all {
		p.liveRound(t, 3)
		s := p.expectSecurity(t, "verified", 3, 3)
		if len(s["myPending"].([]string)) != 0 || slices.ContainsFunc(s["pairs"].([]obj), func(row obj) bool { return row["state"] != "complete" }) {
			t.Fatal("incomplete pair in verified roster")
		}
		p.noChange(t)
	}
}

// Inspect every published frame, including unready states that a poll
// for the first successful grant would miss.
func (r *roomTest) checkRotationViews(t *testing.T, next, level string, done int, missing bool) {
	t.Helper()
	r.mu.Lock()
	defer r.mu.Unlock()
	count, pending := 0, 0
	for _, v := range r.snapshots {
		if v["group"] != next {
			continue
		}
		count++
		security := v["security"].(obj)
		if v["ready"] != true || v["continuous"] != true || v["deadline"].(int64) <= v["sampledAt"].(int64) {
			t.Fatal("lost first permit during rotation", count)
		}
		if missing && security["level"] == "pending" && security["done"] == 0 {
			pending++
		} else if security["level"] != level || security["done"] != done {
			t.Fatal("transient security change", count, security["level"], security["done"])
		}
		for _, peer := range v["peers"].([]obj) {
			if !missing && (peer["mic"] == nil || peer["listening"] == nil) {
				t.Fatal("missing confirmed controls", count)
			}
		}
	}
	if count == 0 || missing && pending == 0 {
		t.Fatal("no cutover sample or missing pending evidence", count, pending)
	}
	t.Logf("%d rotation snapshots, %d pending", count, pending)
}

// Use real rotations for both invitation origins. A later save advances
// the shared row, never the candidate ciphertext sealed at revision one.
func TestWindowsRotationFloor(t *testing.T) {
	if testing.Short() {
		t.Skip("requires the full rotation interval")
	}
	for _, tc := range []struct {
		name          string
		after, across bool
	}{
		{name: "verified before readies"},
		{name: "missing new revision after freeze", after: true},
		{name: "compare across switch", across: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			f := gateway(t)
			a, _ := f.register(t, "Day", nil)
			b, _ := f.register(t, "Night", a)
			var rotating atomic.Bool
			accept, release := make(chan struct{}), make(chan struct{})
			releaseOnce := sync.OnceFunc(func() { close(release) })
			defer releaseOnce()
			// For the missing-revision case both final rows must be frozen
			// before the SAS save, independent of which peer wins the race.
			var frozen atomic.Int32
			for _, l := range []*login{a, b} {
				observed := sync.OnceFunc(func() {
					if frozen.Add(1) == 2 {
						close(accept)
					}
				})
				relayRoom(t, l, func(ctx context.Context, path string, _ []byte) (int, []byte) {
					if path == "/room/group/accept" && rotating.Load() {
						observed()
						select {
						case <-release:
						case <-ctx.Done():
							return 503, pack("BUSY")
						}
					}
					return 0, nil
				}, nil)
			}
			// The fixture owns the extra HTTP/2 hop. Stop monitoring before
			// closing it, exactly as the application does on shutdown.
			for _, l := range []*login{a, b} {
				l.watch(func(string, any) {})
				t.Cleanup(func() { l.cancel(context.Canceled); l.wg.Wait() })
			}
			x := enterTest(t, a)
			x.liveRound(t, 1)
			y := enterTest(t, b)
			original := x.liveRound(t, 2)
			y.liveRound(t, 2)
			start := time.Now()
			x.expectSecurity(t, "limited", 0, 1)
			rotating.Store(true)
			deadline := time.After(70 * time.Second)
			for {
				select {
				case <-deadline:
					t.Fatal("no fully sealed scheduled candidate")
				case <-x.ctx.Done():
					t.Fatal(context.Cause(x.ctx))
				case <-time.After(50 * time.Millisecond):
				}
				v := x.viewData()
				p, ok := v["rotation"].(rotation)
				if ok && p.RotationProgress != nil && p.CandidateKind == "rotate" && p.Ready == 2 && !p.VerifyReady {
					break
				}
			}
			t.Logf("both ready at %.2fs", time.Since(start).Seconds())
			waitAccept := func() {
				select {
				case <-accept:
				case <-time.After(15 * time.Second):
					t.Fatal("missing accept")
				}
			}
			if !tc.after {
				time.Sleep(55*time.Second - time.Since(start))
			} else {
				waitAccept()
			}
			left, right := sasClient(t, x), sasClient(t, y)
			l, r := beginRoomSAS(t, left, right)
			if tc.across {
				check(t, x.intent(original, "mute", false))
				voicePath(t, x, y, original)
				waitAccept()
				releaseOnce()
				for _, p := range []*roomTest{x, y} {
					p.wait(t, func(v obj) bool { return v["group"] != original && v["ready"] == true })
					p.expectSecurity(t, "limited", 0, 1)
					p.noChange(t)
				}
				if left.target(t, right).Verification != l.Verification || right.target(t, left).Verification != r.Verification {
					t.Fatal("rotation changed the comparison target")
				}
				if x.viewData()["muted"] != false || y.viewData()["muted"] != true {
					t.Fatal("rotation during SAS changed microphone choices")
				}
				next := x.liveRound(t, 2)
				voicePath(t, x, y, next)
				for _, p := range []*roomTest{x, y} {
					p.checkRotationViews(t, next, "limited", 0, false)
				}
			}
			finishRoomSAS(t, left, right, l, r)
			for _, p := range []*roomTest{x, y} {
				p.wakePermit()
			}
			for _, p := range []*roomTest{x, y} {
				p.expectSecurity(t, "verified", 1, 1)
				p.expectChange(t, 1, "limited", "verified", 1, 1)
				p.gate.Lock()
				for _, v := range p.security.rows {
					if v.Revision != 2 {
						t.Error("missing revision 2 before switch", v.Revision)
					}
				}
				p.gate.Unlock()
				if !tc.across && p.viewData()["group"] != original {
					t.Fatal("activation before release")
				}
			}
			if tc.across {
				t.Logf("comparison survived switch, both rows at revision 2, %.2fs", time.Since(start).Seconds())
				return
			}
			t.Logf("both active rows at revision 2, %.2fs", time.Since(start).Seconds())
			waitAccept()
			releaseOnce()
			for _, p := range []*roomTest{x, y} {
				v := p.wait(t, func(v obj) bool { return v["group"] != original && v["ready"] == true })
				if !tc.after && v["security"].(obj)["level"] != "verified" {
					t.Fatal("fresh verification lost at cutover")
				}
				p.gate.Lock()
				for _, row := range p.security.rows {
					if row.Revision != 2 {
						t.Error("lost row floor after switch", row.Revision)
					}
				}
				p.gate.Unlock()
			}
			t.Logf("new round at %.2fs, both floors 2", time.Since(start).Seconds())
			for _, p := range []*roomTest{x, y} {
				p.expectSecurity(t, "verified", 1, 1)
				p.noChange(t)
			}
			time.Sleep(time.Second)
			for _, p := range []*roomTest{x, y} {
				p.checkRotationViews(t, p.liveRound(t, 2), "verified", 1, tc.after)
				p.noChange(t)
			}
			t.Logf("verified at %.2fs, no duplicate event", time.Since(start).Seconds())
		})
	}
}
