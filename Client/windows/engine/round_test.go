//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"runtime"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// Exercise the Windows DLL calling convention and the actual six-buffer
// permit path independently of the HTTP relay.
func TestNativeSoloReports(t *testing.T) {
	site := site{Origin: "https://fixture.test:443", SID: id()}
	core, err := newCore(site)
	check(t, err)
	defer core.close()
	call := func(op uint32, args ...[]byte) []byte {
		t.Helper()
		result, err := core.call(op, args...)
		check(t, err)
		return result
	}
	root := call(accountNew)
	defer clear(root)
	own, err := core.issueRoot(root)
	check(t, err)
	defer own.wipe()
	session, entry, round := id(), id(), id()
	roster := [][][]byte{{entry, own.Account, own.ID, own.fingerprint()}}
	target := array("first", nil, 2)
	call(roomEnter, []byte("friends"), session, entry, own.bundle())
	call(authBegin)
	call(authFinish, scalar(60000))
	for _, tc := range []struct {
		name string
		wire []byte
	}{
		{"short", array("first", 2)},
		{"long", array("first", nil, 2, 42)},
		{"trailing", append(bytes.Clone(target), 0)},
		{"wrong_type", array("first", nil, true)},
		{"unknown_kind", array("other", nil, 2)},
		{"first_base", array("first", id(), 2)},
		{"first_revision", array("first", nil, 1)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if core.run(roundStart, round, pack(roster), tc.wire) != invalid ||
				core.run(trustSet, round, []byte{0, 0}) != invalid {
				t.Fatal("invalid first target was accepted or left a candidate")
			}
		})
	}
	call(roundStart, round, pack(roster), target)
	call(roundStart, round, pack(roster), target)
	var offer [][]byte
	var pkg []byte
	check(t, fields(call(prepare, round, entry), &offer, &pkg))
	consentTags := call(consent, round, array(offer))
	empty := pack([][]byte{})
	var welcome, confirmation, tags []byte
	check(t, fields(call(build, round, consentTags, empty), &welcome, &confirmation, &tags))
	if !bytes.Equal(call(trustSet, round, []byte{0, 0}), scalar(1)) || !bytes.Equal(call(trustReady, round), empty) {
		t.Fatal("unexpected solo reports")
	}
	call(verifyReady, round, confirmation, tags, empty)
	call(trustCheck, round)
	if core.run(trustView, round) != invalid {
		t.Fatal("candidate visible")
	}
	call(switchBegin, round)
	call(activate, round, confirmation, tags, scalar(0))
	var token []byte
	var audio, trust [][]byte
	check(t, fields(call(permitBegin, round, []byte{0}), &token, &audio, &trust))
	if len(token) != 32 || !bytes.Equal(pack(audio), empty) || !bytes.Equal(pack(trust), empty) {
		t.Fatal("expected two empty arrays")
	}
	if !bytes.Equal(call(permitFinish, round, token, scalar(3000), scalar(1000), pack(audio), pack(trust)), array([]any{}, false, []any{})) {
		t.Fatal("permit reply")
	}
	s := []any{"chirp-room-security-v1", site.SID, site.Origin, "friends", session}
	rh := digest(array("roster", s, 2, roster))
	view := array(2, rh, []any{[]any{1, 0, 0, "local"}})
	if !bytes.Equal(call(trustView, round), view) {
		t.Fatal("wrong solo projection")
	}
	next := id()
	call(roundStart, next, pack(roster), array("rotate", round, 2))
	if core.run(roundStart, next, pack(roster), array("rotate", round, 1)) != invalid ||
		core.run(trustSet, next, []byte{0, 0}) != invalid || !bytes.Equal(call(trustView, round), view) {
		t.Fatal("conflicting retry replaced the candidate or changed the active round")
	}
	next = id()
	call(roundStart, next, pack(roster), array("rotate", round, 2))
	check(t, fields(call(prepare, next, entry), &offer, &pkg))
	consentTags = call(consent, next, array(offer))
	check(t, fields(call(build, next, consentTags, empty), &welcome, &confirmation, &tags))
	call(trustSet, next, []byte{0, 0})
	call(trustReady, next)
	q := call(rotateChallenge, next)
	if len(q) != 32 || !bytes.Equal(call(rotateChallenge, next), q) {
		t.Fatal("unstable rotation challenge")
	}
	call(verifyReady, next, confirmation, tags, empty)
	call(trustCheck, next)
	if !bytes.Equal(call(rotateReport, next, array(q), []byte{4}), empty) {
		t.Fatal("solo report must be an empty array")
	}
	v := core.voice()
	defer abiRelease(v)
	tx := abiBind(v, entry, true)
	defer abiUnbind(tx)
	if abiIntent(v, true, true) != frameOK {
		t.Fatal("intent rejected")
	}
	me := store.Place{Entry: hx(entry), Account: hx(own.Account), Device: own.ID, Admitted: true}
	l := &login{own: own}
	l.auth.Store(&directory{until: ticks() + 30000, wall: nowMS() + 30000,
		peers: map[string]peer{hx(own.ID): {friend: friend{Account: own.Account, ID: own.ID, Hash: own.fingerprint()}, bundle: own.bundle()}}})
	r := &admission{ctx: t.Context(), entry: me.Entry, l: l, tx: tx, mic: true, listen: true,
		live: &activeRound{name: hx(next), deadline: ticks() + 30000, members: []store.Place{me}}}
	r.gate.Lock()
	call(switchBegin, next)
	init := array(entry, q, []any{}, []int{3000, 1000}, 200, 100, 10, 3000, 1)
	var grant, proof int64
	var states []any
	check(t, fields(call(rotateActivate, next, confirmation, tags, scalar(0), init), &grant, &proof, &states))
	if grant <= 1000 || grant > 2900 || proof != 0 || len(states) != 0 || !abiPermitted(tx) {
		t.Fatal("unexpected solo rotation result")
	}
	r.grant = ticks() + grant
	// Insert a real send callback after native installation. Hold gate until
	// the host has made its decision, including a concurrent local mute.
	entered, sent := make(chan struct{}), make(chan bool, 1)
	go func() {
		close(entered)
		sent <- r.sealVoice(hx(next), []byte{248}, func([]byte) { t.Error("premature send") })
	}()
	<-entered
	muted := make(chan error, 1)
	go func() { muted <- r.intent("", "mute", true) }()
	limit := time.Now().Add(time.Second)
	for r.muting.Load() == 0 && time.Now().Before(limit) {
		runtime.Gosched()
	}
	if r.muting.Load() == 0 || r.voiceAllowed(hx(next)) {
		r.gate.Unlock()
		t.Fatal("mute did not fence queued send during installation")
	}
	r.gate.Unlock()
	check(t, <-muted)
	if <-sent || r.mic {
		t.Fatal("sent before host release")
	}
	check(t, r.intent(hx(next), "mute", false))
	if !r.sealVoice(hx(next), []byte{248}, func([]byte) {}) || r.sealVoice(hx(round), []byte{248}, func([]byte) {}) {
		t.Fatal("capture round check")
	}
	if core.run(rotateActivate, next, confirmation, tags, scalar(0), init) != invalid ||
		!bytes.Equal(call(trustView, next), view) {
		t.Fatal("duplicate rotation changed active state")
	}
	call(roomLeave)
	if core.run(trustView, next) != invalid {
		t.Fatal("view survived leave")
	}
}

