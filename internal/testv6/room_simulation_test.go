package testv6

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha512"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type receivedEvent struct {
	group.Event
	at time.Time
}

type occupant struct {
	permitMu    sync.Mutex
	permitUntil time.Time // Conservative local deadline, protected by permitMu.
	audio       byte      // Local switches reported by the continuous voice fixture.
	*nativeTunnel
	d             nativeDevice
	entry         string
	raw           []byte
	events        <-chan receivedEvent
	observe       func(group.Event)
	verified      map[string][]byte
	seen          map[string][]byte // Fixture pins after BUILD, separate from completed SAS.
	session       []byte
	paired        map[string]bool
	stop          context.CancelFunc
	stopHeartbeat context.CancelFunc
}

func (p *occupant) room(op string, code int) []byte {
	return p.post("/room/"+op, fieldsMap{"room": "friends", "entry_id": p.entry}, code)
}
func (p *occupant) action(op string, q group.Request, want int) []byte {
	p.t.Helper()
	q.Room = "friends"
	q.Entry = p.entry
	if op == "permit" || op == "ready" {
		// Negative probes must reach the authorization checks with a v1 envelope.
		return p.post("/room/group/"+op, group.ReportRequest{Request: q, TrustBoxes: [][]byte{}}, want)
	}
	return p.post("/room/group/"+op, q, want)
}
func (p *occupant) state() group.State {
	var st group.State
	unpackInto(p.t, p.action("state", group.Request{}, 200), &st)
	if st.VoiceProfile != group.VoiceProfile {
		p.t.Fatal("profile mismatch")
	}
	return st
}
func (p *occupant) next(kind string) receivedEvent {
	p.t.Helper()
	select {
	case e, ok := <-p.events:
		if !ok || e.Kind != kind {
			p.t.Fatalf("expected %s, got %q", kind, e.Kind)
		}
		return e
	case <-time.After(5 * time.Second):
		p.t.Fatalf("timed out waiting for %s", kind)
	}
	return receivedEvent{}
}
func (p *occupant) subscribe() {
	p.subscribeObserving(p.observe)
}

func (p *occupant) subscribeObserving(observe func(group.Event)) {
	t := p.t
	ctx, stop := context.WithCancel(t.Context())
	done := make(chan struct{})
	entry := must(enc.Marshal(fieldsMap{"room": "friends", "entry_id": p.entry}))
	body, err := p.roundTrip(ctx, "/room/events", "", entry, 200)
	check(t, err)
	evs := make(chan receivedEvent, 32)
	p.events = evs
	go func() {
		defer close(evs)
		defer body.Close()
		dec := cbor.NewDecoder(body)
		for {
			var e group.Event
			if err := dec.Decode(&e); err != nil {
				return
			}
			if observe != nil {
				observe(e)
			}
			if e.Kind == "state" {
				continue
			}
			select {
			case evs <- receivedEvent{e, time.Now()}:
			case <-ctx.Done():
				return
			}
		}
	}()
	heartbeat, cancelHeartbeat := context.WithCancel(ctx)
	p.stopHeartbeat = cancelHeartbeat
	go func(ctx context.Context) {
		defer close(done)
		ticker := time.NewTicker(store.RoomHeartbeat)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
			}
			reply, err := p.roundTrip(ctx, "/room/heartbeat", "", entry, 200)
			if err != nil {
				return
			}
			_, err = io.Copy(io.Discard, reply)
			reply.Close()
			if err != nil {
				return
			}
		}
	}(heartbeat)
	p.stop = func() { stop(); <-done }
	t.Cleanup(p.stop)
}

func sas(t *testing.T, i, r *occupant) {
	a, z := i.d, r.d
	first := i.c.OK(30, a.bundle(), z.bundle(), a.secret[96:])
	reply := r.c.OK(31, z.bundle(), a.bundle(), z.secret[96:], first)
	open := i.c.OK(32, reply)
	ct := r.c.OK(32, open)
	i.c.OK(32, ct)
	x, y := i.c.OK(33), r.c.OK(33)
	equal(t, x, y)
	left, right := i.c.OK(34, y), r.c.OK(34, x)
	i.verified[string(z.id)] = i.c.OK(35, right)
	r.verified[string(a.id)] = r.c.OK(35, left)
}
func (p *occupant) enter() {
	p.session = p.state().Session
	p.c.OK(40, []byte("friends"), p.session, p.raw, p.d.bundle())
	p.paired = make(map[string]bool)
}

func (p *occupant) remove(peer *occupant) {
	p.c.OK(44, peer.raw)
	delete(p.paired, peer.entry)
}

func (p *occupant) checkIdentity(peer *occupant) {
	p.t.Helper()
	d := peer.d
	for _, pins := range []map[string][]byte{p.verified, p.seen} {
		if pinned, ok := pins[string(d.id)]; ok {
			equal(p.t, pinned, identity.Hash(d.chain[len(d.chain)-1]))
		}
	}
}

// Check signed status against the fixture's actual account root and chain.
// Sample before requesting any snapshots and charge a full second for
// rounding the same-process test site's issue time down to Unix seconds.
func (p *occupant) authorize(ps []*occupant) {
	p.t.Helper()
	p.c.OK(66)
	for _, peer := range ps {
		p.checkIdentity(peer)
		p.snapshot(peer.d, false, false, nil)
	}
	p.c.OK(67, scalar(59000))
}

// The native call, relay request and ordered event must name the same attempt.
func handshake(t *testing.T, a, b *occupant, rid []byte) {
	t.Helper()
	if bytes.Compare(a.d.id, b.d.id) > 0 {
		a, b = b, a
	}
	a.checkIdentity(b)
	b.checkIdentity(a)
	relay := func(from, to *occupant, n int, wire []byte) []byte {
		from.action("pair", group.Request{Session: from.session, Round: hex.EncodeToString(rid), Peer: to.entry, Flight: n, Data: wire}, 200)
		ev := to.next("pair")
		if !bytes.Equal(ev.Session, to.session) || ev.Round != hex.EncodeToString(rid) || ev.From != from.entry || ev.Flight != n {
			t.Fatal("pair routed to wrong entry")
		}
		equal(t, wire, ev.Data)
		return ev.Data
	}
	m1 := a.c.OK(41, rid, b.raw, b.d.bundle(), a.d.secret[96:])
	m2 := b.c.OK(42, rid, a.raw, a.d.bundle(), b.d.secret[96:], relay(a, b, 1, m1))
	m3 := a.c.OK(43, rid, b.raw, relay(b, a, 2, m2))
	b.c.OK(43, rid, a.raw, relay(a, b, 3, m3))
	a.paired[b.entry], b.paired[a.entry] = true, true
}
func (p *occupant) reserveAndSubscribe() {
	p.t.Helper()
	q := fieldsMap{"room": "friends", "voice_profile": group.VoiceProfile}
	p.post("/room/preflight", q, 200)
	unpackInto(p.t, p.post("/room/reserve", q, 200), &p.entry)
	p.raw = must(hex.DecodeString(p.entry))
	p.subscribe()
	p.enter()
}

// Send both eligibility results and check that selection leaves callers on the old round.
func selectAddition(t *testing.T, ps []*occupant, seq uint64) group.State {
	t.Helper()
	formal, d := ps[:len(ps)-1], ps[len(ps)-1]
	st := formal[0].state()
	if st.Active == "" || len(st.Members) != len(formal) {
		t.Fatal("reservation interrupted the existing round")
	}
	var answers []group.ReportResult
	for _, p := range formal {
		p.checkIdentity(d)
		d.checkIdentity(p)
		p.snapshot(d.d, false, false, nil)
		d.snapshot(p.d, false, false, nil)
		p.post("/room/group/report", roomReport(st, p, d, eligibilityResult(d, seq, "eligible")), 200)
		answers = append(answers, eligibilityResult(p, seq, "eligible"))
	}
	d.post("/room/group/report", roomReport(st, d, d, answers...), 200)
	view := d.state()
	state := formal[0].state()
	if len(view.Waiting) != 1 || len(view.Waiting[0].Pairs) != len(formal) || view.Active != "" || view.Base != "" ||
		view.Waiting[0].Status != "preparing" || view.CandidateKind != "add" || view.Candidate == "" ||
		state.Active != st.Active || state.Base != st.Active || state.Candidate != view.Candidate ||
		!slices.Equal(state.Target, view.Target) || len(view.Target) != len(ps) || !slices.Contains(view.Target, d.entry) {
		t.Fatal("eligible request was not selected privately against the existing round")
	}
	for _, pair := range view.Waiting[0].Pairs {
		if pair.MemberResult != "eligible" || pair.WaitingResult != "eligible" {
			t.Fatal("missing bilateral result")
		}
	}
	for _, p := range formal {
		permit(t, p, st.Active)
	}
	d.action("permit", group.Request{Round: st.Active}, 403)
	chat(t, formal, st.Active, 0, []byte("waiting for admission"), false)
	return state
}

func eligibleAddition(t *testing.T, ps []*occupant, seq uint64) (string, []byte) {
	t.Helper()
	state := selectAddition(t, ps, seq)
	stop := refreshPermits(t, ps[:len(ps)-1], state.Active, 0)
	defer stop()
	return commitAddition(t, ps, state, stop)
}

func commitAddition(t *testing.T, ps []*occupant, state group.State, beforeLast func()) (string, []byte) {
	t.Helper()
	slices.SortFunc(ps, func(a, b *occupant) int { return bytes.Compare(a.raw, b.raw) })
	offerRound(t, ps, state, len(ps)-1)
	ps[1].action("packages", group.Request{Round: state.Candidate}, 403)
	return confirmRound(t, ps, state, beforeLast)
}

