//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"context"
	"errors"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestAcceptAfterRateLimit(t *testing.T) {
	busy := serviceFailure(429, pack("BUSY"))
	c := &candidate{checked: true}
	count := 0
	if err := c.accept(func() error { count++; return busy }); err != nil || c.accepted || count != 1 {
		t.Fatalf("pre-commit refusal stalled preparation: %v", err)
	}
	if err := c.accept(func() error { return nil }); err != nil || !c.accepted {
		t.Fatalf("failed to resume checked preparation: %v", err)
	}
	c = &candidate{checked: true}
	count = 0
	err := c.accept(func() error {
		count++
		if count == 1 {
			return context.DeadlineExceeded
		}
		return busy
	})
	if err != nil || !c.accepted || count != 2 {
		t.Fatalf("lost a potential ordered switch after an ambiguous response: %v", err)
	}
	c = &candidate{checked: true}
	if err := c.accept(func() error { return denied }); !errors.Is(err, denied) || c.accepted {
		t.Fatal("denial ignored")
	}
}

func TestScheduledPreparationFailure(t *testing.T) {
	for _, test := range []struct {
		name  string
		err   error
		fatal bool
	}{
		{"conflict", serviceFailure(409, pack("CONFLICT")), false},
		{"busy", serviceFailure(429, pack("BUSY")), false},
		{"maintenance", serviceFailure(503, pack("MAINTENANCE")), false},
		{"timeout", context.DeadlineExceeded, false},
		{"rejected preparation", invalid, false},
		{"denied", serviceFailure(403, pack("DENIED")), true},
		{"expired login", serviceFailure(409, pack("LOGIN_EXPIRED")), true},
		{"revoked", revoked, true},
		{"identity changed", changed, true},
		{"native failure", nativeError, true},
		{"cancelled", context.Canceled, true},
	} {
		t.Run(test.name, func(t *testing.T) {
			l := &login{own: &device{Account: id(), ID: id()}}
			me := store.Place{Entry: hx(id()), Account: hx(l.own.Account), Device: l.own.ID, Admitted: true}
			l.auth.Store(&directory{until: ticks() + 30000, wall: nowMS() + 30000,
				peers: map[string]peer{hx(me.Device): {friend: friend{Account: l.own.Account, ID: me.Device}}}})
			members := []store.Place{me}
			live := &activeRound{name: hx(id()), deadline: ticks() + 60000, members: members}
			deadline := ticks() + 3000
			r := &admission{ctx: t.Context(), entry: me.Entry, l: l, live: live, grant: deadline, mic: true, listen: true}
			r.next = &candidate{kind: "rotate", name: hx(id()), base: live.name, roster: members}
			err := r.failedCandidate(test.err)
			if test.fatal {
				if !errors.Is(err, test.err) {
					t.Fatalf("expected room failure %v, got %v", test.err, err)
				}
				return
			}
			if err != nil || !r.allowed() || !r.mic || !r.listen || r.live != live || r.grant != deadline {
				t.Fatalf("current round was altered after preparation failed: %v", err)
			}
			// A repeated publication must not run the discarded preparation again.
			if err := r.progress(); err != nil || r.trustsCandidate(r.next) {
				t.Fatalf("discarded candidate restarted: %v", err)
			}
			for _, phase := range []string{"expired", "different roster", "accepted"} {
				t.Run(phase, func(t *testing.T) {
					c := &candidate{kind: "rotate", name: hx(id()), base: live.name, roster: members}
					r.next, r.grant = c, deadline
					switch phase {
					case "expired":
						r.grant = ticks()
					case "different roster":
						c.roster = nil
					case "accepted":
						c.checked = true
					}
					if err := r.failedCandidate(test.err); err == nil {
						t.Fatal("ignored a failure outside an uncommitted same-roster preparation")
					}
				})
			}
		})
	}
}

func TestPreparationTracksRevision(t *testing.T) {
	me := store.Place{Account: hx(id()), Entry: hx(id()), Device: id()}
	target := []store.Place{me}
	s := &group.State{Candidate: hx(id()), CandidateKind: "add", Revision: 7}
	c := newCandidate(s, target)
	if !c.preparing(s, target) {
		t.Fatal("initial preparation did not match its roster")
	}
	c.checked = true
	if c.preparing(s, target) {
		t.Fatal("verified candidate continued without verification readiness")
	}
	s.VerifyReady = true
	if !c.preparing(s, target) {
		t.Fatal("matching verification readiness rejected")
	}
	s.Revision++
	if c.preparing(s, target) {
		t.Fatal("candidate continued across a membership revision")
	}
}

