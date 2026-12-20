//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"fmt"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestWindowsRotationBounds(t *testing.T) {
	me, other, q := hx(id()), hx(id()), id()
	c := &candidate{roster: []store.Place{{Entry: me}, {Entry: other}}}
	c.tQ, c.tA, c.challenge = time.Second, 2*time.Second, q
	row := [][]byte{q, id()}
	check(t, c.observeChallenges(nil, me))
	check(t, c.observeChallenges(row, me))
	check(t, c.observeChallenges(row, me))
	if c.observeChallenges(nil, me) == nil || c.observeChallenges([][]byte{q, id()}, me) == nil ||
		validChallenges([][]byte{q, q}, 2) || validChallenges([][]byte{q, nil}, 2) || validChallenges(row, 1) {
		t.Fatal("changed, incomplete or duplicate challenge")
	}
	c.challenges = nil
	if c.observeChallenges([][]byte{id(), q}, me) == nil {
		t.Fatal("wrong personal slot")
	}
	if !validRotationBoxes([][]byte{}, 0) || validRotationBoxes(nil, 0) || validRotationBoxes([][]byte{nil}, 1) ||
		validRotationBoxes([][]byte{make([]byte, 34)}, 1) {
		t.Fatal("invalid frozen envelope shape")
	}
	at := 2300 * time.Millisecond
	h := at + time.Nanosecond
	init := &group.RotateInit{Entry: me, Challenge: q, RotateBoxes: [][]byte{make([]byte, 35)}}
	raw, err := rotationInit(c, init, at, h, 1500, false)
	check(t, err)
	if !bytes.Equal(raw, array(key(me), q, init.RotateBoxes, nil, 1301, 301, 1, 1500, 0)) {
		t.Fatal("wrong ceiling, null grant or eligibility")
	}
	for _, bad := range []time.Duration{at - 1, c.tQ + 120*time.Second + 1} {
		if _, err := rotationInit(c, init, at, bad, 3000, true); err == nil {
			t.Fatal("clock anomaly ignored")
		}
	}
	if _, err := rotationInit(c, init, at, h, 0, true); err == nil {
		t.Fatal("zero authorization cap")
	}
	for _, tc := range []struct {
		name           string
		left, due      int64
		inFlight, want bool
	}{
		{"fresh", 2400, 500, false, false}, {"low", 1100, 800, false, true},
		{"due", 2400, 200, false, true}, {"join", 2100, 500, true, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			p := &permitLoop{inFlight: tc.inFlight, next: continuousTime() + time.Duration(tc.due)*time.Millisecond, wakeup: make(chan struct{}, 1)}
			r := &admission{grant: ticks() + tc.left, renewals: p}
			c := &candidate{}
			if r.beforeAccept(c) != tc.want || r.beforeAccept(c) != tc.want || (len(p.wakeup) == 1) != (tc.want && !tc.inFlight) {
				t.Fatal("preflight renewal not coalesced")
			}
		})
	}
	for _, tc := range []struct {
		name string
		trip int
		want [4]int
	}{
		{"fast", 50, [4]int{0, 100, 300, 600}}, {"slow", 300, [4]int{0, 300, 600, 900}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			p := &permitLoop{quick: 4, wakeup: make(chan struct{}, 1)}
			for _, start := range tc.want {
				p.wake()
				if p.next != time.Duration(start)*time.Millisecond || len(p.wakeup) != 0 {
					t.Fatal("skipped or early fast exchange")
				}
				p.schedule(p.next, p.next+time.Duration(tc.trip)*time.Millisecond, nil, 1000)
			}
			if p.quick != 0 || p.next != time.Duration(tc.want[3]+1000)*time.Millisecond {
				t.Fatal("did not resume ordinary renewal")
			}
			p.quick = 4
			p.schedule(0, 50*time.Millisecond, offline, 1000)
			if p.quick != 0 || p.next != time.Second {
				t.Fatal("network error did not stop quick exchange")
			}
		})
	}
}