// Each addition needs its own confirmed round. Keep peers in protocol order
// after each join and check that only the new member needs fresh pairs.
func admitInTurn(t *testing.T, ps []*occupant) (string, []byte) {
	t.Helper()
	var round string
	var hash []byte
	for i, p := range ps {
		// This fixture also sends extra permission checks during every
		// build. Space successive additions by one refresh interval so a
		// fast local bridge does not spend the entire stream burst in setup.
		// The timed rotations and concurrent reservation tests run unpaced.
		if i >= 2 {
			time.Sleep(time.Second)
		}
		p.reserveAndSubscribe()
		if i == 0 {
			round, hash = establish(t, ps[:1], "", 0)
		} else {
			round, hash = eligibleAddition(t, ps[:i+1], 1)
		}
	}
	return round, hash
}

func establish(t *testing.T, ps []*occupant, previous string, wantPairs int) (string, []byte) {
	t.Helper()
	c := ps[0]
	var stopRenewals func()
	if previous != "" {
		stopRenewals = refreshPermits(t, ps, previous, 50)
		defer stopRenewals()
	}
	var state group.State
	until := time.Now().Add(65 * time.Second)
	for {
		state = c.state()
		if state.Candidate != "" {
			break
		}
		if time.Now().After(until) {
			t.Fatal("candidate never opened")
		}
		time.Sleep(180 * time.Millisecond)
	}
	if state.Active != previous {
		t.Fatal("unexpected active round")
	}
	discovered := time.Now()
	offerRound(t, ps, state, wantPairs)
	if len(ps) > 1 {
		ps[1].action("packages", group.Request{Round: state.Candidate}, 403)
	}
	round, hash := confirmRound(t, ps, state, stopRenewals)
	t.Logf("candidate observed through new permits and probe frame %s", time.Since(discovered))
	return round, hash
}

func startRound(t *testing.T, ps []*occupant, state group.State) []byte {
	t.Helper()
	c := ps[0]
	if state.Candidate == "" || state.Creator != c.entry || len(state.Target) != len(ps) {
		t.Fatal("unexpected candidate roster")
	}
	rid := must(hex.DecodeString(state.Candidate))
	roster := make([][][]byte, len(ps))
	visible := slices.Clone(state.Members)
	for _, w := range state.Waiting {
		visible = append(visible, w.Place)
	}
	for i, p := range ps {
		equal(t, state.Session, p.session)
		if state.Target[i] != p.entry || !slices.ContainsFunc(visible, func(m store.Place) bool {
			return m.Entry == p.entry && m.Account == hex.EncodeToString(p.d.account) && bytes.Equal(m.Device, p.d.id)
		}) {
			t.Fatal("candidate changed an entry or device")
		}
		roster[i] = [][]byte{p.raw, p.d.account, p.d.id, identity.Hash(p.d.chain[len(p.d.chain)-1])}
	}
	revision := state.Revision
	var base any
	switch state.CandidateKind {
	case "first", "add":
		revision++
	case "rotate":
		base = must(hex.DecodeString(state.Base))
	case "rebuild":
	default:
		t.Fatal("invalid target kind")
	}
	target := pack(state.CandidateKind, base, revision)
	if len(roster) > 1 {
		reversed := slices.Clone(roster)
		slices.Reverse(reversed)
		c.c.Reject(63, rid, must(enc.Marshal(reversed)), target)
	}
	for _, p := range ps {
		p.authorize(ps)
		p.c.OK(63, rid, must(enc.Marshal(roster)), target)
	}
	return rid
}

func submitOffers(t *testing.T, ps []*occupant, state group.State, wantPairs int) {
	t.Helper()
	c := ps[0]
	rid := startRound(t, ps, state)
	started := time.Now()
	pairs := 0
	for i, p := range ps {
		for _, z := range ps[i+1:] {
			if p.paired[z.entry] != z.paired[p.entry] {
				t.Fatal("only one endpoint recorded a completed pair")
			}
			if p.paired[z.entry] {
				continue
			}
			handshake(t, p, z, rid)
			pairs++
		}
	}
	if pairs != wantPairs {
		t.Fatalf("completed %d new pqKK pairs, want %d", pairs, wantPairs)
	}
	t.Logf("%d members, %d fresh pqKK pairs, %d reused in %s", len(ps), pairs, len(ps)*(len(ps)-1)/2-pairs, time.Since(started))
	for _, p := range ps {
		var prep []cbor.RawMessage
		unpackInto(t, p.c.OK(50, rid, c.raw), &prep)
		var pkg []byte
		unpackInto(t, prep[1], &pkg)
		p.action("offer", group.Request{Round: state.Candidate, Data: prep[0], Package: pkg}, 200)
	}
}

func offerRound(t *testing.T, ps []*occupant, state group.State, wantPairs int) {
	t.Helper()
	preparing := time.Now()
	submitOffers(t, ps, state, wantPairs)
	if state.Active != "" {
		formal := formalPeers(t, ps, state)
		permit(t, formal[0], state.Active)
		chat(t, formal, state.Active, 0, []byte("old round during preparation"), false)
	}
	submitConsents(t, ps, state)
	t.Logf("start through consent %s", time.Since(preparing))
}

func submitConsents(t *testing.T, ps []*occupant, state group.State) {
	t.Helper()
	rid := must(hex.DecodeString(state.Candidate))
	for _, p := range ps {
		offers := p.action("offers", group.Request{Round: state.Candidate}, 200)
		p.action("consent", group.Request{Round: state.Candidate, Data: p.c.OK(51, rid, offers)}, 200)
	}
}

func formalPeers(t *testing.T, ps []*occupant, state group.State) []*occupant {
	t.Helper()
	formal := slices.DeleteFunc(slices.Clone(ps), func(p *occupant) bool {
		return !slices.ContainsFunc(state.Members, func(m store.Place) bool {
			return m.Entry == p.entry && bytes.Equal(m.Device, p.d.id)
		})
	})
	if len(formal) == 0 || len(formal) != len(state.Members) {
		t.Fatal("active round must retain every formal endpoint")
	}
	return formal
}

func (p *occupant) verifiedMask(ps []*occupant) uint16 {
	var mask uint16
	for j, peer := range ps {
		if p != peer && bytes.Equal(p.verified[string(peer.d.id)], identity.Hash(peer.d.chain[len(peer.d.chain)-1])) {
			mask |= 1 << j
		}
	}
	return mask
}

func buildInputs(t *testing.T, ps []*occupant, p *occupant, rid string) ([]byte, []byte) {
	t.Helper()
	value := func(op string, peer string) []byte {
		var b []byte
		unpackInto(t, p.action(op, group.Request{Round: rid, Peer: peer}, 200), &b)
		return b
	}
	row := value("consents", "")
	if p != ps[0] {
		return row, value("welcome", "")
	}
	packages := make([][]byte, 0, len(ps)-1)
	for _, peer := range ps[1:] {
		packages = append(packages, value("packages", peer.entry))
	}
	return row, must(enc.Marshal(packages))
}

func buildReady(t *testing.T, ps []*occupant, rid string) []byte {
	t.Helper()
	c := ps[0]
	building := time.Now()
	var digest []byte
	raw := must(hex.DecodeString(rid))
	for i, p := range ps {
		row, input := buildInputs(t, ps, p, rid)
		var v [][]byte
		unpackInto(t, p.c.OK(52, raw, row, input), &v)
		if p.seen == nil {
			p.seen = make(map[string][]byte)
		}
		for _, peer := range ps {
			if p != peer {
				p.checkIdentity(peer)
				p.seen[string(peer.d.id)] = identity.Hash(peer.d.chain[len(peer.d.chain)-1])
			}
		}
		if i == 0 {
			digest = v[1]
			c.action("publish", group.Request{Round: rid, Data: v[0]}, 200)
			c.c.Reject(55, c.raw)
		} else {
			equal(t, digest, v[1])
			p.c.Reject(55, c.raw)
		}
		p.c.OK(70, raw, binary.BigEndian.AppendUint16(nil, p.verifiedMask(ps)))
		var trust [][]byte
		unpackInto(t, p.c.OK(71, raw), &trust)
		ready := group.ReportRequest{
			Request:    group.Request{Room: "friends", Entry: p.entry, Round: rid, Data: v[2], Hash: v[1]},
			TrustBoxes: trust,
		}
		p.post("/room/group/ready", ready, 200)
	}
	t.Logf("build through all ready rows %s", time.Since(building))
	return digest
}

func confirmRound(t *testing.T, ps []*occupant, state group.State, beforeLast func()) (string, []byte) {
	t.Helper()
	digest := buildReady(t, ps, state.Candidate)
	return acceptReady(t, ps, state, digest, beforeLast)
}

