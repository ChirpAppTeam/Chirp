package testv6

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"slices"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
)

// Drive failures on the actual gateway at each addition barrier. The fixture
// represents an unsuccessful local save by stopping before publishing Welcome.
func TestAdditionFaultIsolation(t *testing.T) {
	requireNative(t)
	for _, stage := range []string{"handshake", "build", "pin", "wrong recipient", "bad ready tag"} {
		t.Run(stage, func(t *testing.T) {
			ps := enrollRoom(t, startGateway(t), 3)
			ab, d := slices.Clone(ps[:2]), ps[2]
			old, _ := admitInTurn(t, ab)
			stop := refreshPermits(t, ab, old, 0)
			defer stop()
			d.reserveAndSubscribe()
			st := selectAddition(t, ps, 1)
			slices.SortFunc(ps, func(a, b *occupant) int { return bytes.Compare(a.raw, b.raw) })
			creator := ps[0]
			raw := must(hex.DecodeString(st.Candidate))
			q := group.Request{Round: st.Candidate}
			switch stage {
			case "handshake":
				startRound(t, ps, st)
				from, to := ab[0], d
				if bytes.Compare(from.d.id, to.d.id) > 0 {
					from, to = to, from
				}
				one := from.c.OK(41, raw, to.raw, to.d.bundle(), from.d.secret[96:])
				from.action("pair", group.Request{Round: q.Round, Session: st.Session, Peer: to.entry, Flight: 1, Data: corrupt(one)}, 200)
				event := to.next("pair")
				to.c.Reject(42, raw, from.raw, from.d.bundle(), to.d.secret[96:], event.Data)
				creator.action("offers", q, 409)
			case "build", "pin":
				offerRound(t, ps, st, 2)
				tags, input := buildInputs(t, ps, creator, st.Candidate)
				if stage == "build" {
					creator.c.Reject(52, raw, corrupt(tags), input)
				} else {
					creator.c.OK(52, raw, tags, input)
				}
				creator.c.Reject(71, raw)
				ps[1].action("welcome", q, 409)
				creator.action("readies", q, 409)
			default:
				offerRound(t, ps, st, 2)
				digest := buildReady(t, ps, q.Round)
				var row group.Readies
				unpackInto(t, creator.action("readies", q, 200), &row)
				if stage == "wrong recipient" {
					// Sender 2's second box was addressed to 1, not 0.
					var other group.Readies
					unpackInto(t, ps[1].action("readies", q, 200), &other)
					row.TrustBoxes[1] = other.TrustBoxes[1]
				} else {
					row.TrustBoxes[1] = corrupt(row.TrustBoxes[1])
				}
				creator.c.Reject(60, raw, digest, row.Data, must(enc.Marshal(row.TrustBoxes)))
				creator.c.Reject(72, raw)
			}
			d.c.Reject(64, raw, []byte{0})
			d.c.Reject(57, []byte("not admitted"))
			d.action("abort", q, 200)
			for _, p := range ps {
				p.action("readies", q, 409)
				p.c.Reject(73, raw)
			}
			next := ab[0].state()
			if next.Active != old || next.Revision != st.Revision || next.CandidateKind != "add" || next.Candidate == q.Round {
				t.Fatal("failed attempt affected active group or survived retry")
			}
			// Terminate the retry with a real refusal in one direction.
			d.post("/room/group/report", roomReport(next, d, d, eligibilityResult(ab[0], 2, "blocked")), 200)
			d.room("heartbeat", 403)
			if s := ab[0].state(); len(s.Waiting) != 0 || s.Candidate != "" || s.Active != old {
				t.Fatal("blocked retry still present")
			}
			for _, p := range ab {
				permit(t, p, old)
			}
			chat(t, ab, old, 1, []byte("original recipients only"), false)
			frame := ab[0].c.OK(101, ab[0].raw, []byte{248, 1})
			equal(t, ab[1].c.OK(102, ab[0].raw, frame), []byte{248, 1})
			d.c.Reject(102, ab[0].raw, frame)
		})
	}
}

