package testv6

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"slices"
	"sync"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// One coalesced snapshot per subscription. The decoder never waits for
// readies or drains a switch to find a challenge.
type rotationStream struct {
	mu      sync.Mutex
	latest  *group.State
	changed chan struct{}
	drop    chan struct{} // Fault injection, discard complete arrays on this subscription.
}

func (s *rotationStream) observe(t *testing.T, st *group.State) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if st == nil {
		t.Error("empty state event")
		return
	}
	if prev := s.latest; prev != nil && prev.Candidate == st.Candidate && prev.RotateChallenges != nil &&
		!slices.EqualFunc(prev.RotateChallenges, st.RotateChallenges, bytes.Equal) {
		t.Error("published challenges changed or disappeared")
	}
	if qs := st.RotateChallenges; qs != nil {
		if s.drop != nil {
			select {
			case <-s.drop:
			default:
				close(s.drop)
			}
			return
		}
		if st.CandidateKind != "rotate" || !st.VerifyReady || st.Base == "" || st.Active != st.Base || len(qs) != len(st.Target) {
			t.Error("unexpected challenge array")
		}
		for i, q := range qs {
			if len(q) != 32 || slices.ContainsFunc(qs[:i], func(v []byte) bool { return bytes.Equal(q, v) }) {
				t.Error("invalid or duplicate challenge")
			}
		}
	}
	s.latest = st
	select {
	case s.changed <- struct{}{}:
	default:
	}
}

func (s *rotationStream) await(ctx context.Context, candidate string, complete bool) *group.State {
	for {
		s.mu.Lock()
		st := s.latest
		s.mu.Unlock()
		if st != nil && st.Candidate == candidate && st.VerifyReady && (!complete || st.RotateChallenges != nil) {
			return st
		}
		select {
		case <-s.changed:
		case <-ctx.Done():
			return nil
		}
	}
}

func (s *rotationStream) wait(t *testing.T, want group.State, complete bool) [][]byte {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	st := s.await(ctx, want.Candidate, complete)
	if st == nil {
		t.Fatalf("missing ordered verify_ready (require challenges=%t)", complete)
	}
	if st.VoiceProfile != group.VoiceProfile || !bytes.Equal(st.Session, want.Session) ||
		st.CandidateKind != "rotate" || st.Creator != want.Creator || st.Revision != want.Revision ||
		st.Base != want.Base || st.Active != want.Active || !bytes.Equal(st.Hash, want.Hash) ||
		!slices.Equal(st.Target, want.Target) || !slices.EqualFunc(st.Members, want.Members, store.Place.SameIdentity) {
		t.Fatal("challenge snapshot changed candidate or base")
	}
	return st.RotateChallenges
}

type confirmation struct {
	t           *testing.T
	ps          []*occupant
	state       group.State
	raw, digest []byte
	members     []confirmationMember
	start       time.Time
}

type confirmationMember struct {
	q, a, received, activated time.Time
	revision                  uint64
	challenge                 []byte
	readies                   group.Readies
	accept                    group.Request
	result                    rotationResult
	consumed                  []byte
}

type rotationResult struct {
	_     struct{} `cbor:",toarray"`
	Grant uint64
	Proof uint64
	Audio []*uint64
}

func newConfirmation(t *testing.T, ps []*occupant, state group.State, digest []byte) *confirmation {
	t.Helper()
	x := &confirmation{t: t, ps: ps, state: state, raw: must(hex.DecodeString(state.Candidate)), digest: digest,
		members: make([]confirmationMember, len(ps)), start: time.Now()}
	if state.CandidateKind == "rotate" {
		for _, p := range ps {
			p.rotation.wait(t, state, false)
			p.authorize(ps)
		}
	} else {
		for !ps[0].state().VerifyReady {
			if time.Since(x.start) > 15*time.Second {
				t.Fatal("ready verification did not open")
			}
			time.Sleep(100 * time.Millisecond)
		}
	}
	return x
}

// HTTP completes independently of the state stream and of other members.
// Always join outstanding requests before releasing the test's tunnels.
type pendingReply struct {
	done chan struct{}
	wire []byte
	err  error
}

func (p *occupant) submit(op string, req group.Request) *pendingReply {
	req.Entry, req.Room = p.entry, "friends"
	wire := must(enc.Marshal(req))
	if len(wire) > 4096 {
		p.t.Fatal("confirmation request too large")
	}
	reply := &pendingReply{done: make(chan struct{})}
	go func() {
		defer close(reply.done)
		reply.wire, reply.err = p.exchangeHTTP2("/room/group/"+op, "", wire, 200)
	}()
	done := reply.done
	p.t.Cleanup(func() { <-done })
	return reply
}

func (r *pendingReply) take(t *testing.T) []byte {
	t.Helper()
	<-r.done
	check(t, r.err)
	return r.wire
}