func acceptReady(t *testing.T, ps []*occupant, state group.State, digest []byte, beforeLast func()) (string, []byte) {
	t.Helper()
	c := ps[0]
	previous := state.Active
	observer := c
	if previous != "" {
		observer = formalPeers(t, ps, state)[0]
	}
	until := time.Now().Add(15 * time.Second)
	rid := state.Candidate
	call := func(p *occupant, op string, q group.Request) []byte { q.Round = rid; return p.action(op, q, 200) }
	raw := must(hex.DecodeString(rid))
	for !c.state().VerifyReady {
		if time.Now().After(until) {
			t.Fatal("ready verification did not open")
		}
		time.Sleep(100 * time.Millisecond)
	}
	rows := make([]group.Readies, len(ps))
	for i, p := range ps {
		if state.CandidateKind == "rotate" {
			p.authorize(ps)
		}
		unpackInto(t, call(p, "readies", group.Request{}), &rows[i])
		if rows[i].Data == nil || len(rows[i].Data) != 32*(len(ps)-1) ||
			rows[i].TrustBoxes == nil || len(rows[i].TrustBoxes) != len(ps)-1 {
			t.Fatal("invalid directed ready row")
		}
	}
	confirming := time.Now()
	for i, p := range ps {
		p.c.OK(60, raw, digest, rows[i].Data, must(enc.Marshal(rows[i].TrustBoxes)))
		if i == len(ps)-1 && beforeLast != nil {
			beforeLast()
		}
		if i == len(ps)-1 {
			p.action("permit", group.Request{Round: rid}, 403)
			if previous != "" {
				lease := permit(t, observer, previous)
				info := lease.Rotation
				if info.Candidate != rid || info.CandidateKind != state.CandidateKind || info.Base != previous ||
					info.TargetCount != len(ps) || info.Members != len(state.Members) || !info.VerifyReady || info.Ready != len(ps) || info.Accepted != i ||
					(state.CandidateKind == "rotate" && info.NextInMS != 0) {
					t.Fatal("permit must show the pending confirmations without advancing the round")
				}
			}
			if st := observer.state(); st.Active != previous || !st.VerifyReady || !slices.EqualFunc(st.Members, state.Members, func(a, b store.Place) bool {
				return a.Entry == b.Entry && a.Admitted == b.Admitted
			}) {
				t.Fatal("switched before every endpoint accepted its ready MACs")
			}
		}
		p.c.OK(72, raw)
		call(p, "accept", group.Request{Hash: digest})
	}
	t.Logf("all confirmations %s", time.Since(confirming))
	revision := state.Revision
	if state.CandidateKind == "first" || state.CandidateKind == "add" {
		revision++
	}
	if previous != "" {
		// An HTTP rejection can be observed before reading the ordered decision.
		_, request := observer.beginPermit(previous, 0)
		var replaced group.RoundReplaced
		unpackInto(t, observer.post("/room/group/permit", request, 409), &replaced)
		if replaced.Code != "ROUND_REPLACED" || !bytes.Equal(replaced.Session, state.Session) || replaced.Entry != observer.entry ||
			replaced.Round != previous || replaced.Replacement != rid || !bytes.Equal(replaced.Hash, digest) {
			t.Fatal("wrong replacement")
		}
	}
	var live []*occupant
	for i, p := range ps {
		ev := p.next("switch")
		base := ""
		if slices.ContainsFunc(state.Members, func(m store.Place) bool { return m.Entry == p.entry }) {
			base = previous
		}
		if ev.Round != rid || ev.Revision != revision || !bytes.Equal(ev.Session, p.session) || ev.CandidateKind != state.CandidateKind ||
			!slices.Equal(ev.Target, state.Target) || !bytes.Equal(ev.Hash, digest) || ev.Base != base ||
			ev.OldReceiveMS < 0 || ev.OldReceiveMS > 1000 || base == "" && ev.OldReceiveMS != 0 ||
			!slices.EqualFunc(ev.Members, ps, func(m store.Place, peer *occupant) bool {
				return m.Admitted && m.Entry == peer.entry && bytes.Equal(m.Device, peer.d.id) && m.Account == hex.EncodeToString(peer.d.account)
			}) {
			t.Fatal("invalid ordered switch or receive grace")
		}
		p.c.OK(68, raw)
		remaining := max(0, time.Until(ev.at.Add(time.Duration(ev.OldReceiveMS)*time.Millisecond)).Milliseconds())
		p.c.OK(53, raw, digest, rows[i].Data, scalar(uint64(remaining)))
		p.c.Reject(56, c.raw)
		p.c.Reject(101, p.raw, []byte{248, 1})
		if p.audio != 0 {
			live = append(live, p)
		} else {
			// The protocol-only fixtures exercise the initial null rows
			// and a deterministic mailbox order.
			permit(t, p, rid)
		}
	}
	for _, err := range grantVoiceRound(t.Context(), live, rid) {
		check(t, err)
	}
	t.Logf("confirm through all new permits %s", time.Since(confirming))
	plain := []byte{248, 1, 2, 3}
	wire := c.c.OK(101, c.raw, plain)
	if len(wire) != len(plain)+30 {
		t.Fatal("wrong overhead")
	}
	for _, p := range ps[1:] {
		equal(t, plain, p.c.OK(102, c.raw, wire))
		p.c.Reject(102, c.raw, wire)
	}
	return rid, digest
}

// Sample each honest endpoint every second throughout both the old round
// and candidate construction. A candidate cannot starve a healthy lease.
func refreshPermits(t *testing.T, ps []*occupant, round string, minimum int) func() {
	ctx, cancel := context.WithCancel(t.Context())
	var wg sync.WaitGroup
	// Only the owning goroutine writes a sample. Read it after wg.Wait.
	type timings struct {
		count                                        int
		minRemaining, maxWait, maxRequest, firstEcho time.Duration
	}
	startedRound := time.Now()
	samples := make([]timings, len(ps))
	for i, p := range ps {
		wg.Go(func() {
			tick := time.NewTicker(time.Second)
			defer tick.Stop()
			sample := &samples[i]
			last := time.Now()
			for {
				select {
				case <-ctx.Done():
					return
				case <-tick.C:
				}
				started, expiry, lease, echo, err := p.renew(ctx, round)
				wait := started.Sub(last)
				if echo && sample.firstEcho == 0 {
					sample.firstEcho = time.Since(startedRound)
				}
				if ctx.Err() != nil {
					return
				}
				now := time.Now()
				// Match Apple mediaDeadline: time spent waiting for the reply
				// consumes this permit too. Neither lease may have lapsed.
				next := started.Add(time.Duration(lease.TTL) * time.Millisecond)
				remaining, request := expiry.Sub(now), now.Sub(started)
				valid := err == nil && lease.valid(p, round)
				if !valid || remaining <= 0 || !now.Before(next) {
					t.Errorf("renewal failed (wait %s, request %s, previous remaining %s, new remaining %s, valid %t, error %v)",
						wait, request, remaining, next.Sub(now), valid, err)
					return
				}
				if sample.minRemaining == 0 || remaining < sample.minRemaining {
					sample.minRemaining = remaining
				}
				sample.maxWait = max(sample.maxWait, wait)
				sample.maxRequest = max(sample.maxRequest, request)
				sample.count++
				last = now
			}
		})
	}
	return sync.OnceFunc(func() {
		cancel()
		wg.Wait()
		var total timings
		for _, s := range samples {
			// A short preparation can finish before the first renewal tick.
			if minimum > 0 && !t.Failed() && s.firstEcho == 0 {
				t.Error("missing fresh progress for at least one direction")
			}
			if !t.Failed() && s.count < minimum {
				t.Errorf("only %d successful one-second renewals for one endpoint, want at least %d", s.count, minimum)
			}
			total.firstEcho = max(total.firstEcho, s.firstEcho)
			total.count += s.count
			if s.count > 0 && (total.minRemaining == 0 || s.minRemaining < total.minRemaining) {
				total.minRemaining = s.minRemaining
			}
			total.maxWait = max(total.maxWait, s.maxWait)
			total.maxRequest = max(total.maxRequest, s.maxRequest)
		}
		if minimum > 0 {
			t.Logf("fresh progress on all directions by %s", total.firstEcho)
		}
		t.Logf("%d renewals, minimum previous permit remaining %s, maximum wait before request %s, maximum request including decode %s",
			total.count, total.minRemaining, total.maxWait, total.maxRequest)
	})
}

// Always release the lock, including when the native test bridge rejects
// an expired ticket and ends the renewal goroutine.
func (p *occupant) renew(ctx context.Context, round string) (time.Time, time.Time, mediaLease, bool, error) {
	p.permitMu.Lock()
	defer p.permitMu.Unlock()
	start, previous := time.Now(), p.permitUntil
	var lease mediaLease
	ticket, q, err := p.requestPermit(round, max(1, p.audio))
	if err != nil {
		return start, previous, lease, false, err
	}
	body, err := p.roundTrip(ctx, "/room/group/permit", "", must(enc.Marshal(q)), 200)
	if err != nil {
		return start, previous, lease, false, err
	}
	defer body.Close()
	if err = cbor.NewDecoder(body).Decode(&lease); err != nil || !lease.valid(p, round) {
		return start, previous, lease, false, err
	}
	reports, err := p.applyPermit(ticket, lease)
	if err != nil {
		return start, previous, lease, false, err
	}
	p.permitUntil = start.Add(time.Duration(lease.TTL) * time.Millisecond)
	fresh := true
	for _, report := range reports {
		if bytes.Equal(report, []byte{0xf6}) {
			fresh = false
			continue
		}
		if p.audio != 0 {
			var status []uint64
			if err := cbor.Unmarshal(report, &status); err != nil || len(status) != 2 ||
				status[0] != uint64(p.audio) || status[1] == 0 || status[1] > 3000 {
				return start, previous, lease, false, fmt.Errorf("unexpected remote switches during continuous voice")
			}
		}
	}
	return start, previous, lease, fresh, nil
}

type mediaLease struct {
	Session    []byte   `cbor:"session"`
	Entry      string   `cbor:"entry_id"`
	Boxes      [][]byte `cbor:"audio_boxes"`
	TrustBoxes [][]byte `cbor:"trust_boxes"`
	Round      string   `cbor:"round"`
	Refresh    int      `cbor:"refresh_ms"`
	TTL        int      `cbor:"ttl_ms"`
	Rotation   struct {
		Number        int    `cbor:"number"`
		Reason        string `cbor:"reason"`
		Members       int    `cbor:"members"`
		NextInMS      int    `cbor:"next_in_ms"`
		Candidate     string `cbor:"candidate"`
		CandidateKind string `cbor:"candidate_kind"`
		Base          string `cbor:"base"`
		TargetCount   int    `cbor:"target_count"`
		Ready         int    `cbor:"ready"`
		Accepted      int    `cbor:"accepted"`
		VerifyReady   bool   `cbor:"verify_ready"`
	} `cbor:"rotation"`
}