func TestActiveReportFaultDoesNotInterruptAudio(t *testing.T) {
	ps := enrollRoom(t, startGateway(t), 2)
	round, _ := admitInTurn(t, ps)
	a, b := ps[0], ps[1]
	raw := must(hex.DecodeString(round))
	for _, p := range ps {
		p.audio = 4
		permit(t, p, round)
	}
	sas(t, a, b)
	for _, p := range ps {
		mask := binary.BigEndian.AppendUint16(nil, p.verifiedMask(ps))
		equal(t, p.c.OK(70, raw, mask), scalar(2))
	}
	// Alter only the sealed report. The relay must route the opaque bytes
	// but must never replace them with another packet at the same sequence.
	ticket, q := a.beginPermit(round, 4)
	original := q.TrustBoxes[0]
	q.TrustBoxes[0] = corrupt(original)
	const path = "/room/group/permit"
	var lease mediaLease
	unpackInto(t, a.post(path, q, 200), &lease)
	a.finishPermit(ticket, lease)
	a.post(path, q, 200)
	q.TrustBoxes[0] = original
	a.post(path, q, 409)
	frame := a.c.OK(101, a.raw, []byte{248, 1})
	got := permit(t, b, round)
	equal(t, got.Boxes[0], (*q.AudioBoxes)[0])
	equal(t, got.TrustBoxes[0], corrupt(original))
	equal(t, b.c.OK(102, a.raw, frame), []byte{248, 1})
	b.c.Reject(102, a.raw, frame)
	var view []any
	unpackInto(t, b.c.OK(73, raw), &view)
	row := view[2].([]any)[0].([]any)
	if row[0] != uint64(1) || row[1] == uint64(2) {
		t.Fatal("unauthenticated update advanced remote trust")
	}
	refreshReportRows(t, ps, round, []uint64{2, 2})
}

// All rooms run on the ordinary scheduler. A delayed peer never holds a
// reader, the other callers' permit locks, or the native bridge over a wait.
func TestScheduledRotationFaults(t *testing.T) {
	requireNative(t)
	for _, tc := range []struct {
		name string
		run  func(*confirmation, func())
	}{
		{"slow_readies", func(x *confirmation, stop func()) { x.slowMember(stop, 5100, 0) }},
		{"slow_accept", func(x *confirmation, stop func()) { x.slowMember(stop, 0, 3100) }},
		{"same_slow_member_twice", func(x *confirmation, stop func()) { x.slowMember(stop, 2800, 2450) }},
		{"authorization", (*confirmation).expireAuthorization},
		{"discard_and_remove", (*confirmation).dropChallenges},
		{"wrong_direction", (*confirmation).swapReports},
		{"lost_reply_and_replay", (*confirmation).loseReply},
		{"independent_echo", (*confirmation).separateEcho},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := startGateway(t)
			t.Parallel()
			ps := enrollRoom(t, f, 3)
			old := joinVerifiedCallers(t, ps)
			stop := refreshPermits(t, ps, old, 50)
			defer stop()
			tc.run(scheduledConfirmation(t, ps, old), stop)
		})
	}
}

func (x *confirmation) accept(i int) {
	equal(x.t, x.ps[i].submit("accept", x.members[i].accept).take(x.t), []byte{0xa0})
}

func (x *confirmation) trust(i int) [][4]any {
	return x.ps[i].trustView(x.raw, len(x.ps)).Rows
}

func (x *confirmation) holdBase(delay time.Duration, accepted int) {
	t, ps := x.t, x.ps
	old := x.state.Active
	start := time.Now()
	chat(t, ps, old, 1, []byte("pending confirmation"), false)
	frames := 0
	for time.Since(start) < delay {
		sender := ps[frames%len(ps)]
		frame := sender.c.OK(101, sender.raw, []byte{248, 1})
		for _, p := range ps {
			if p != sender {
				equal(t, p.c.openVoice(sender.raw, frame, must(hex.DecodeString(old)), 3000), []byte{248, 1})
			}
		}
		frames++
		time.Sleep(20 * time.Millisecond)
	}
	for _, p := range ps {
		p.permitMu.Lock()
		end := p.permitUntil
		p.permitMu.Unlock()
		if !end.After(start.Add(3*time.Second)) || !time.Now().Before(end) {
			t.Fatal("old permit not refreshed during stall")
		}
		if info := permit(t, p, old).Rotation; info.Accepted != accepted || info.Candidate != x.state.Candidate {
			t.Fatal("early commit or duplicate acceptance")
		}
		p.c.Reject(64, x.raw, []byte{4})
	}
	t.Logf("held confirmation %d ms, accepted=%d old broadcasts=%d", time.Since(start).Milliseconds(), accepted, frames)
}