// A common arrival order reversal leaves the last valid echo at +600
// while replies at +1600 and +2600 cannot extend it. The old implementation
// started its next HTTP request exactly as the proof expired at +3600.
func TestWindowsOrdinaryEvidenceDeadline(t *testing.T) {
	var loop permitLoop
	r := &admission{security: securityState{expires: 3600}, audio: map[string]audioStatus{"a": {code: 4, until: 4550}}}
	for _, tc := range []struct{ start, want int64 }{
		{1600, 2600}, {2600, 3300}, {3300, 4300},
	} {
		at := time.Duration(tc.start) * time.Millisecond
		loop.schedule(at, at+2*time.Millisecond, nil, r.nextEvidenceExpiry())
		if loop.next.Milliseconds() != tc.want || r.security.expires != 3600 || loop.quick != 0 {
			t.Fatal("wrong regular schedule or extended evidence", tc.start)
		}
	}
	r.security.expires = 0
	loop.schedule(3600*time.Millisecond, 3610*time.Millisecond, nil, r.nextEvidenceExpiry())
	if loop.next != 4250*time.Millisecond {
		t.Fatal("missed earlier audio expiry")
	}
}

// The gateway, transport and native library are real. Only the indicated
// HTTP response, decision stream or TTL is controlled.
func TestWindowsRotationFaults(t *testing.T) {
	if testing.Short() {
		t.Skip("full rotation interval")
	}
	t.Parallel()
	for _, mode := range []string{"409 first", "old HTTP and late accept", "installed proof expires", "expired proof", "short first permit", "null grant", "frozen retry"} {
		t.Run(mode, func(t *testing.T) {
			t.Parallel()
			f := gateway(t)
			a, _ := f.register(t, "One", nil)
			b, _ := f.register(t, "Two", a)
			verifyFriends(t, a, b)
			var active, arm atomic.Bool
			var beforeName string
			var firstBody atomic.Pointer[[]byte]
			var attempts atomic.Int32
			decision, release := make(chan struct{}), make(chan struct{})
			oldStart, oldDone, acceptDone := make(chan struct{}), make(chan struct{}), make(chan struct{})
			newStart, newRelease := make(chan struct{}), make(chan struct{})
			resume := sync.OnceFunc(func() { close(release) })
			grant := sync.OnceFunc(func() { close(newRelease) })
			defer resume()
			defer grant()
			wait := func(ctx context.Context, signal <-chan struct{}) {
				select {
				case <-signal:
				case <-ctx.Done():
				}
			}
			firstPermit := sync.OnceFunc(func() { close(newStart) })
			accepting := make(chan struct{})
			before := func(ctx context.Context, path string, body []byte) (int, []byte) {
				if !active.Load() {
					return 0, nil
				}
				if path == "/room/group/accept" {
					n := attempts.Add(1)
					if n == 1 {
						firstBody.Store(&body)
						arm.Store(true)
						close(accepting)
					} else if !bytes.Equal(*firstBody.Load(), body) {
						t.Error("retry changed frozen accept")
					}
					switch mode {
					case "old HTTP and late accept":
						wait(ctx, oldStart)
					case "frozen retry":
						if n == 1 {
							return 429, pack("BUSY")
						}
					}
				}
				if path == "/room/group/permit" {
					var q group.ReportRequest
					if unpack(body, &q) != nil {
						t.Error("invalid request")
						return 400, pack("INVALID")
					}
					if q.Round != beforeName {
						firstPermit()
						wait(ctx, newRelease)
					} else if mode == "old HTTP and late accept" && arm.CompareAndSwap(true, false) {
						close(oldStart)
						<-ctx.Done()
						close(oldDone)
						return 503, pack("BUSY")
					}
				}
				return 0, nil
			}
			after := func(ctx context.Context, path string, _ []byte) (int, []byte) {
				if active.Load() && mode == "old HTTP and late accept" && path == "/room/group/accept" {
					<-ctx.Done()
					close(acceptDone)
				}
				return 0, nil
			}
			if mode == "expired proof" {
				// Both submit Q on time but lose their first readies reply.
				// The retry must retain tQ and the complete challenge row.
				delayed := func() roomHook {
					var lost atomic.Bool
					return func(ctx context.Context, path string, _ []byte) (int, []byte) {
						if active.Load() && path == "/room/group/readies" && !lost.Swap(true) {
							<-ctx.Done()
						}
						return 0, nil
					}
				}
				after = delayed()
				relayRoom(t, b, nil, delayed())
			}
			relayDecisions(t, a, before, after, func(ctx context.Context, e *group.Event) {
				if e.Kind != "switch" || e.CandidateKind != "rotate" {
					return
				}
				switch mode {
				case "409 first":
					close(decision)
					wait(ctx, release)
				case "short first permit":
					e.RotateInit.Grant.TTLMS = 1000
				case "null grant":
					e.RotateInit.Grant = nil
				}
			})
			for _, l := range []*login{a, b} {
				l.watch(func(string, any) {})
				t.Cleanup(func() { l.cancel(context.Canceled); l.wg.Wait() })
			}
			x := enterTest(t, a)
			x.liveRound(t, 1)
			y := enterTest(t, b)
			beforeName = x.liveRound(t, 2)
			y.liveRound(t, 2)
			check(t, x.intent(beforeName, "mute", false))
			x.expectSecurity(t, "verified", 1, 1)
			active.Store(true)
			await := func(name string, signal <-chan struct{}, timeout time.Duration) {
				t.Helper()
				select {
				case <-signal:
				case <-x.ctx.Done():
					t.Fatal(name, context.Cause(x.ctx))
				case <-time.After(timeout):
					t.Fatal("timeout", name)
				}
			}
			await("accept", accepting, 75*time.Second)
			x.gate.Lock()
			old, loop := x.live, x.renewals
			x.gate.Unlock()
			switch mode {
			case "409 first":
				await("committed", decision, time.Second)
				x.wakePermit()
				x.wait(t, func(v obj) bool { return v["group"] == beforeName && v["ready"] == false })
				x.gate.Lock()
				held := x.suspended && x.receiveOnly && x.playbackDeadline() > ticks()
				x.gate.Unlock()
				if !held || x.sealVoice(beforeName, []byte{248}, func([]byte) {}) {
					t.Fatal("409 failed to stop only the old sender")
				}
				resume()
			case "old HTTP and late accept":
				x.wakePermit()
				await("old permit", oldStart, time.Second)
				await("old cancelled", oldDone, time.Second)
				await("accept cancelled", acceptDone, time.Second)
			case "frozen retry":
				check(t, x.intent("", "mute", true))
			}
			await("immediate permit", newStart, 1500*time.Millisecond)
			v := x.viewData()
			next := v["group"].(string)
			want := mode == "installed proof expires" || mode == "expired proof" || mode == "old HTTP and late accept" || mode == "frozen retry"
			pending := !want || mode == "expired proof"
			if beforeName == next || v["ready"] != want || v["continuous"] != want ||
				(v["security"].(obj)["level"] == "pending") != pending || v["muted"] != (mode == "frozen retry") {
				t.Fatal("wrong first snapshot", v["ready"], v["continuous"], v["security"].(obj)["level"], v["muted"])
			}
			if mode == "old HTTP and late accept" {
				x.gate.Lock()
				late := &serviceError{status: 409, wire: pack(group.RoundReplaced{Code: "ROUND_REPLACED", Session: old.session, Entry: x.entry, Round: old.name, Replacement: next, Hash: x.live.hash})}
				err := x.finishPermit(loop, loop.sequence, old, 0, nil, permit{}, late)
				if err == nil {
					err = x.finishPermit(loop, loop.sequence, old, 0, nil, permit{}, nil)
				}
				if err == nil {
					err = x.finishPermit(x.renewals, x.renewals.sequence-1, x.live, 0, nil, permit{}, late)
				}
				x.gate.Unlock()
				check(t, err)
			}
			if x.sealVoice(next, []byte{248}, func([]byte) {}) != (want && mode != "frozen retry") ||
				x.sealVoice(beforeName, []byte{248}, func([]byte) {}) {
				t.Fatal("unexpected pre-renewal sender")
			}
			if mode == "installed proof expires" {
				security := v["security"].(obj)
				deadline := security["deadline"].(int64)
				if deadline <= ticks() || deadline > v["sampledAt"].(int64)+1000 {
					t.Fatal("initial proof outside original lifetime")
				}
				for _, peer := range v["peers"].([]obj) {
					if peer["self"] != true && (peer["audioDeadline"] == nil || peer["verificationDeadline"] == nil) {
						t.Fatal("missing personal evidence deadlines")
					}
				}
				x.wait(t, func(obj) bool {
					x.mu.Lock()
					defer x.mu.Unlock()
					last := x.snapshots[len(x.snapshots)-1]
					if last["group"] != next || last["ready"] != true || last["security"].(obj)["level"] != "pending" {
						return false
					}
					for _, peer := range last["peers"].([]obj) {
						if peer["self"] != true && (peer["mic"] != nil || peer["listening"] != nil) {
							return false
						}
					}
					return last["sampledAt"].(int64) >= deadline
				})
			}
			grant()
			x.expectSecurity(t, "verified", 1, 1)
			if mode == "frozen retry" && (attempts.Load() != 2 || x.viewData()["muted"] != true) {
				t.Fatal("lost mute or changed retry count")
			}
			if mode != "frozen retry" {
				y.wait(t, func(v obj) bool { return v["group"] == next && v["ready"] == true })
				voicePath(t, x, y, next)
			}
			x.noChange(t)
			t.Logf("before ordinary reply: permit=%v pending=%v attempts=%d", want, pending, attempts.Load())
		})
	}
}