func (l mediaLease) valid(p *occupant, round string) bool {
	if l.Boxes == nil || l.TrustBoxes == nil || len(l.TrustBoxes) != len(l.Boxes) || len(l.Boxes) != l.Rotation.Members-1 {
		return false
	}
	for _, box := range l.TrustBoxes {
		if box != nil && (len(box) != 42 || binary.BigEndian.Uint64(box) == 0) {
			return false
		}
	}
	return bytes.Equal(l.Session, p.session) && l.Entry == p.entry && l.Round == round &&
		l.TTL > 0 && l.TTL <= 3000 && l.Refresh == 1000
}
func (p *occupant) beginPermit(round string, state byte) ([]byte, group.ReportRequest) {
	p.t.Helper()
	ticket, q, err := p.requestPermit(round, state)
	check(p.t, err)
	return ticket, q
}

func (p *occupant) requestPermit(round string, state byte) ([]byte, group.ReportRequest, error) {
	v, err := p.permitCall(64, must(hex.DecodeString(round)), []byte{state})
	if err != nil {
		return nil, group.ReportRequest{}, err
	}
	if len(v) != 3 {
		return nil, group.ReportRequest{}, fmt.Errorf("unexpected native permit request")
	}
	var ticket []byte
	var boxes [][]byte
	if err := cbor.Unmarshal(v[0], &ticket); err != nil {
		return nil, group.ReportRequest{}, err
	}
	if err := cbor.Unmarshal(v[1], &boxes); err != nil {
		return nil, group.ReportRequest{}, err
	}
	var trust [][]byte
	if err := cbor.Unmarshal(v[2], &trust); err != nil {
		return nil, group.ReportRequest{}, err
	}
	if trust == nil || len(trust) != len(boxes) {
		return nil, group.ReportRequest{}, fmt.Errorf("missing trust reports")
	}
	for _, box := range trust {
		if len(box) != 42 || binary.BigEndian.Uint64(box) == 0 {
			return nil, group.ReportRequest{}, fmt.Errorf("invalid trust report")
		}
	}
	return ticket, group.ReportRequest{Request: group.Request{Room: "friends", Entry: p.entry, Session: p.session, Round: round, AudioBoxes: &boxes}, TrustBoxes: trust}, nil
}
func (p *occupant) finishPermit(ticket []byte, lease mediaLease) []cbor.RawMessage {
	p.t.Helper()
	reports, err := p.applyPermit(ticket, lease)
	check(p.t, err)
	return reports
}

// Return even a native rejection to the renewal sampler. It needs both
// deadlines and the request duration to diagnose a gap under load.
func (p *occupant) permitCall(op uint32, args ...[]byte) ([]cbor.RawMessage, error) {
	raw, ok, err := p.c.exchange(op, args...)
	if err != nil {
		return nil, err
	}
	if !ok {
		return nil, fmt.Errorf("native permit operation %d rejected", op)
	}
	var v []cbor.RawMessage
	if err := cbor.Unmarshal(raw, &v); err != nil {
		return nil, err
	}
	return v, nil
}

func (p *occupant) applyPermit(ticket []byte, lease mediaLease) ([]cbor.RawMessage, error) {
	v, err := p.permitCall(65, must(hex.DecodeString(lease.Round)), ticket, scalar(uint64(lease.TTL)), scalar(uint64(lease.Refresh)), must(enc.Marshal(lease.Boxes)), must(enc.Marshal(lease.TrustBoxes)))
	if err != nil {
		return nil, err
	}
	if len(v) != 3 || !bytes.Equal(v[1], []byte{0xf4}) || !bytes.Equal(v[2], []byte{0x80}) {
		return nil, fmt.Errorf("unexpected reserved permit result")
	}
	var reports []cbor.RawMessage
	if err := cbor.Unmarshal(v[0], &reports); err != nil {
		return nil, err
	}
	if len(reports) != len(lease.Boxes) {
		return nil, fmt.Errorf("missing permit report slots")
	}
	return reports, nil
}
func permit(t *testing.T, p *occupant, round string) mediaLease {
	t.Helper()
	var result mediaLease
	p.permitMu.Lock()
	defer p.permitMu.Unlock()
	start := time.Now()
	ticket, q := p.beginPermit(round, p.audio)
	unpackInto(t, p.post("/room/group/permit", q, 200), &result)
	if !result.valid(p, round) {
		t.Fatal("invalid permit duration")
	}
	p.finishPermit(ticket, result)
	p.permitUntil = start.Add(time.Duration(result.TTL) * time.Millisecond)
	return result
}
func chat(t *testing.T, ps []*occupant, round string, from int, body []byte, file bool) map[*occupant][]byte {
	p := ps[from]
	op := uint32(57)
	kind := byte(0)
	if file {
		op = 58
		kind = 1
	}
	return deliverChat(t, ps, round, p, kind, body, p.c.OK(op, body))
}

func deliverChat(t *testing.T, ps []*occupant, round string, p *occupant, kind byte, body, wire []byte) map[*occupant][]byte {
	t.Helper()
	p.action("chat", group.Request{Round: round, Data: wire}, 200)
	opened := make(map[*occupant][]byte)
	for _, z := range ps {
		if z != p {
			e := z.next("chat")
			if e.Round != round || e.From != p.entry {
				t.Fatal("wrong broadcast target")
			}
			out := z.c.OK(59, e.Data)
			equal(t, out[:32], p.raw)
			if out[32] != kind {
				t.Fatal("payload type")
			}
			equal(t, out[33:], body)
			opened[z] = out[33:]
		}
	}
	return opened
}

// Hold the real HTTP response just after its first successful segment write.
// Bytes already handed to the transport cannot be recalled. The production
// handler must check SQL again before handing off the second segment.
type segmentGate struct {
	http.ResponseWriter
	sent, release chan struct{}
	once          sync.Once
}

func (g *segmentGate) Unwrap() http.ResponseWriter { return g.ResponseWriter }
func (g *segmentGate) Write(b []byte) (int, error) {
	n, err := g.ResponseWriter.Write(b)
	g.once.Do(func() { _ = http.NewResponseController(g.ResponseWriter).Flush(); close(g.sent); <-g.release })
	return n, err
}

func enrollRoom(t *testing.T, f *gatewayFixture, count int) []*occupant {
	ps := make([]*occupant, count)
	for i := range ps {
		p := &occupant{nativeTunnel: f.open(t, true), verified: make(map[string][]byte)}
		ps[i] = p
		root := p.c.OK(1)
		d := rootDevice(p.nativeTunnel, root, seed(byte(100+i)))
		p.d = d
		r := p.register(d, fmt.Sprintf("Fixture %d", i+1))
		if i == 0 {
			check(t, f.db.Bootstrap(t.Context(), f.instance.Site, r.ID, r.Fingerprint))
		} else {
			ps[0].admin("/admin/approve", fieldsMap{"request": r.ID, "fingerprint": r.Fingerprint})
		}
		p.activate(d, root)
		p.login(d)

		// Apple watches the lobby from login onward. Without an open stream
		// early arrivals can hit the HTTP/2 idle timeout while others enroll
		// and complete all 45 local SAS exchanges.
		lobby, err := p.roundTrip(t.Context(), "/events", "", must(enc.Marshal(fieldsMap{})), 200)
		check(t, err)
		done := make(chan struct{})
		go func() {
			defer close(done)
			defer lobby.Close()
			_, _ = io.Copy(io.Discard, lobby)
		}()
		t.Cleanup(func() { <-done }) // t.Context cancels the stream before cleanup.
	}
	return ps
}

// Real room streams, including a subscriber that arrives after the first
// commit. A reservation can see its own identity and formal peers only.
func TestWaitingViewsAndFirstSuccession(t *testing.T) {
	f := startGateway(t)
	ps := enrollRoom(t, f, 3)
	a, d, e := ps[0], ps[1], ps[2]
	for _, p := range ps {
		unpackInto(t, p.post("/room/reserve", fieldsMap{"room": "friends", "voice_profile": group.VoiceProfile}, 200), &p.entry)
		p.raw = must(hex.DecodeString(p.entry))
	}
	read := func(p *occupant) (func() *group.State, context.CancelFunc) {
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		q := fieldsMap{"room": "friends", "entry_id": p.entry}
		body, err := p.roundTrip(ctx, "/room/events", "", must(enc.Marshal(q)), 200)
		check(t, err)
		t.Cleanup(func() { body.Close() })
		dec := cbor.NewDecoder(body)
		return func() *group.State {
			t.Helper()
			var event group.Event
			check(t, dec.Decode(&event))
			if event.Kind != "state" || event.State == nil {
				t.Fatal("unexpected content on waiting stream")
			}
			return event.State
		}, cancel
	}
	privateView := func(st *group.State, p *occupant, formal int) {
		t.Helper()
		if len(st.Members) != formal || len(st.Waiting) != 1 || st.Waiting[0].Entry != p.entry || st.Waiting[0].Admitted ||
			st.Candidate != "" || st.Active != "" || st.Hash != nil || st.Target != nil ||
			(formal == 1 && (st.Members[0].Entry != a.entry || st.Members[0].Alias != "")) {
			t.Fatal("wrong recipient view")
		}
	}
	first := a.state()
	nextD, stopD := read(d)
	privateView(nextD(), d, 0)
	d.action("offers", group.Request{Round: first.Candidate}, 403)
	a.subscribe()
	a.enter()
	round, _ := establish(t, ps[:1], "", 0)
	privateView(nextD(), d, 1)
	places, err := f.db.Places(t.Context(), "friends")
	check(t, err)
	for _, p := range places {
		if p.Entry == a.entry {
			_, err = f.db.MediaAlias(t.Context(), store.Member{ID: p.Account, LoginID: p.Login}, "friends", a.entry)
			check(t, err)
		}
	}
	current := a.state()
	if current.Active != round || len(current.Waiting) != 2 || current.Members[0].Alias == "" {
		t.Fatal("formal subscriber did not retain the active roster and both requests")
	}
	a.post("/room/group/report", roomReport(current, a, e, eligibilityResult(e, 1, "unavailable")), 200)
	nextE, _ := read(e)
	late := nextE()
	privateView(late, e, 1)
	if w := late.Waiting[0]; w.Status != "checking" || len(w.Pairs) != 1 ||
		w.Pairs[0].MemberResult != "unavailable" || w.Pairs[0].WaitingResult != "" {
		t.Fatal("late subscriber did not receive the current one-sided request")
	}
	for _, p := range []*occupant{d, e} {
		st := p.state()
		privateView(&st, p, 1)
		p.room("heartbeat", 200)
		p.action("permit", group.Request{Round: round}, 403)
		p.action("chat", group.Request{Round: round}, 403)
		p.action("pair", group.Request{Session: st.Session, Round: st.Candidate, Peer: a.entry, Flight: 1}, 403)
		p.post("/room/group/state", group.Request{Room: "friends", Entry: a.entry}, 403)
		p.post("/files/reserve", fieldsMap{"room": "friends", "entry_id": p.entry, "round": round, "id": strings.Repeat("ab", 16), "size": 64, "sha384": strings.Repeat("cd", 48)}, 403)
		p.post("/files/catalog", fieldsMap{"room": "friends", "entry_id": p.entry}, 403)
	}
	permit(t, a, round)
	stopD()
	deadline := time.Now().Add(3 * time.Second)
	for len(a.state().Waiting) != 1 {
		if time.Now().After(deadline) {
			t.Fatal("disconnected reservation was not released")
		}
		time.Sleep(10 * time.Millisecond)
	}
	d.room("heartbeat", 403)
	if st := a.state(); st.Active != round || st.Revision != current.Revision || st.Waiting[0].Entry != e.entry {
		t.Fatal("unrelated state lost on disconnect")
	}
	permit(t, a, round)
	a.room("leave", 200)
	next := nextE()
	if bytes.Equal(next.Session, current.Session) || next.Revision != 1 || len(next.Members) != 0 ||
		next.Active != "" || next.CandidateKind != "first" || !slices.Equal(next.Target, []string{e.entry}) ||
		next.Waiting[0].Status != "preparing" || len(next.Waiting[0].Pairs) != 0 {
		t.Fatal("last departure did not start an independent session")
	}
	e.action("permit", group.Request{Round: round}, 403)
}