func (x *confirmation) read(i int) *pendingReply {
	m, p := &x.members[i], x.ps[i]
	if x.state.CandidateKind == "rotate" && m.challenge == nil {
		m.q = time.Now()
		m.challenge = p.c.OK(74, x.raw)
		equal(x.t, m.challenge, p.c.OK(74, x.raw))
	}
	return p.submit("readies", group.Request{Round: x.state.Candidate, Challenge: m.challenge})
}

func (x *confirmation) verify(i int, reply *pendingReply) {
	var row group.Readies
	check(x.t, httprequest.Decode(reply.take(x.t), &row))
	if row.Data == nil || len(row.Data) != 32*(len(x.ps)-1) || row.TrustBoxes == nil || len(row.TrustBoxes) != len(x.ps)-1 {
		x.t.Fatal("invalid directed ready row")
	}
	x.ps[i].c.OK(60, x.raw, x.digest, row.Data, must(enc.Marshal(row.TrustBoxes)))
	x.members[i].readies = row
}

func (x *confirmation) readAll() {
	x.collect(nil)
}

// Start every read before waiting. Deliver members in completion order,
// joining only that member's response and challenge snapshot. Fault and SAS
// fixtures can stop after VERIFY_READY and resume with the same material.
func (x *confirmation) collect(ready func(int)) {
	replies := make([]*pendingReply, len(x.ps))
	for i := range x.ps {
		if x.members[i].readies.Data == nil {
			replies[i] = x.read(i)
		}
	}
	ctx, cancel := context.WithTimeout(x.t.Context(), 15*time.Second)
	var wg sync.WaitGroup
	defer func() { cancel(); wg.Wait() }()
	completed := make(chan int, len(x.ps))
	for i, reply := range replies {
		wg.Go(func() {
			if reply != nil {
				select {
				case <-reply.done:
				case <-ctx.Done():
					return
				}
			}
			if ready != nil && x.state.CandidateKind == "rotate" && (reply == nil || reply.err == nil) {
				if x.ps[i].rotation.await(ctx, x.state.Candidate, true) == nil {
					return
				}
			}
			completed <- i
		})
	}
	for range x.ps {
		select {
		case i := <-completed:
			if replies[i] != nil {
				x.verify(i, replies[i])
			}
			if ready != nil {
				ready(i)
			}
		case <-ctx.Done():
			x.t.Fatal("missing readies response or ordered challenge array")
		}
	}
}

func (x *confirmation) freeze(i int) {
	t, p, m := x.t, x.ps[i], &x.members[i]
	q := group.Request{Round: x.state.Candidate, Hash: x.digest}
	if x.state.CandidateKind == "rotate" {
		qs := p.rotation.wait(t, x.state, true)
		for j, other := range x.members {
			equal(t, qs[j], other.challenge)
		}
		wire := must(enc.Marshal(qs))
		rev := p.c.OK(70, x.raw, binary.BigEndian.AppendUint16(nil, p.verifiedMask(x.ps)))
		m.revision = binary.BigEndian.Uint64(rev)
		p.c.OK(72, x.raw)
		var boxes [][]byte
		m.a = time.Now()
		row := p.c.OK(75, x.raw, wire, []byte{p.switches()})
		equal(t, row, p.c.OK(75, x.raw, wire, []byte{0}))
		check(t, httprequest.Decode(row, &boxes))
		if boxes == nil || len(boxes) != len(x.ps)-1 {
			t.Fatal("invalid rotation row")
		}
		for _, box := range boxes {
			if len(box) != 35 {
				t.Fatal("invalid supplement size")
			}
		}
		q.RotateBoxes = &boxes
	} else {
		p.c.OK(72, x.raw)
	}
	m.accept = q
}

func (x *confirmation) confirm(beforeLast func()) {
	t, st, ps := x.t, x.state, x.ps
	observer := ps[0]
	if st.Active != "" {
		observer = formalPeers(t, ps, st)[0]
	}
	last := len(ps) - 1
	start := time.Now()
	var replies []*pendingReply
	// Hold only the final accept for the pre-commit permission probes.
	x.collect(func(i int) {
		if i == last {
			return
		}
		x.freeze(i)
		replies = append(replies, ps[i].submit("accept", x.members[i].accept))
	})
	for _, r := range replies {
		equal(t, r.take(t), []byte{0xa0})
	}
	if beforeLast != nil {
		beforeLast()
	}
	ps[last].action("permit", group.Request{Round: st.Candidate}, 403)
	if st.Active != "" {
		info := permit(t, observer, st.Active).Rotation
		if info.Candidate != st.Candidate || info.CandidateKind != st.CandidateKind || info.Base != st.Active ||
			info.TargetCount != len(ps) || info.Members != len(st.Members) || !info.VerifyReady || info.Ready != len(ps) || info.Accepted != last ||
			(st.CandidateKind == "rotate" && info.NextInMS != 0) {
			t.Fatal("permit must show pending confirmations without advancing the round")
		}
	}
	if now := observer.state(); now.Active != st.Active || !now.VerifyReady ||
		!slices.EqualFunc(now.Members, st.Members, store.Place.SameIdentity) {
		t.Fatal("switched before every endpoint accepted its ready MACs")
	}
	x.freeze(last)
	equal(t, ps[last].submit("accept", x.members[last].accept).take(t), []byte{0xa0})
	t.Logf("all confirmations %s", time.Since(start))
}