func (x *confirmation) slowMember(stop func(), readiesMS, acceptMS int) {
	t, ps := x.t, x.ps
	last := len(ps) - 1
	if readiesMS > 0 {
		// Two responses before the array. The delayed endpoint then
		// receives the array before applying its own HTTP response.
		a, b := x.read(0), x.read(1)
		x.verify(0, a)
		x.verify(1, b)
		q := group.Request{Round: x.state.Candidate, Challenge: x.members[0].challenge}
		ps[last].action("readies", q, 409)
		q.Challenge = corrupt(q.Challenge)
		ps[0].action("readies", q, 409)
		boxes := [][]byte{make([]byte, 35), make([]byte, 35)}
		ps[0].action("accept", group.Request{Round: q.Round, Hash: x.digest, RotateBoxes: &boxes}, 409)
		x.holdBase(time.Duration(readiesMS)*time.Millisecond, 0)
		if ps[0].state().RotateChallenges != nil {
			t.Fatal("partial challenges exposed")
		}
		x.verify(0, x.read(0))
		late := x.read(last)
		ps[last].rotation.wait(t, x.state, true)
		for i := range last {
			x.freeze(i)
			x.accept(i)
		}
		x.verify(last, late)
	} else {
		x.readAll()
		for i := range last {
			x.freeze(i)
			x.accept(i)
		}
	}
	if acceptMS > 0 {
		// The same last endpoint can hold both barriers. Neither wait alone
		// need exhaust the 5 s proof; the two ages must still accumulate.
		x.holdBase(time.Duration(acceptMS)*time.Millisecond, last)
		x.accept(0) // Retry cannot re-anchor the early sender's grant.
	}
	x.freeze(last)
	stop()
	x.accept(last)
	for i, p := range ps {
		ev := x.decision(i)
		if ev.RotateInit.Grant == nil || ev.RotateInit.Grant.TTLMS <= 1000 {
			t.Fatal("fixture did not deliver a live grant")
		}
		got := x.activate(i, ev)
		if i == last {
			x.expectContinuous(i, got)
		} else {
			if (got.Grant > 0) != (acceptMS == 0) || got.Proof != 0 {
				t.Fatalf("wrong fallback for member %d", i)
			}
			for j, row := range x.trust(i) {
				if row[0] != x.members[j].revision || j != i && (got.Audio[slot(j, i)] != nil || row[1] != nil || row[2] != uint64(0) || row[3] != "pending") {
					t.Fatal("expired initial proof displayed")
				}
			}
		}
		if got.Grant > 0 {
			p.c.OK(101, p.raw, []byte{248, 1})
		} else {
			p.c.Reject(101, p.raw, []byte{248, 1})
		}
		ticket, req := p.beginPermit(ev.Round, 4)
		for _, box := range *req.AudioBoxes {
			if (box != nil) != (got.Grant > 0) {
				t.Fatal("first renewal ignored grant result")
			}
		}
		var lease mediaLease
		unpackInto(t, p.post("/room/group/permit", req, 200), &lease)
		p.finishPermit(ticket, lease)
		p.c.OK(101, p.raw, []byte{248, 1})
		if i != last {
			for j, row := range x.trust(i) {
				if j != i && row[3] != "pending" {
					t.Fatal("initial proof revived on empty or zero echo")
				}
			}
		}
	}
	refreshReportRows(t, ps, x.state.Candidate, []uint64{1, 1, 1})
	x.probe()
}

func (x *confirmation) expireAuthorization(stop func()) {
	x.readAll()
	x.confirm(stop)
	t, p := x.t, x.ps[0]
	ev := x.decision(0)
	init, m := ev.RotateInit, x.members[0]
	// A real short authorization in Rust, independent of the wire TTL.
	p.c.OK(66)
	p.c.OK(67, scalar(200))
	p.c.OK(68, x.raw)
	h := time.Now()
	gr := init.Grant
	if gr == nil || gr.TTLMS < 2000 {
		t.Fatal("missing live wire grant")
	}
	args := m.rotationArgs(ev, h, 0, 200)
	time.Sleep(220 * time.Millisecond)
	p.c.Reject(76, args...)
	p.c.Reject(101, p.raw, []byte{248, 1})
	for _, round := range [][]byte{must(hex.DecodeString(ev.Base)), x.raw} {
		p.c.Reject(64, round, []byte{4})
		p.c.Reject(73, round)
	}
	t.Log("actual authorization expired after 68, no grant or old sender")
}