// Both endpoints abandon tentative pairs, keep the original admission and
// complete the replacement candidate with fresh proposals.
func TestAdditionRetryAfterOffers(t *testing.T) {
	ps := enrollRoom(t, startGateway(t), 2)
	a, d := ps[0], ps[1]
	a.reserveAndSubscribe()
	old, _ := establish(t, ps[:1], "", 0)
	d.reserveAndSubscribe()
	first := selectAddition(t, ps, 1)
	slices.SortFunc(ps, func(a, b *occupant) int { return bytes.Compare(a.raw, b.raw) })
	submitOffers(t, ps, first, 1)
	stale := group.Request{Round: first.Candidate}
	offers := a.action("offers", stale, 200)
	d.action("abort", stale, 200)
	next := a.state()
	if next.CandidateKind != "add" || next.Candidate == first.Candidate || next.Base != old ||
		!slices.Equal(next.Target, first.Target) || d.state().Candidate != next.Candidate {
		t.Fatal("retry lost the reservation, changed the base or reused the cancelled round")
	}
	a.action("abort", stale, 409)
	a.action("offers", stale, 409)
	a.action("offers", group.Request{Round: next.Candidate}, 409)
	for i, p := range ps {
		p.c.OK(54, must(hex.DecodeString(first.Candidate)))
		p.remove(ps[1-i])
	}
	permit(t, a, old)
	chat(t, []*occupant{a}, old, 0, []byte("retrying"), false)
	submitOffers(t, ps, next, 1)
	if bytes.Equal(offers, a.action("offers", group.Request{Round: next.Candidate}, 200)) {
		t.Fatal("retry reused the cancelled proposals")
	}
	for _, p := range ps {
		p.c.Reject(54, must(hex.DecodeString(first.Candidate)))
	}
	submitConsents(t, ps, next)
	confirmRound(t, ps, next, nil)
}

// Check every original endpoint during preparation and on both sides of the
// ordered switch. This bridge rebinds per packet. Rust and Apple also hold tracks.
func TestAdditionPreservesNativeRound(t *testing.T) {
	for _, n := range []int{1, 3, 9} {
		t.Run(fmt.Sprintf("%d_to_%d", n, n+1), func(t *testing.T) {
			ps := enrollRoom(t, startGateway(t), n+1)
			for i, p := range ps {
				for _, peer := range ps[i+1:] {
					sas(t, p, peer)
				}
			}
			old, _ := admitInTurn(t, ps[:n])
			formal := slices.Clone(ps[:n])
			// Keep all original receivers leased while the probe visits
			// every direction, including the 72 paths in a nine-person room.
			stopRenewals := refreshPermits(t, formal, old, 0)
			defer stopRenewals()
			d := ps[n]
			d.reserveAndSubscribe()
			st := selectAddition(t, ps, 1)
			slices.SortFunc(ps, func(a, b *occupant) int { return bytes.Compare(a.raw, b.raw) })
			probe := func(stage string) {
				t.Helper()
				d.c.Reject(64, must(hex.DecodeString(old)), []byte{0})
				d.c.Reject(57, []byte(stage))
				d.c.Reject(101, d.raw, []byte{248, 1})
				for _, p := range ps {
					p.c.Reject(64, must(hex.DecodeString(st.Candidate)), []byte{0})
				}
				for i, p := range formal {
					lease := permit(t, p, old)
					if len(lease.Boxes) != n-1 || lease.Rotation.TargetCount != n+1 {
						t.Fatalf("%s: permit audience changed", stage)
					}
					body := []byte(stage)
					wire := p.c.OK(57, body)
					deliverChat(t, formal, old, p, 0, body, wire)
					d.c.Reject(59, wire)
					plain := []byte{248, byte(i)}
					frame := p.c.OK(101, p.raw, plain)
					d.c.Reject(102, p.raw, frame)
					for _, peer := range formal {
						if peer != p {
							equal(t, plain, peer.c.OK(102, p.raw, frame))
						}
					}
				}
				t.Logf("%s: %d original senders, %d receiving paths, applicant denied", stage, n, n*(n-1))
			}
			submitOffers(t, ps, st, n)
			probe("after offers")
			submitConsents(t, ps, st)
			late := make([][]byte, n)
			confirmRound(t, ps, st, func() {
				probe("before last confirmation")
				for i, p := range formal {
					late[i] = p.c.OK(101, p.raw, []byte{248, byte(i), 1})
				}
				stopRenewals()
			})
			// All endpoints have installed their new permit. Only originals
			// can still open a delayed old packet, once, inside the event grace.
			for i, p := range formal {
				d.c.Reject(102, p.raw, late[i])
				for _, peer := range formal {
					if peer != p {
						equal(t, []byte{248, byte(i), 1}, peer.c.OK(102, p.raw, late[i]))
						peer.c.Reject(102, p.raw, late[i])
					}
				}
			}
			for i, p := range ps {
				plain := []byte{248, byte(i), 2}
				fresh := p.c.OK(101, p.raw, plain)
				for _, peer := range ps {
					if peer != p {
						equal(t, plain, peer.c.OK(102, p.raw, fresh))
					}
				}
			}
			t.Logf("after switch: %d delayed paths, %d denied to applicant, %d new paths", n*(n-1), n, n*(n+1))
		})
	}
}