// Both sides use a null base in the add target. Only the incumbent sees
// the previous round in its state and switch, and must check it in both.
func TestAdditionBase(t *testing.T) {
	member := store.Place{Entry: hx(bytes.Repeat([]byte{1}, 32)), Account: hx(id()), Device: id(), Admitted: true}
	joining := store.Place{Entry: hx(bytes.Repeat([]byte{2}, 32)), Account: hx(id()), Device: id()}
	waiting := group.WaitingEntry{Place: joining, Status: "preparing", Pairs: []group.PairView{
		{Peer: member.Entry, MemberResult: "eligible", WaitingResult: "eligible"},
	}}
	s := group.State{VoiceProfile: group.VoiceProfile, Session: id(), Revision: 2, Members: []store.Place{member},
		Waiting: []group.WaitingEntry{waiting}, Candidate: hx(id()), CandidateKind: "add", Creator: member.Entry,
		Target: []string{member.Entry, joining.Entry}, Active: hx(id()), Hash: digest(id()), VerifyReady: true}
	s.Base = s.Active
	me := &device{Account: key(member.Account), ID: member.Device}
	target, err := validateState(&s, member.Entry, me)
	check(t, err)
	c := newCandidate(&s, target)
	c.checked, c.accepted, c.end, c.hash = true, true, ticks()+120000, digest(id())
	committed := joining
	committed.Admitted = true
	event := group.Event{Kind: "switch", Session: s.Session, Round: c.name, CandidateKind: c.kind, Target: s.Target,
		Members: []store.Place{member, committed}, Revision: 3, Hash: c.hash, Base: s.Active}
	if !validSwitch(&s, c, event) {
		t.Fatal("matching add base rejected")
	}
	for _, base := range []string{"", hx(id())} {
		s.Base, event.Base = base, base
		if _, err := validateState(&s, member.Entry, me); err == nil || c.preparing(&s, target) || validSwitch(&s, c, event) {
			t.Fatal("incumbent accepted a missing or different add base")
		}
	}
}