func TestWindowsRotationControls(t *testing.T) {
	if testing.Short() {
		t.Skip("full rotation interval")
	}
	t.Parallel()
	for _, n := range []int{2, 3, 10} {
		t.Run(fmt.Sprint(n), func(t *testing.T) {
			t.Parallel()
			f := gateway(t)
			var admin *login
			var members []*roomTest
			var old string
			for i := range n {
				l, _ := f.register(t, fmt.Sprintf("Guest%d", i), admin)
				if admin == nil {
					admin = l
				}
				l.watch(func(string, any) {})
				p := enterTest(t, l)
				members = append(members, p)
				old = p.liveRound(t, i+1)
			}
			for i, p := range members {
				p.liveRound(t, n)
				check(t, p.intent(old, "mute", i%2 == 0))
				check(t, p.intent(old, "listening", i%3 != 0))
				p.wakePermit()
			}
			start := time.Now()
			for _, p := range members {
				for p.viewData()["group"] == old {
					if time.Since(start) > 75*time.Second {
						t.Fatal("no switch")
					}
					select {
					case <-p.ctx.Done():
						t.Fatal(context.Cause(p.ctx))
					case <-time.After(50 * time.Millisecond):
					}
				}
			}
			time.Sleep(1300 * time.Millisecond)
			for i, p := range members {
				next := p.liveRound(t, n)
				p.checkRotationViews(t, next, "limited", 0, false)
				p.noChange(t)
				p.mu.Lock()
				for _, v := range p.snapshots {
					if v["group"] != next {
						continue
					}
					for _, peer := range v["peers"].([]obj) {
						for j, other := range members {
							if peer["id"] == other.entry && (peer["mic"] != (j%2 != 0) || peer["listening"] != (j%3 != 0)) {
								t.Errorf("changed controls %d to %d", j, i)
							}
						}
					}
				}
				p.mu.Unlock()
				if p.sealVoice(next, []byte{248}, func([]byte) {}) != (i%2 != 0) {
					t.Fatal("changed sender")
				}
			}
		})
	}
}