// Follow the v1 sequence through a solo round, a join and a departure.
// Use only successful enrollment and login exchanges in this lifecycle test.
func TestRoomAdmissionAtCutover(t *testing.T) {
	f := startGateway(t)
	join := func(id byte, name string, admin *occupant) *occupant {
		p := &occupant{nativeTunnel: f.open(t, true), verified: make(map[string][]byte)}
		root := p.c.OK(1)
		d := rootDevice(p.nativeTunnel, root, seed(id))
		p.d = d
		var r store.Request
		unpackInto(t, p.post("/register", fieldsMap{"request": applicationID(), "account": d.account, "root": d.root, "cert": d.chain[0], "name": name}, 200), &r)
		if admin == nil {
			check(t, f.db.Bootstrap(t.Context(), f.instance.Site, r.ID, r.Fingerprint))
		} else {
			admin.admin("/admin/approve", fieldsMap{"request": r.ID, "fingerprint": r.Fingerprint})
		}
		backup := p.c.OK(11, []byte("chirpkey"), password, root)
		equal(t, p.c.OK(12, []byte("chirpkey"), password, backup), root)
		p.post("/activate", fieldsMap{"mac": p.mac(d, p.challenge("/activate", d)), "backup_confirmed": true}, 200)
		p.post("/login", fieldsMap{"mac": p.mac(d, p.challenge("/login", d))}, 200)
		for _, op := range []string{"preflight", "reserve"} {
			p.post("/room/"+op, fieldsMap{"room": "friends"}, 400)
			p.post("/room/"+op, fieldsMap{"room": "friends", "voice_profile": "unknown"}, 400)
		}
		p.post("/room/preflight", fieldsMap{"room": "friends", "voice_profile": "chirp-voice-tree-v1"}, 200)
		unpackInto(t, p.post("/room/reserve", fieldsMap{"room": "friends", "voice_profile": "chirp-voice-tree-v1"}, 200), &p.entry)
		p.raw = must(hex.DecodeString(p.entry))
		p.subscribe()
		p.enter()
		return p
	}
	cutover := func(ps ...*occupant) string {
		slices.SortFunc(ps, func(a, b *occupant) int { return bytes.Compare(a.raw, b.raw) })
		st := ps[0].state()
		if st.Active != "" {
			t.Fatal("first admission or removal retained content or receive grace")
		}
		offerRound(t, ps, st, 0)
		round, _ := confirmRound(t, ps, st, nil)
		return round
	}

	a := join(1, "Alice", nil)
	if st := a.state(); len(st.Members) != 0 || len(st.Waiting) != 1 || st.Waiting[0].Admitted || st.Waiting[0].Alias != "" {
		t.Fatal("first member must start reserved")
	}
	solo := cutover(a)
	if info := permit(t, a, solo).Rotation; info.Number != 1 || info.Members != 1 || info.Reason != "initial_connection" {
		t.Fatal("missing first connection details")
	}
	keepSolo := refreshPermits(t, []*occupant{a}, solo, 0)
	defer keepSolo()
	b := join(2, "Bob", a)
	st := a.state()
	if len(st.Members) != 1 || len(st.Waiting) != 1 || st.Waiting[0].Entry != b.entry || st.Active != solo {
		t.Fatal("waiting must preserve the solo round")
	}
	permit(t, a, solo)
	a.post("/room/group/report", roomReport(st, a, b, eligibilityResult(b, 1, "unavailable")), 200)
	if row := b.state().Waiting[0]; row.Status != "checking" || row.Pairs[0].MemberResult != "unavailable" {
		t.Fatal("one-sided unavailable result did not reach the applicant")
	}
	pair := []*occupant{a, b}
	together, _ := commitAddition(t, pair, selectAddition(t, pair, 2), keepSolo)
	if info := permit(t, b, together).Rotation; info.Number != 1 || info.Members != 2 || info.Reason != "members_changed" {
		t.Fatal("new roster should start its own rotation count")
	}
	if len(a.state().Waiting) != 0 {
		t.Fatal("promoted entry still waiting")
	}
	checkReportRows(t, pair, together, []uint64{1, 1}, false)
	// Exchange real endpoint packets through the gateway without SAS.
	// A peer needs a recent echo before it can display even an authentic report.
	raw := must(hex.DecodeString(together))
	a.c.Reject(64, raw, []byte{5})
	a.c.Reject(61, b.raw, []byte{1})
	a.c.Reject(62, b.raw, make([]byte, 33))
	_, probe := a.beginPermit(together, 0)
	for _, bad := range []any{nil, []any{}, map[string]any{}, [][]byte{make([]byte, 33)}, [][]byte{{}}} {
		a.post("/room/group/permit", fieldsMap{"room": "friends", "entry_id": a.entry, "session": a.session,
			"round": together, "audio_boxes": bad, "trust_boxes": probe.TrustBoxes}, 400)
	}
	probe.AudioBoxes = nil
	a.post("/room/group/permit", probe, 400)
	a.post("/room/group/permit", fieldsMap{"room": "friends", "entry_id": a.entry, "session": a.session,
		"round": together, "trust_boxes": probe.TrustBoxes, "audio": fieldsMap{"mic": true}}, 400)
	var size int
	permit(t, b, together)
	permit(t, a, together)
	for code := byte(0); code <= 4; code++ {
		ticket, q := a.beginPermit(together, code)
		packet := (*q.AudioBoxes)[0]
		n := len(must(enc.Marshal(q)))
		if len(packet) != 37 || (size != 0 && size != n) {
			t.Fatal("state-dependent length", code, n)
		}
		size = n
		b.post("/room/group/permit", q, 403)
		var lease mediaLease
		unpackInto(t, a.post("/room/group/permit", q, 200), &lease)
		a.finishPermit(ticket, lease)
		ticket, q = b.beginPermit(together, 0)
		unpackInto(t, b.post("/room/group/permit", q, 200), &lease)
		equal(t, packet, lease.Boxes[0])
		report := b.finishPermit(ticket, lease)[0]
		if code == 0 {
			equal(t, report, []byte{0xf6})
		} else {
			var fields []uint64
			unpackInto(t, report, &fields)
			if len(fields) != 2 || fields[0] != uint64(code) || fields[1] == 0 || fields[1] > 3000 {
				t.Fatal("invalid visible state")
			}
		}
		b.c.Reject(65, raw, ticket, scalar(3000), scalar(1000), must(enc.Marshal(lease.Boxes)), must(enc.Marshal(lease.TrustBoxes)))
	}
	t.Logf("all five audio states used 37-byte packets and %d-byte requests", size)
	chat(t, []*occupant{a, b}, together, 0, []byte("hello"), false)

	// Adding a third member needs only two new pairs. Removing that member
	// again must preserve the original link through both roster changes.
	// Enrollment takes wall time. Renew the callers just as the
	// apps do, through preparation and up to the ordered commit.
	for _, p := range pair {
		permit(t, p, together)
	}
	keepPair := refreshPermits(t, pair, together, 0)
	defer keepPair()
	// As in admitInTurn, allow a normal renewal between setup and the
	// next admission. The extra audio and permit probes consume the burst.
	time.Sleep(time.Second)
	c := join(3, "Carol", a)
	trio := []*occupant{a, b, c}
	three, _ := commitAddition(t, trio, selectAddition(t, trio, 1), keepPair)
	checkReportRows(t, trio, three, []uint64{1, 1, 1}, false)
	c.room("leave", 200)
	a.remove(c)
	b.remove(c)
	restored := cutover(a, b)
	chat(t, []*occupant{a, b}, restored, 1, []byte("after departure"), false)
	b.room("leave", 200)
	a.remove(b)
	a.action("permit", group.Request{Round: restored}, 403)
	a.action("permit", group.Request{Session: a.session, Round: together}, 403)
	if st := a.state(); len(st.Members) != 1 || !st.Members[0].Admitted {
		t.Fatal("surviving admission lost during rebuild")
	}
	if next := cutover(a); next == solo || next == together {
		t.Fatal("departure reused an earlier round")
	}
}

func requireFull(t *testing.T, f *gatewayFixture, admin, victim, extra *occupant, waiting int) {
	t.Helper()
	before := admin.state()
	changed := f.db.Changes().Admissions()
	for _, op := range []string{"preflight", "reserve"} {
		var code string
		unpackInto(t, extra.post("/room/"+op, fieldsMap{"room": "friends", "voice_profile": "chirp-voice-tree-v1"}, 409), &code)
		if code != "ROOM_FULL" {
			t.Fatalf("%s: got %q, want ROOM_FULL", op, code)
		}
	}
	// The tenth place is reusable, both before and after promotion.
	q := fieldsMap{"room": "friends", "voice_profile": group.VoiceProfile}
	victim.post("/room/preflight", q, 200)
	var again string
	unpackInto(t, victim.post("/room/reserve", q, 200), &again)
	if again != victim.entry {
		t.Fatal("retry replaced an existing place")
	}
	for _, viewer := range []*occupant{extra, victim} {
		var lobby httpapi.LobbyState
		check(t, httprequest.Decode(viewer.post("/state", fieldsMap{}, 200), &lobby))
		room := lobby.Rooms[0]
		if room.WaitingCount != waiting || len(room.Members) != store.MaxRoomMembers-waiting || room.HasPlace != (viewer == victim) {
			t.Fatal("incorrect full room counts or personal place")
		}
	}
	select {
	case <-changed:
		t.Fatal("rejection or retry published a membership change")
	default:
	}
	after := admin.state()
	if len(after.Waiting) != len(before.Waiting) || after.Active != before.Active || after.Candidate != before.Candidate ||
		!slices.EqualFunc(before.Members, after.Members, func(a, b store.Place) bool { return a.Entry == b.Entry }) {
		t.Fatal("full room rejection or retry changed the group or requested verification")
	}
}

func TestTenConcurrentReservations(t *testing.T) {
	f := startGateway(t)
	ps := enrollRoom(t, f, 11)
	admin, victim, extra := ps[0], ps[4], ps[10]
	ps = ps[:10]
	var joins sync.WaitGroup
	wire := must(enc.Marshal(fieldsMap{"room": "friends", "voice_profile": "chirp-voice-tree-v1"}))
	entries := make([][]byte, len(ps))
	errs := make([]error, len(ps))
	for i, p := range ps {
		joins.Go(func() {
			if _, errs[i] = p.exchangeHTTP2("/room/preflight", "", wire, 200); errs[i] == nil {
				entries[i], errs[i] = p.exchangeHTTP2("/room/reserve", "", wire, 200)
			}
		})
	}
	joins.Wait()
	for i, p := range ps {
		if errs[i] != nil {
			t.Fatalf("member %d could not reserve: %v", i+1, errs[i])
		}
		unpackInto(t, entries[i], &p.entry)
	}
	for _, p := range ps {
		p.subscribe()
	}
	places, err := f.db.Places(t.Context(), store.DefaultRoomID)
	check(t, err)
	orders := make(map[int64]bool)
	for _, p := range places {
		if p.ReservationOrder <= 0 || orders[p.ReservationOrder] {
			t.Fatal("concurrent reservations must have distinct positions")
		}
		orders[p.ReservationOrder] = true
	}
	requireFull(t, f, admin, victim, extra, 10)
	// No separate route may promote even the first reservation.
	ps[0].room("admit", 404)
	var first *occupant
	earliest := places[0]
	for _, p := range places[1:] {
		if p.ReservationOrder < earliest.ReservationOrder {
			earliest = p
		}
	}
	for _, p := range ps {
		st := p.state()
		if len(st.Members) != 0 || st.Active != "" || len(st.Waiting) != 1 || st.Waiting[0].Entry != p.entry ||
			st.Waiting[0].Admitted || st.Waiting[0].Alias != "" {
			t.Fatal("unexpected private reservation view")
		}
		if p.entry == earliest.Entry {
			if st.CandidateKind != "first" || !slices.Equal(st.Target, []string{p.entry}) {
				t.Fatal("wrong first target")
			}
			first = p
		} else if st.Candidate != "" {
			t.Fatal("more than one first candidate")
		}
		p.action("permit", group.Request{Round: st.Candidate}, 403)
	}
	if first == nil {
		t.Fatal("missing earliest reservation")
	}
	first.raw = must(hex.DecodeString(first.entry))
	first.enter()
	round, _ := establish(t, []*occupant{first}, "", 0)
	if st := first.state(); st.Active != round || len(st.Members) != 1 || len(st.Waiting) != 9 {
		t.Fatal("wrong first promotion")
	}
	requireFull(t, f, first, victim, extra, 9)
	t.Log("10 concurrent reservations; 11th preflight and reservation returned ROOM_FULL")
}