func TestAcceptAfterRateLimit(t *testing.T) {
	busy := serviceFailure(429, pack("BUSY"))
	c := &candidate{checked: true}
	r := &admission{}
	reply := func(err error) error {
		return r.confirmationOutcome(c, confirmationResult{err: err})
	}
	if err := reply(busy); err != nil || c.accepted || r.retry == nil {
		t.Fatal("pre-commit refusal stalled preparation", err)
	}
	if err := reply(nil); err != nil || !c.accepted {
		t.Fatal("failed to resume checked preparation", err)
	}
	c = &candidate{checked: true}
	check(t, reply(context.DeadlineExceeded))
	check(t, reply(busy))
	check(t, reply(busy))
	if !c.accepted || !c.uncertain {
		t.Fatal("lost a potential ordered switch after an ambiguous response")
	}
	for _, failure := range []error{serviceFailure(409, pack("CONFLICT")), serviceFailure(502, pack("INTERNAL"))} {
		c = &candidate{checked: true}
		check(t, reply(failure))
		check(t, reply(failure))
		if !c.uncertain || !c.accepted {
			t.Fatal("ambiguous accept was cleared")
		}
		me := store.Place{Entry: hx(id()), Account: hx(id()), Device: id(), Admitted: true}
		s := &group.State{VoiceProfile: group.VoiceProfile, Session: id(), Revision: 2, Members: []store.Place{me},
			Waiting: []group.WaitingEntry{}, Active: hx(id()), Hash: digest(id())}
		prior := *s
		prior.Candidate, prior.VerifyReady = hx(id()), true
		r := &admission{entry: me.Entry, l: &login{own: &device{Account: key(me.Account), ID: me.Device}}, next: c, current: &prior, replacing: &replacement{round: prior.Candidate}}
		check(t, r.apply(s, ticks()))
		if r.next != c || r.replacing == nil || !r.current.VerifyReady {
			t.Fatal("lost a possible decision to an empty snapshot")
		}
	}
	c = &candidate{checked: true}
	if err := reply(denied); !errors.Is(err, denied) || c.accepted {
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
				peers: map[string]peer{hx(me.Device): {friend: friend{Account: l.own.Account, ID: me.Device, Hash: l.own.fingerprint()}, bundle: l.own.bundle()}}})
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
						c.checked, c.accepted = true, true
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
	checkView(orderedSnapshot(state("checking", ""), ticks(), retrying, entry), false)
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
			Status: status, ExpiresInMS: 60000, Pairs: []group.PairView{{Peer: me.Entry, MemberResult: "eligible", WaitingResult: "eligible"}}}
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
	r := &admission{decisions: map[string]string{
		earlier.Round: string(digest(pack(earlier))),
		later.Round:   string(digest(pack(later))),
	}}
	if err := r.receive(timedEvent{event: earlier}); err != nil {
		t.Fatalf("late duplicate interrupted the active round: %v", err)
	}
	earlier.Hash = digest(id())
	if err := r.receive(timedEvent{event: earlier}); err == nil {
		t.Fatal("different decision accepted as duplicate")
	}
}