func (x *confirmation) replaced(p *occupant, q group.ReportRequest) {
	var r group.RoundReplaced
	check(x.t, httprequest.Decode(p.post("/room/group/permit", q, 409), &r))
	if r.Code != "ROUND_REPLACED" || !bytes.Equal(r.Session, x.state.Session) || r.Entry != p.entry ||
		r.Round != x.state.Active || r.Replacement != x.state.Candidate || !bytes.Equal(r.Hash, x.digest) {
		x.t.Fatal("wrong replacement")
	}
}

func (x *confirmation) decision(i int) receivedEvent {
	t, st, p := x.t, x.state, x.ps[i]
	ev := p.next("switch")
	rev := st.Revision
	if st.CandidateKind == "first" || st.CandidateKind == "add" {
		rev++
	}
	base := ""
	if slices.ContainsFunc(st.Members, func(m store.Place) bool { return m.Entry == p.entry }) {
		base = st.Active
	}
	if ev.Round != st.Candidate || ev.Revision != rev || !bytes.Equal(ev.Session, p.session) || ev.CandidateKind != st.CandidateKind ||
		!slices.Equal(ev.Target, st.Target) || !bytes.Equal(ev.Hash, x.digest) || ev.Base != base ||
		ev.OldReceiveMS < 0 || ev.OldReceiveMS > 1000 || base == "" && ev.OldReceiveMS != 0 ||
		!slices.EqualFunc(ev.Members, x.ps, func(m store.Place, peer *occupant) bool {
			return m.Admitted && m.Entry == peer.entry && bytes.Equal(m.Device, peer.d.id) && m.Account == hex.EncodeToString(peer.d.account)
		}) || (ev.RotateInit != nil) != (st.CandidateKind == "rotate") {
		t.Fatal("invalid ordered switch or receive grace")
	}
	if init := ev.RotateInit; init != nil {
		if init.Entry != p.entry || !bytes.Equal(init.Challenge, x.members[i].challenge) || init.RotateBoxes == nil || len(init.RotateBoxes) != len(x.ps)-1 {
			t.Fatal("unmatched rotation decision")
		}
		for j, sender := range x.members {
			if i != j {
				equal(t, init.RotateBoxes[slot(j, i)], (*sender.accept.RotateBoxes)[slot(i, j)])
			}
		}
		if g := init.Grant; g != nil {
			r := g.Rotation
			if g.TTLMS < 1 || g.TTLMS > 3000 || g.RefreshMS != 1000 || r.Members != len(x.ps) ||
				r.Reason != "scheduled_rotation" || r.Number < 2 || r.IntervalMS != 60000 || r.NextInMS < 0 || r.NextInMS > 60000 ||
				r.EstablishedMS <= 0 || r.SwitchedMS < r.EstablishedMS || r.ServerMS < r.SwitchedMS {
				t.Fatal("invalid scheduled grant")
			}
		}
	}
	return ev
}

func slot(peer, self int) int {
	if peer > self {
		return peer - 1
	}
	return peer
}

func ageMS(h, start time.Time) uint64 {
	return uint64((h.Sub(start) + time.Millisecond - 1) / time.Millisecond)
}

// The five C buffers are independent. Only the nine-field init is CBOR.
func (m *confirmationMember) rotationArgs(ev receivedEvent, h time.Time, grace, capMS int64) [][]byte {
	init := ev.RotateInit
	var grant any
	if g := init.Grant; g != nil {
		grant = []int64{g.TTLMS, g.RefreshMS}
	}
	wire := pack(must(hex.DecodeString(init.Entry)), init.Challenge, init.RotateBoxes, grant,
		ageMS(h, m.q), ageMS(h, m.a), ageMS(h, ev.at), capMS, 1)
	return [][]byte{must(hex.DecodeString(ev.Round)), ev.Hash, m.readies.Data, scalar(uint64(grace)), wire}
}

// Only a byte-identical duplicate of the consumed decision may be ignored.
func (m *confirmationMember) replay(ev receivedEvent) (bool, error) {
	if m.consumed == nil {
		return false, nil
	}
	if !bytes.Equal(m.consumed, rotationHash(must(enc.Marshal(ev.Event)))) {
		return false, errors.New("conflicting switch replay")
	}
	return true, nil
}