func TestWindowsPermitDenial(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "West", nil)
	b, _ := f.register(t, "East", a)
	var refuse atomic.Bool
	relayRoom(t, a, func(ctx context.Context, path string, _ []byte) (int, []byte) {
		if refuse.Load() {
			if path == "/room/group/permit" {
				return 403, pack("DENIED")
			}
			if path == "/room/group/state" {
				<-ctx.Done()
			}
		}
		return 0, nil
	}, nil)
	x := enterTest(t, a)
	x.liveRound(t, 1)
	y := enterTest(t, b)
	old := x.liveRound(t, 2)
	y.liveRound(t, 2)
	check(t, x.intent(old, "mute", false))
	check(t, y.intent(old, "mute", false))
	voicePath(t, x, y, old)
	var packet []byte
	if !y.sealVoice(old, []byte{248}, func(b []byte) { packet = b }) {
		t.Fatal("no old packet")
	}
	refuse.Store(true)
	x.wakePermit()
	x.wait(t, func(v obj) bool { return v["ready"] == false && v["security"].(obj)["level"] == "unsafe" })
	x.gate.Lock()
	stopped := x.deniedAt != 0 && x.renewals == nil && x.playbackDeadline() == 0 && !x.receiveOnly
	x.gate.Unlock()
	if !stopped || x.sealVoice(old, []byte{248}, func([]byte) {}) ||
		x.openVoice(y.entry, "audio/opus", packet, func() bool { return true }, func(voiceDelivery, []byte) {}) {
		t.Fatal("403 retained a direction before roster reconciliation")
	}
}