func (x *confirmation) dropChallenges(stop func()) {
	t, ps := x.t, x.ps
	// Lose the complete snapshot on one receiver. The other two can
	// accept independently. No activation is possible from HTTP alone.
	missing := ps[0]
	stream := missing.rotation
	stream.mu.Lock()
	stream.drop = make(chan struct{})
	stream.mu.Unlock()
	x.readAll()
	select {
	case <-stream.drop:
	case <-time.After(3 * time.Second):
		t.Fatal("did not intercept the challenge snapshot")
	}
	if stream.wait(t, x.state, false) != nil {
		t.Fatal("lost challenges still available")
	}
	missing.c.OK(72, x.raw)
	missing.c.Reject(68, x.raw)
	for _, i := range []int{1, 2} {
		x.freeze(i)
		x.accept(i)
	}
	if permit(t, ps[1], x.state.Active).Rotation.Accepted != 2 {
		t.Fatal("lost snapshot blocked other confirmations")
	}
	missing.c.OK(54, x.raw)
	missing.c.Reject(74, x.raw)
	missing.c.Reject(75, x.raw, must(enc.Marshal(missing.state().RotateChallenges)), []byte{4})
	late := missing.c.OK(101, missing.raw, []byte{248, 1})
	stop()
	ps[2].room("leave", 200)
	ps[2].action("accept", x.members[2].accept, 403)
	ps[1].action("accept", x.members[1].accept, 409)
	for _, p := range ps[:2] {
		p.remove(ps[2])
		p.c.Reject(68, x.raw)
		p.c.Reject(101, p.raw, []byte{248, 1})
		if st := p.state(); st.CandidateKind != "rebuild" || st.RotateChallenges != nil || st.Active != "" {
			t.Fatal("stale rotation after removal")
		}
	}
	ps[1].c.Reject(102, missing.raw, late)
	round, _ := establish(t, ps[:2], "", 0)
	chat(t, ps[:2], round, 0, []byte("after removal"), false)
}

func (x *confirmation) swapReports(stop func()) {
	x.readAll()
	for i := range x.ps {
		x.freeze(i)
	}
	// Swap the first sender's two recipients without changing either length.
	row := *x.members[0].accept.RotateBoxes
	row[0], row[1] = row[1], row[0]
	stop()
	for i := range x.ps {
		x.accept(i)
	}
	for i, p := range x.ps {
		got := x.activate(i, x.decision(i))
		if got.Grant == 0 || got.Proof == 0 {
			x.t.Fatal("single invalid direction lost entire grant or all proofs")
		}
		for j, r := range x.trust(i) {
			if j == i {
				continue
			}
			bad := j == 0
			if (r[3] == "pending") != bad || (r[1] == nil) != bad || (got.Audio[slot(j, i)] == nil) != bad {
				x.t.Fatalf("bad supplement affected wrong slot %d->%d", j, i)
			}
		}
		p.c.OK(101, p.raw, []byte{248, 1})
	}
	x.probe()
	refreshReportRows(x.t, x.ps, x.state.Candidate, []uint64{1, 1, 1})
}