func (x *confirmation) activate(i int, ev receivedEvent) rotationResult {
	p, m, t := x.ps[i], &x.members[i], x.t
	replay, err := m.replay(ev)
	check(t, err)
	if replay {
		return m.result
	}
	p.c.OK(68, x.raw)
	h := time.Now()
	m.received = ev.at
	grace := max(int64(0), min(ev.at.Add(time.Duration(ev.OldReceiveMS)*time.Millisecond).Sub(h).Milliseconds(),
		p.permitUntil.Sub(h).Milliseconds(), p.authUntil.Sub(h).Milliseconds()))
	if init := ev.RotateInit; init != nil {
		capMS := min(3000, p.authUntil.Sub(h).Milliseconds(), p.hardUntil.Sub(h).Milliseconds())
		if capMS <= 0 || h.Before(ev.at) || ev.at.Before(m.a) || m.a.Before(m.q) {
			t.Fatal("invalid decision timing")
		}
		out := p.c.OK(76, m.rotationArgs(ev, h, grace, capMS)...)
		check(t, httprequest.Decode(out, &m.result))
		got := m.result
		for _, v := range got.Audio {
			if v != nil && (*v < 1 || *v > 4 || got.Proof == 0) {
				t.Fatal("unexpected initial audio")
			}
		}
		if got.Audio == nil || len(got.Audio) != len(x.ps)-1 || got.Proof > 1000 ||
			(got.Grant != 0 && (got.Grant <= 1000 || got.Grant > uint64(capMS) || init.Grant == nil ||
				int64(got.Grant)+int64(ageMS(h, m.a)) > init.Grant.TTLMS)) ||
			(got.Proof != 0 && (got.Grant == 0 || got.Proof+ageMS(h, m.q) > 5000 || got.Proof+ageMS(h, ev.at) > 1000)) {
			t.Fatal("invalid native rotation result or extended deadline")
		}
		p.permitUntil = h.Add(time.Duration(got.Grant) * time.Millisecond)
	} else {
		p.c.OK(53, x.raw, x.digest, m.readies.Data, scalar(uint64(grace)))
		p.permitUntil = time.Time{}
	}
	m.activated = time.Now()
	m.consumed = rotationHash(must(enc.Marshal(ev.Event)))
	if ev.RotateInit != nil {
		t.Logf("switch member=%d Q/A/S/active ms=%d/%d/%d/%d grant/proof ms=%d/%d", i,
			m.q.Sub(x.start).Milliseconds(), m.a.Sub(x.start).Milliseconds(), ev.at.Sub(x.start).Milliseconds(),
			m.activated.Sub(x.start).Milliseconds(), m.result.Grant, m.result.Proof)
	}
	return m.result
}

func (x *confirmation) expectContinuous(i int, got rotationResult) {
	x.t.Helper()
	if got.Grant <= 1000 || (got.Proof > 0) != (len(x.ps) > 1) {
		x.t.Fatalf("member %d did not install grant/proof", i)
	}
	for j, p := range x.ps {
		if j != i {
			if v := got.Audio[slot(j, i)]; v == nil || *v != uint64(p.switches()) {
				x.t.Fatalf("missing initial audio %d->%d", j, i)
			}
		}
	}
}

func (x *confirmation) switchAll() {
	t, st, ps := x.t, x.state, x.ps
	if st.CandidateKind == "rotate" {
		x.rotate(nil, false, nil)
		return
	}
	if st.Active != "" {
		observer := formalPeers(t, ps, st)[0]
		_, q := observer.beginPermit(st.Active, 0)
		x.replaced(observer, q)
	}
	var live []*occupant
	for i, p := range ps {
		ev := x.decision(i)
		x.activate(i, ev)
		p.c.Reject(56, ps[0].raw)
		p.c.Reject(101, p.raw, []byte{248, 1})
		if p.audio != 0 {
			live = append(live, p)
		} else {
			permit(t, p, st.Candidate)
		}
	}
	var result error
	for _, done := range grantVoiceRound(t.Context(), live, st.Candidate) {
		result = errors.Join(result, <-done)
	}
	check(t, result)
}

func (x *confirmation) probe() {
	t, c := x.t, x.ps[0]
	plain := []byte{248, 1, 2, 3}
	wire := c.c.OK(101, c.raw, plain)
	if len(wire) != len(plain)+30 {
		t.Fatal("wrong overhead")
	}
	for _, p := range x.ps[1:] {
		equal(t, plain, p.c.openVoice(c.raw, wire, x.raw, 3000))
		p.c.Reject(102, c.raw, wire)
	}
}