func TestTenMemberRoomSimulation(t *testing.T) {
	var block atomic.Bool
	sent, release := make(chan struct{}), make(chan struct{})
	unblock := sync.OnceFunc(func() { close(release) })
	defer unblock()
	f := startGatewayWith(t, func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method == "GET" && strings.HasPrefix(r.URL.Path, "/v6/transfers/") && block.CompareAndSwap(true, false) {
				w = &segmentGate{ResponseWriter: w, sent: sent, release: release}
			}
			next.ServeHTTP(w, r)
		})
	})
	ps := enrollRoom(t, f, 11)
	admin, victim, extra := ps[0], ps[4], ps[10]
	ps = ps[:10]
	for i, p := range ps {
		for _, z := range ps[i+1:] {
			sas(t, p, z)
		}
	}
	t.Log("45 pairs completed mutual PQ-SAS with pinned device certificates")
	var round string
	var last []byte
	var switched time.Time
	for i := range 3 {
		var r string
		var v []byte
		if i == 0 {
			r, v = admitInTurn(t, ps)
		} else {
			r, v = establish(t, ps, round, 0)
		}
		info := permit(t, ps[0], r).Rotation
		if info.Number != i+1 || info.Members != len(ps) || info.Candidate != "" || info.NextInMS <= 0 ||
			(i > 0 && info.Reason != "scheduled_rotation") {
			t.Fatal("wrong rotation details after cutover")
		}
		if bytes.Equal(last, v) {
			t.Fatal("reused confirmation")
		}
		if i != 0 {
			elapsed := time.Since(switched)
			if elapsed < 59*time.Second || elapsed > 64*time.Second {
				t.Fatalf("rotation took %v", elapsed)
			}
		}
		round, last, switched = r, v, time.Now()
		// Each of the 90 directions must deliver the verified sender's row
		// after the new round has exchanged its own fresh echoes.
		refreshReportRows(t, ps, round, slices.Repeat([]uint64{1}, len(ps)))
		for _, member := range ps[0].state().Members {
			if !member.Admitted {
				t.Fatal("verified reservation was not promoted")
			}
		}
		chat(t, ps, round, 0, []byte("first direction"), false)
		chat(t, ps, round, 9, []byte("return direction"), false)
		t.Logf("OpenMLS 0x0022 round %d active; one frame opened by all nine peers, bilateral live text and 1s/3s permits", i+1)
	}
	// Check the same lobby tunnel and the admitted cap after two rotations.
	requireFull(t, f, admin, victim, extra, 0)
	t.Log("11th member still connected in the lobby; full admitted room returned ROOM_FULL")
	exerciseFile(t, f, ps, admin, victim, round, func() { block.Store(true) }, sent, unblock)
}

type ticket struct {
	Transfer string `cbor:"transfer_id"`
	Token    string `cbor:"token"`
	Expires  int64  `cbor:"expires_at"`
}

// AttachmentDescriptor.encode uses a positional CBOR array. A nil thumbnail
// encodes as null. Only the transfer API converts the digest to hex text.
type fileDescriptor struct {
	_                      struct{} `cbor:",toarray"`
	Version                uint64
	SID, Session           []byte
	Room, Sender           string
	Roster                 []byte
	ID, Name, MIME         string
	Size                   uint64
	Digest, Key, Thumbnail []byte
}

func fileRoster(members []store.Place) []byte {
	// RoomAudience preserves the active snapshot order, including the sender.
	rows := make([][3][]byte, len(members))
	for i, m := range members {
		rows[i] = [3][]byte{must(hex.DecodeString(m.Entry)), must(hex.DecodeString(m.Account)), m.Device}
	}
	return identity.Hash(must(enc.Marshal(rows)))
}

func (d fileDescriptor) aad(index int) []byte {
	return pack(d.Version, d.SID, d.Session, d.Room, d.Sender, d.Roster, d.ID, d.Size, index)
}

func fileNonce(index int) []byte {
	return binary.BigEndian.AppendUint64(make([]byte, 4), uint64(index))
}

func receivedDescriptor(t *testing.T, wire, sid []byte, view group.State, sender string) fileDescriptor {
	t.Helper()
	var d fileDescriptor
	check(t, httprequest.Decode(wire, &d))
	if d.Version != 6 || d.Room != "friends" || d.Sender != sender || !store.ValidAttachmentID(d.ID) ||
		len(d.Key) != 32 || len(d.Digest) != 48 || len(d.Thumbnail) > 6<<10 {
		t.Fatal("invalid attachment descriptor")
	}
	equal(t, d.SID, sid)
	equal(t, d.Session, view.Session)
	equal(t, d.Roster, fileRoster(view.Members))
	return d
}

func TestAppleAttachmentVector(t *testing.T) {
	var fixture [3][]byte
	check(t, httprequest.Decode(must(os.ReadFile("testdata/attachment.cbor")), &fixture))
	hexID := func(n byte) string { return hex.EncodeToString(seed(n)) }
	view := group.State{Session: seed(2), Members: []store.Place{
		{Entry: hexID(3), Account: hexID(4), Device: seed(5)},
		{Entry: hexID(6), Account: hexID(7), Device: seed(8)},
	}}
	d := receivedDescriptor(t, fixture[0], seed(1), view, hexID(3))
	if d.Name != "像素.png" || d.MIME != "image/png" || len(d.Thumbnail) == 0 {
		t.Fatal("wrong Apple fixture metadata")
	}
	equal(t, d.Digest, identity.Hash(fixture[1]))
	gcm := must(cipher.NewGCM(must(aes.NewCipher(d.Key))))
	plain, err := gcm.Open(nil, fileNonce(0), fixture[1], d.aad(0))
	check(t, err)
	if uint64(len(plain)) != d.Size {
		t.Fatal("wrong Apple fixture plaintext size")
	}

	// Reproduce the two-record file. Its digest also checks the nonzero
	// counter and final short record against Apple's encryption.
	d = receivedDescriptor(t, fixture[2], seed(1), view, hexID(3))
	if d.Thumbnail != nil || d.Size != (256<<10)+1 {
		t.Fatal("wrong two-record fixture metadata")
	}
	gcm = must(cipher.NewGCM(must(aes.NewCipher(d.Key))))
	body := gcm.Seal(nil, fileNonce(0), bytes.Repeat([]byte{0x5a}, 256<<10), d.aad(0))
	body = gcm.Seal(body, fileNonce(1), []byte{0x5a}, d.aad(1))
	equal(t, identity.Hash(body), d.Digest)
}

func chunkRequest(t *testing.T, f *gatewayFixture) func(ticket, int, string, string, io.Reader, int) *http.Response {
	return func(a ticket, idx int, method, rng string, body io.Reader, want int) *http.Response {
		t.Helper()
		req := must(http.NewRequestWithContext(t.Context(), method, fmt.Sprintf("%s/v6/transfers/%s/chunks/%d", f.server.URL, a.Transfer, idx), body))
		req.Header.Set("Authorization", "Bearer "+a.Token)
		if method == "PUT" {
			req.Header.Set("Content-Type", "application/octet-stream")
		}
		if rng != "" {
			req.Header.Set("Range", rng)
		}
		resp := must(f.server.Client().Do(req))
		if resp.StatusCode != want {
			resp.Body.Close()
			t.Fatalf("outer %s chunk %d returned %d, want %d", method, idx, resp.StatusCode, want)
		}
		return resp
	}
}

func TestFileAnnouncementExpiry(t *testing.T) {
	ps := enrollRoom(t, startGateway(t), 2)
	round, _ := admitInTurn(t, ps)
	p := ps[0]
	body := []byte("synthetic file descriptor")
	// Establish that the same bytes are accepted while the grant is live.
	p.c.OK(58, body)
	time.Sleep(time.Until(p.permitUntil.Add(100 * time.Millisecond)))
	p.c.Reject(58, body)
	p.c.Reject(64, must(hex.DecodeString(round)), []byte{0})
}