func TestReservationRetryPresentation(t *testing.T) {
	entry, session := hx(id()), id()
	r := &admission{entry: entry, l: &login{}, ctx: t.Context()}
	state := func(status, candidate string) *group.State {
		s := &group.State{Session: session, Waiting: []group.WaitingEntry{{Place: store.Place{Entry: entry}, Status: status, ExpiresInMS: 60000}}}
		if candidate != "" {
			s.CandidateKind, s.Candidate = "add", candidate
		}
		return s
	}
	checkView := func(v *snapshot, retry bool) {
		t.Helper()
		r.view.Store(v)
		view := r.viewData()
		rows := view["waiting"].([]obj)
		if len(rows) != 1 || view["retrying"] != retry || rows[0]["retrying"] != retry || view["status"] != rows[0]["status"] {
			t.Fatal("applicant's call status and waiting row must follow the same reservation")
		}
	}
	first := orderedSnapshot(state("preparing", "A"), ticks(), nil, entry)
	repeated := orderedSnapshot(state("preparing", "A"), ticks(), first, entry)
	queued := orderedSnapshot(state("queued", ""), ticks(), repeated, entry)
	retrying := orderedSnapshot(state("preparing", "B"), ticks(), queued, entry)
	checkView(first, false)
	checkView(repeated, false)
	checkView(queued, true)
	checkView(retrying, true)
	checkView(orderedSnapshot(state("verification", ""), ticks(), retrying, entry), false)
	if len(orderedSnapshot(state("queued", ""), ticks(), retrying, hx(id())).retrying) != 0 {
		t.Fatal("another request inherited the previous applicant's retry")
	}
	fresh := state("queued", "")
	fresh.Session = id()
	checkView(orderedSnapshot(fresh, ticks(), retrying, entry), false)
	other := state("queued", "")
	other.Waiting[0].Entry = hx(id())
	if len(orderedSnapshot(other, ticks(), retrying, other.Waiting[0].Entry).retrying) != 0 {
		t.Fatal("retry survived replacement of the reservation")
	}
}

func TestMemberSeesOnlySelectedReservationRetry(t *testing.T) {
	me := store.Place{Entry: hx(id()), Account: hx(id()), Device: id(), Admitted: true}
	l := &login{own: &device{Account: key(me.Account), ID: me.Device}}
	r := &admission{entry: me.Entry, l: l, ctx: t.Context()}
	request := func(status string) group.WaitingEntry {
		return group.WaitingEntry{Place: store.Place{Entry: hx(id()), Device: id(), Account: hx(id())},
			Status: status, ExpiresInMS: 60000, Pairs: []group.PairView{{Peer: me.Entry, MemberResult: "trusted", WaitingResult: "trusted"}}}
	}
	a, b := request("queued"), request("preparing")
	s := &group.State{Session: id(), Revision: 1, Members: []store.Place{me}, Waiting: []group.WaitingEntry{a, b}, CandidateKind: "add", Candidate: hx(id())}
	first := orderedSnapshot(s, ticks(), nil, me.Entry)
	checkView := func(v *snapshot, retry bool) {
		t.Helper()
		r.view.Store(v)
		view := r.viewData()
		rows := view["waiting"].([]obj)
		if len(rows) != 2 || rows[0]["retrying"] != false || rows[1]["retrying"] != retry || view["retrying"] == true {
			t.Fatal("member's negotiation status did not match the selected reservation")
		}
	}
	checkView(first.withFailedAddition(), true)
	checkView(first, false)
	b.Status = "queued"
	next := &group.State{Session: s.Session, Revision: s.Revision, Members: s.Members, Waiting: []group.WaitingEntry{a, b}}
	queued := orderedSnapshot(next, ticks(), first, me.Entry)
	checkView(queued, true)
	checkView(newSnapshot(next, ticks(), queued), true)
	revised := *next
	revised.Revision++
	checkView(orderedSnapshot(&revised, ticks(), queued, me.Entry), false)
}

func TestSwitchDuplicateAfterLaterDecision(t *testing.T) {
	earlier := group.Event{Kind: "switch", Round: hx(id()), Hash: digest(id())}
	later := group.Event{Kind: "switch", Round: hx(id()), Hash: digest(id())}
	r := &admission{decisions: map[string]struct{}{
		string(digest(pack(earlier))): {},
		string(digest(pack(later))):   {},
	}}
	if err := r.receive(timedEvent{event: earlier}); err != nil {
		t.Fatalf("late duplicate interrupted the active round: %v", err)
	}
	earlier.Hash = digest(id())
	if err := r.receive(timedEvent{event: earlier}); err == nil {
		t.Fatal("different decision accepted as duplicate")
	}
}