func (x *confirmation) loseReply(stop func()) {
	t, ps := x.t, x.ps
	a, b, c := ps[0], ps[1], ps[2]
	old, next := x.state.Active, x.state.Candidate
	x.readAll()
	for i := range ps {
		x.freeze(i)
	}
	x.accept(0)
	x.accept(1)
	stop()
	// Hold an actual 200 response across the decision. Two more in-flight
	// old requests reach the relay after commit, on either side of local 76.
	oldTicket, oldReq := a.beginPermit(old, 4)
	var late mediaLease
	unpackInto(t, a.post("/room/group/permit", oldReq, 200), &late)
	_, early := b.beginPermit(old, 4)
	_, delayed := c.beginPermit(old, 4)
	frame := a.c.OK(101, a.raw, []byte{248, 2})
	lost := c.submit("accept", x.members[2].accept)
	ev := x.decision(2) // No HTTP reply consumed by the caller.
	x.expectContinuous(2, x.activate(2, ev))
	<-lost.done
	check(t, lost.err)
	lost.wire = nil
	x.accept(2)
	conflict := x.members[2].accept
	mutated := slices.Clone(*conflict.RotateBoxes)
	mutated[0] = corrupt(mutated[0])
	conflict.RotateBoxes = &mutated
	c.action("accept", conflict, 409)
	when := x.members[2].activated
	x.activate(2, ev)
	if !x.members[2].activated.Equal(when) {
		t.Fatal("duplicate switch reset deadlines")
	}
	wrong := *ev.RotateInit
	wrong.Grant = nil
	ev.RotateInit = &wrong
	if _, err := x.members[2].replay(ev); err == nil {
		t.Fatal("different switch accepted as replay")
	}

	x.replaced(b, early)
	b.c.OK(69, must(hex.DecodeString(old)), []byte{1})
	b.c.Reject(101, b.raw, []byte{248, 1})
	got := x.activate(1, x.decision(1))
	if got.Grant != 0 || got.Proof != 0 {
		t.Fatal("409 before switch allowed continuous activation")
	}
	b.c.Reject(101, b.raw, []byte{248, 1})
	equal(t, b.c.openVoice(a.raw, frame, must(hex.DecodeString(old)), 1000), []byte{248, 2})
	b.c.Reject(102, a.raw, frame)
	x.expectContinuous(0, x.activate(0, x.decision(0)))
	for i, p := range ps {
		ticket, req := p.beginPermit(next, 4)
		switch i {
		case 0:
			p.c.Reject(65, must(hex.DecodeString(old)), oldTicket, scalar(uint64(late.TTL)), scalar(1000), must(enc.Marshal(late.Boxes)), must(enc.Marshal(late.TrustBoxes)))
		case 2:
			x.replaced(c, delayed) // Superseded generation. Do not call 69.
		}
		var lease mediaLease
		unpackInto(t, p.post("/room/group/permit", req, 200), &lease)
		p.finishPermit(ticket, lease)
		p.c.OK(101, p.raw, []byte{248, 1})
	}
	chat(t, ps, next, 0, []byte("only one decision before this text"), false)
	x.probe()
}

func (x *confirmation) separateEcho(stop func()) {
	t, ps := x.t, x.ps
	x.readAll()
	x.confirm(stop)
	for i := range ps {
		x.expectContinuous(i, x.activate(i, x.decision(i)))
	}
	// A sends into an empty mailbox. A2 is sealed before A learns of B1,
	// so even B2 still sees a zero echo. A3 and B3 can see genuine echoes.
	type step struct {
		receiver             int
		drop                 string
		wantAudio, wantTrust bool
	}
	for k, s := range []step{
		{0, "", false, false}, {1, "", false, false},
		{0, "", false, false}, {1, "", false, false},
		{0, "trust", true, false}, {1, "audio", false, true},
		{0, "", true, true}, {1, "", true, true},
	} {
		i := s.receiver
		p := ps[i]
		ticket, q := p.beginPermit(x.state.Candidate, 4)
		var lease mediaLease
		unpackInto(t, p.post("/room/group/permit", q, 200), &lease)
		if !lease.valid(p, x.state.Candidate) || (lease.Boxes[0] == nil) != (k == 0) || lease.TrustBoxes[1] != nil || lease.Boxes[1] != nil {
			t.Fatal("supplement leaked to ordinary mailbox")
		}
		switch s.drop {
		case "audio":
			lease.Boxes[0] = nil
		case "trust":
			lease.TrustBoxes[0] = nil
		}
		reports := p.finishPermit(ticket, lease)
		rows := x.trust(i)
		for j, report := range reports {
			var audio []uint64
			unpackInto(t, report, &audio)
			peer := 1 - i
			if j == 1 {
				peer = 2
			}
			trust := rows[peer]
			if len(audio) != 2 || audio[0] != 4 || audio[1] == 0 || trust[3] != "fresh" ||
				(audio[1] > 1000) != (j == 0 && s.wantAudio) || (trust[2].(uint64) > 1000) != (j == 0 && s.wantTrust) {
				var ms uint64
				if len(audio) == 2 {
					ms = audio[1]
				}
				t.Fatalf("unexpected audio/trust takeover at step %d slot %d: remaining %d/%v ms", k, j, ms, trust[2])
			}
		}
	}
	x.probe()
}