func exerciseFile(t *testing.T, f *gatewayFixture, ps []*occupant, admin, victim *occupant, round string, arm func(), sent <-chan struct{}, unblock func()) {
	t.Helper()
	sender := ps[0]
	if sender == victim {
		sender = ps[1]
	}
	const plainSize = 100 << 20
	const part = 256 << 10
	const chunk = 1 << 20
	const fileID = "102132435465768798a9bacbdcedfe0f"
	preparing := time.Now()
	original := sender.permitUntil
	// The desktop renews independently while encrypting and hashing. An
	// expired grant retires the round, so never wait for a missed deadline.
	stop := refreshPermits(t, ps, round, 0)
	defer stop()
	view := sender.state()
	d := fileDescriptor{
		Version: 6, SID: f.instance.Site.SID[:], Session: view.Session, Room: "friends",
		Sender: sender.entry, Roster: fileRoster(view.Members), ID: fileID, Name: "room-fixture.bin",
		MIME: "application/octet-stream", Size: plainSize, Key: make([]byte, 32),
	}
	rand.Read(d.Key)
	gcm := must(cipher.NewGCM(must(aes.NewCipher(d.Key))))
	data := make([]byte, 0, plainSize+(plainSize/part)*gcm.Overhead())
	plain := make([]byte, part)
	ph := sha512.New384()
	for i := range plainSize / part {
		rand.Read(plain)
		ph.Write(plain)
		data = gcm.Seal(data, fileNonce(i), plain, d.aad(i))
	}
	d.Digest = identity.Hash(data)
	base := func(p *occupant) fieldsMap { return fieldsMap{"room": "friends", "entry_id": p.entry, "id": fileID} }
	path := func(p *occupant, op string, q fieldsMap) []byte { return p.post("/files/"+op, q, 200) }
	get := func(p *occupant, method string, index int, rng string) ticket {
		q := base(p)
		q["method"] = method
		if index != 0 {
			q["index"] = index
		}
		if rng != "" {
			q["range"] = rng
		}
		var a ticket
		unpackInto(t, path(p, "ticket", q), &a)
		return a
	}
	reserve := base(sender)
	reserve["round"] = round
	reserve["size"] = len(data)
	reserve["sha384"] = hex.EncodeToString(d.Digest)
	var first ticket
	unpackInto(t, path(sender, "reserve", reserve), &first)
	if len(first.Transfer) != 64 || first.Transfer == sender.entry || first.Expires-time.Now().Unix() > 900 || first.Expires-time.Now().Unix() < 898 {
		t.Fatal("unexpected opaque transfer scope")
	}
	request := chunkRequest(t, f)
	request(first, 1, "PUT", "", nil, 404).Body.Close()
	request(first, 0, "GET", "", nil, 404).Body.Close()
	request(first, 0, "PUT", "bytes=0-65535", nil, 404).Body.Close()
	t.Logf("file preparation %s, initial send permit remaining %s", time.Since(preparing), time.Until(original))
	// Bind the descriptor to each recipient's view at announcement time.
	// The later kick changes the roster but not this immutable file's AAD.
	files := make(map[*occupant]fileDescriptor)
	for p, wire := range chat(t, ps, round, slices.Index(ps, sender), must(enc.Marshal(d)), true) {
		files[p] = receivedDescriptor(t, wire, f.instance.Site.SID[:], p.state(), sender.entry)
	}
	stop()
	hashes := make([]string, 0, 101)
	for off := 0; off < len(data); off += chunk {
		i := off / chunk
		block := data[off:min(len(data), off+chunk)]
		a := first
		if i != 0 {
			a = get(sender, "PUT", i, "")
		}
		request(a, i, "PUT", "", bytes.NewReader(block), 204).Body.Close()
		if i == 0 {
			request(a, i, "PUT", "", bytes.NewReader(block), 404).Body.Close()
		}
		hashes = append(hashes, hex.EncodeToString(identity.Hash(block)))
	}
	path(sender, "complete", base(sender))
	var meta struct {
		Digests []string `cbor:"chunk_sha384"`
	}
	unpackInto(t, path(victim, "state", base(victim)), &meta)
	if !slices.Equal(meta.Digests, hashes) {
		t.Fatal("chunk SHA-384 list differs")
	}
	arm()
	live := request(get(victim, "GET", 0, ""), 0, "GET", "", nil, 200)
	select {
	case <-sent:
	case <-time.After(5 * time.Second):
		t.Fatal("no in-flight segment")
	}
	oldGrant := get(victim, "GET", 1, "")
	admin.admin("/admin/room/kick", fieldsMap{"room": "friends", "entry_id": victim.entry})
	sender.action("permit", group.Request{Round: round}, 403)
	if st := sender.state(); st.Active != "" {
		t.Fatal("old media survived removal")
	}
	victim.action("permit", group.Request{Round: round}, 403)
	admin.admin("/admin/ban-device", fieldsMap{"account": victim.d.account, "device": victim.d.id})
	unblock()
	got, err := io.ReadAll(live.Body)
	live.Body.Close()
	if err == nil || len(got) != 64<<10 {
		t.Fatalf("revoked transfer delivered %d bytes, truncated=%v", len(got), err != nil)
	}
	request(oldGrant, 1, "GET", "", nil, 404).Body.Close()
	t.Log("Fifth registration kicked and device banned; old-round permit denied with zero grace; in-flight response stopped after 65536 bytes")
	remaining := slices.DeleteFunc(slices.Clone(ps), func(p *occupant) bool { return p == victim })
	for _, p := range remaining {
		p.remove(victim)
	}
	recovered, _ := establish(t, remaining, "", 0)
	chat(t, remaining, recovered, 0, []byte("after removal"), false)
	acknowledged := 0
	for _, p := range remaining {
		if p == sender {
			continue
		}
		file := files[p]
		receiver := must(cipher.NewGCM(must(aes.NewCipher(file.Key))))
		whole, plaintext := sha512.New384(), sha512.New384()
		buf := make([]byte, 0, chunk+part+16)
		seq := 0
		for idx := range hashes {
			var block []byte
			getRange := func(rng string, want int) []byte {
				resp := request(get(p, "GET", idx, rng), idx, "GET", rng, nil, want)
				defer resp.Body.Close()
				if want == 206 && resp.Header.Get("Content-Range") == "" {
					t.Fatal("missing Content-Range")
				}
				return must(io.ReadAll(resp.Body))
			}
			if idx == 0 {
				block = append(getRange("bytes=0-65535", 206), getRange("bytes=65536-", 206)...)
			} else {
				block = getRange("", 200)
			}
			if hex.EncodeToString(identity.Hash(block)) != hashes[idx] {
				t.Fatal("network chunk integrity")
			}
			whole.Write(block)
			buf = append(buf, block...)
			for len(buf) >= part+16 {
				decrypted, err := receiver.Open(plain[:0], fileNonce(seq), buf[:part+16], file.aad(seq))
				check(t, err)
				plaintext.Write(decrypted)
				buf = buf[part+16:]
				seq++
			}
			buf = append(make([]byte, 0, chunk+part+16), buf...)
		}
		if len(buf) != 0 || uint64(seq*part) != file.Size || !bytes.Equal(whole.Sum(nil), file.Digest) || !bytes.Equal(plaintext.Sum(nil), ph.Sum(nil)) {
			t.Fatal("incomplete local copy")
		}
		// Apple posts an unsigned status update on the authenticated tunnel.
		q := fieldsMap{"room": file.Room, "entry_id": p.entry, "id": file.ID}
		if acknowledged == 0 {
			q["sha384"] = hex.EncodeToString(corrupt(file.Digest))
			p.post("/files/received", q, 400)
		}
		q["sha384"] = hex.EncodeToString(file.Digest)
		var report store.Attachment
		unpackInto(t, path(p, "received", q), &report)
		acknowledged++
		want := store.AttachmentCompleted
		if acknowledged == len(remaining)-1 {
			want = store.AttachmentDelivered
		}
		if report.ID != file.ID || report.RoomID != file.Room || report.Digest != q["sha384"] ||
			report.Size != int64(len(data)) || report.State != want {
			t.Fatal("unexpected attachment receipt response")
		}
	}
	if _, err := os.Stat(filepath.Join(filepath.Dir(f.db.Path()), "attachments", fileID)); !os.IsNotExist(err) {
		t.Fatalf("server copy remains: %v", err)
	}
	t.Logf("100 MiB plaintext; %d SHA-384 ciphertext chunks; 8 recipients resumed with Range, authenticated all 400 GCM records and acknowledged; server copy removed", len(hashes))
}

// A lost events stream and a lost heartbeat are independent failure modes.
// Both invalidate the old round before the survivors can rebuild.
func TestThreeMemberDeparture(t *testing.T) {
	requireNative(t) // Mark the whole test skipped before starting either subtest.
	for _, mode := range []string{"stream", "heartbeat"} {
		t.Run(mode, func(t *testing.T) {
			ps := enrollRoom(t, startGateway(t), 3)
			for i, p := range ps {
				for _, z := range ps[i+1:] {
					sas(t, p, z)
				}
			}
			old, key := admitInTurn(t, ps)
			checkDeparture(t, ps, mode, old, key)
		})
	}
}

func checkDeparture(t *testing.T, ps []*occupant, mode, old string, key []byte) {
	t.Helper()
	chat(t, ps, old, 0, []byte("before"), false)
	leaving := ps[2]
	// Keep both survivors' grants live until removal. Otherwise the
	// six-second heartbeat timeout alone outlasts the three-second grants
	// and an already expired receiver would reject the late frame too.
	renew := func() time.Time {
		start := time.Now()
		a, b := permit(t, ps[0], old), permit(t, ps[1], old)
		return start.Add(time.Duration(min(a.TTL, b.TTL)) * time.Millisecond)
	}
	expiry := renew()
	if mode == "heartbeat" {
		leaving.stopHeartbeat()
		leaving.room("heartbeat", 200)
		last := time.Now()
		for elapsed := time.Second; elapsed < store.RoomTimeout; elapsed += time.Second {
			time.Sleep(time.Until(last.Add(elapsed)))
			expiry = renew()
		}
	}
	late := ps[0].c.OK(101, ps[0].raw, []byte{248, 1, 2})
	if mode == "stream" {
		leaving.stop()
	}
	deadline := time.Now().Add(store.RoomTimeout + 2*time.Second)
	for {
		st := ps[0].state()
		if st.Active == "" {
			if len(st.Members) != 2 || st.CandidateKind != "rebuild" || len(st.Target) != 2 {
				t.Fatalf("retired round published with %d members, candidate=%t", len(st.Members), st.Candidate != "")
			}
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("departed member still active")
		}
		time.Sleep(20 * time.Millisecond)
	}
	ps = ps[:2]
	for _, p := range ps {
		p.action("permit", group.Request{Round: old}, 403)
		p.remove(leaving)
		if _, ok := p.c.Call(101, p.raw, []byte{248}); ok {
			t.Fatal("removed round still sends voice")
		}
	}
	ps[1].c.Reject(102, ps[0].raw, late)
	if !time.Now().Before(expiry) {
		t.Fatal("could not distinguish removal from natural permit expiry")
	}
	fresh, next := establish(t, ps, "", 0)
	ps[1].c.Reject(102, ps[0].raw, late)
	if fresh == old || bytes.Equal(key, next) {
		t.Fatal("old round reused")
	}
	chat(t, ps, fresh, 0, []byte("after"), false)
	chat(t, ps, fresh, 1, []byte("reply"), false)
}
