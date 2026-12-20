package testv6

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"net/http"
	"slices"
	"strings"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func eligibilityResult(peer *occupant, seq uint64, value string) group.ReportResult {
	return group.ReportResult{Peer: peer.entry, Device: peer.d.id, Seq: seq, Result: value}
}

func roomReport(st group.State, from, waiting *occupant, results ...group.ReportResult) group.Report {
	return group.Report{
		Room: "friends", Entry: from.entry, RequestID: waiting.entry,
		Session: st.Session, Revision: st.Revision, Results: results,
	}
}

func TestWaitingHeartbeatExpiry(t *testing.T) {
	ps := enrollRoom(t, startGateway(t), 2)
	a, d := ps[0], ps[1]
	a.reserveAndSubscribe()
	round, _ := establish(t, ps[:1], "", 0)
	q := fieldsMap{"room": "friends", "voice_profile": group.VoiceProfile}
	unpackInto(t, d.post("/room/reserve", q, 200), &d.entry)
	report := roomReport(a.state(), a, d, eligibilityResult(d, 1, "unavailable"))
	a.post("/room/group/report", report, 200)
	d.room("heartbeat", 200)
	// No stream and no further heartbeat. The real SQL clock, independent
	// of the much longer progress timer, must still reclaim this place.
	for elapsed := time.Duration(0); elapsed <= store.RoomTimeout; elapsed += time.Second {
		time.Sleep(time.Second)
		permit(t, a, round)
	}
	d.room("heartbeat", 403)
	if len(a.state().Waiting) != 0 {
		t.Fatal("heartbeat expiry retained the request")
	}
	old := d.entry
	unpackInto(t, d.post("/room/reserve", q, 200), &d.entry)
	a.post("/room/group/report", report, 403)
	if row := d.state().Waiting[0]; row.Entry == old || row.Status != "checking" || row.Pairs[0].MemberResult != "" {
		t.Fatal("reapplication inherited an expired result")
	}
	permit(t, a, round)
}

// A database-only roster does not give a new core the committed history
// required for a rebuild. Only this negative fixture bypasses confirmation.
func TestRebuildRequiresPriorRoster(t *testing.T) {
	f := startGateway(t)
	ps := enrollRoom(t, f, 3)
	for _, p := range ps {
		q := fieldsMap{"room": "friends", "voice_profile": group.VoiceProfile}
		unpackInto(t, p.post("/room/reserve", q, 200), &p.entry)
		p.raw = must(hex.DecodeString(p.entry))
		roster, err := f.db.Places(t.Context(), store.DefaultRoomID)
		check(t, err)
		check(t, f.db.AdmitRound(t.Context(), store.DefaultRoomID, roster, time.Now().Add(time.Minute)))
	}
	slices.SortFunc(ps, func(a, b *occupant) int { return bytes.Compare(a.raw, b.raw) })
	for _, p := range ps {
		p.subscribe()
		p.enter()
	}
	st := ps[0].state()
	if st.Active != "" || st.CandidateKind != "rebuild" || len(st.Target) != len(ps) {
		t.Fatal("expected a recovery candidate without an active round")
	}
	roster := make([][][]byte, len(ps))
	for i, p := range ps {
		roster[i] = [][]byte{p.raw, p.d.account, p.d.id, identity.Hash(p.d.chain[0])}
	}
	target := pack("rebuild", nil, st.Revision)
	for _, p := range ps {
		p.authorize(ps)
		p.c.Reject(63, must(hex.DecodeString(st.Candidate)), must(enc.Marshal(roster)), target)
		p.action("permit", group.Request{Round: st.Candidate}, 403)
	}
}

func joinVerifiedCallers(t *testing.T, ps []*occupant) string {
	t.Helper()
	for i, p := range ps {
		for _, peer := range ps[i+1:] {
			sas(t, p, peer)
		}
	}
	round, _ := admitInTurn(t, ps)
	return round
}

// A waiting client subscribes without entering a native room. Check every
// snapshot before the normal test driver discards display-only updates.
func subscribeWaiting(t *testing.T, p *occupant, password string) {
	t.Helper()
	q := fieldsMap{"room": "friends", "voice_profile": group.VoiceProfile}
	if password != "" {
		q["password"] = password
	}
	unpackInto(t, p.post("/room/reserve", q, 200), &p.entry)
	entry := p.entry
	p.subscribeObserving(func(ev group.Event) {
		if ev.Kind != "state" || !privateWaitingView(ev.State, entry) {
			t.Error("unexpected traffic on waiting stream")
		}
	})
}

func privateWaitingView(st *group.State, entry string) bool {
	if st == nil || len(st.Waiting) != 1 || len(st.Members) != 3 {
		return false
	}
	w := st.Waiting[0]
	return w.Entry == entry && !w.Admitted && w.Alias == "" &&
		st.Active == "" && st.Hash == nil && st.Candidate == "" &&
		st.CandidateKind == "" && st.Creator == "" && st.Base == "" && !st.VerifyReady && len(st.Target) == 0 && st.RotateChallenges == nil &&
		slices.EqualFunc(st.Members, w.Pairs, func(m store.Place, pair group.PairView) bool {
			return m.Admitted && m.Alias == "" && pair.Peer == m.Entry
		})
}

func requireWaitingOnly(t *testing.T, p *occupant, round, file string) {
	t.Helper()
	st := p.state()
	if !privateWaitingView(&st, p.entry) {
		t.Fatal("waiting query exposed another request, alias or round")
	}
	// Even supplying the right round and file ID cannot grant access.
	p.action("permit", group.Request{Round: round}, 403)
	p.action("chat", group.Request{Round: round}, 403)
	p.post("/files/catalog", fieldsMap{"room": "friends", "entry_id": p.entry}, 403)
	p.post("/files/state", fileFields(p, file), 404)
	fileTicket(t, p, file, "GET", 0, 404)
	req, err := http.NewRequestWithContext(t.Context(), "POST", "https://fixture.test:443/room/signal", bytes.NewReader(make([]byte, 4)))
	check(t, err)
	req.Header.Set("Content-Type", "application/vnd.chirp.signal")
	req.Header.Set("Chirp-Room", "friends")
	req.Header.Set("Chirp-Entry", p.entry)
	resp, err := p.client.RoundTrip(req)
	check(t, err)
	resp.Body.Close()
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("waiting signal returned %d", resp.StatusCode)
	}
	select {
	case <-p.events:
		t.Fatal("waiting stream closed or received room traffic")
	default:
	}
}

func requireReleased(t *testing.T, p *occupant) {
	t.Helper()
	select {
	case _, open := <-p.events:
		if open {
			t.Fatal("room content delivered to waiting stream")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("released stream stayed open")
	}
	p.stop()
	p.room("heartbeat", 403)
}

type trustView struct {
	_        struct{} `cbor:",toarray"`
	Revision uint64
	Hash     []byte
	Rows     [][4]any
}

func (p *occupant) trustView(raw []byte, count int) trustView {
	var view trustView
	check(p.t, httprequest.Decode(p.c.OK(73, raw), &view))
	if len(view.Rows) != count || len(view.Hash) != 48 || view.Revision == 0 {
		p.t.Fatal("incomplete native report view")
	}
	return view
}

// Compare every endpoint's authenticated view. Do not derive progress from
// the presence, size or sequence of an opaque envelope at the gateway.
func checkReportRows(t *testing.T, ps []*occupant, round string, revisions []uint64) {
	t.Helper()
	for i, p := range ps {
		view := p.trustView(must(hex.DecodeString(round)), len(ps))
		for j, row := range view.Rows {
			if row[0] != revisions[j] {
				t.Fatalf("receiver %d row %d revision %v, want %d", i, j, row[0], revisions[j])
			}
			if row[1] != uint64(ps[j].verifiedMask(ps)) ||
				(p == ps[j] && row[3] != "local") ||
				(p != ps[j] && (row[3] != "fresh" || row[2] == uint64(0))) {
				t.Fatalf("receiver %d row %d status %v, want authenticated current row", i, j, row[3])
			}
		}
	}
}

// A permit sends before it reads. In roster order, A sends its challenge,
// B reads it, B sends the echo on the next pass and A reads it on the third.
// The previous echo may already have been consumed by the regular renewal.
func refreshReportRows(t *testing.T, ps []*occupant, round string, revisions []uint64) {
	t.Helper()
	for range 3 {
		for _, p := range ps {
			permit(t, p, round)
		}
	}
	checkReportRows(t, ps, round, revisions)
}

// Returning to the same two entries after an addition and a removal is a
// different roster revision. The original pair keys can be reused, but the
// old report floor, echo window and mailbox must not be.
func TestReportMembershipBaseline(t *testing.T) {
	f := startGateway(t)
	ps := enrollRoom(t, f, 3)
	ab, c := ps[:2:2], ps[2]
	old, _ := admitInTurn(t, ab)
	site := f.instance.Site
	scope := func(peers []*occupant, round string, revision uint64) {
		t.Helper()
		var roster [][][]byte
		for _, p := range peers {
			roster = append(roster, [][]byte{p.raw, p.d.account, p.d.id, identity.Hash(p.d.chain[0])})
		}
		s := []any{reportProfile, site.SID[:], site.Origin, "friends", peers[0].session}
		want := identity.Hash(pack("roster", s, revision, roster))
		for _, p := range peers {
			var view [3]any
			unpackInto(t, p.c.OK(73, must(hex.DecodeString(round))), &view)
			if view[0] != revision || !bytes.Equal(view[1].([]byte), want) {
				t.Fatal("report belongs to a different roster")
			}
		}
	}
	scope(ab, old, 3)
	sas(t, ab[0], ab[1])
	for _, p := range ab {
		equal(t, p.c.OK(70, must(hex.DecodeString(old)), binary.BigEndian.AppendUint16(nil, p.verifiedMask(ab))), scalar(2))
	}
	refreshReportRows(t, ab, old, []uint64{2, 2})
	// Removing one local confirmation changes just that sender's report.
	// Use normal renewal intervals between the fixture's three-pass probes.
	time.Sleep(time.Second)
	delete(ab[0].verified, string(ab[1].d.id))
	raw := must(hex.DecodeString(old))
	equal(t, ab[0].c.OK(70, raw, binary.BigEndian.AppendUint16(nil, ab[0].verifiedMask(ab))), scalar(3))
	refreshReportRows(t, ab, old, []uint64{3, 2})
	scope(ab, old, 3)
	chat(t, ab, old, 0, []byte("after local removal"), false)
	time.Sleep(time.Second)
	sas(t, ab[0], ab[1])
	equal(t, ab[0].c.OK(70, raw, binary.BigEndian.AppendUint16(nil, ab[0].verifiedMask(ab))), scalar(4))
	refreshReportRows(t, ab, old, []uint64{4, 2})
	scope(ab, old, 3)
	c.reserveAndSubscribe()
	abc := append(ab, c)
	three, _ := eligibleAddition(t, abc, 1)
	scope(abc, three, 4)
	refreshReportRows(t, abc, three, []uint64{1, 1, 1})
	c.room("leave", 200)
	for _, p := range ab {
		p.remove(c)
	}
	restored, _ := establish(t, ab, "", 0)
	scope(ab, restored, 5)
	refreshReportRows(t, ab, restored, []uint64{1, 1})
	for _, p := range ab {
		p.c.Reject(73, must(hex.DecodeString(old)))
		p.c.Reject(73, must(hex.DecodeString(three)))
	}
}

// Keep the same request awaiting authorization through two ordinary 60 s rotations.
// ABC join normally. Only the media hop is local to the test driver.
func TestWaitingAcrossScheduledRotations(t *testing.T) {
	f := startGateway(t)
	ps := enrollRoom(t, f, 5)
	admin, abc, d, e := ps[0], ps[:3], ps[3], ps[4]
	for _, p := range abc {
		p.audio = 4 // All three are sending and listening throughout.
	}
	prepareWaitingVoice(t, abc)
	round, _ := admitInTurn(t, abc)
	revisions := []uint64{1, 1, 1}
	checkReportRows(t, abc, round, revisions)
	// Start on each grant, before any reservation or file work. The last
	// round is shorter but must also renew through password change and leave.
	stop := refreshPermits(t, abc, round, 50)
	defer func() { stop() }()
	a := abc[0]
	initial := a.state()
	voice := startWaitingVoice(t, abc)
	defer voice.stop()
	subscribeWaiting(t, d, "")
	start := time.Now()
	report := roomReport(initial, a, d, eligibilityResult(d, 1, "unavailable"))
	a.post("/room/group/report", report, 200)
	original := d.state().Waiting[0]
	if original.Status != "checking" || original.Pairs[0].MemberResult != "unavailable" {
		t.Fatal("pending refresh did not keep the request in checking")
	}
	for n := 1; n <= 2; n++ {
		subscribeWaiting(t, e, "")
		id := fmt.Sprintf("%032x", n)
		chat(t, abc, round, n, []byte("while waiting"), false)
		_, descriptor, finish := startFile(t, f, abc, a, round, id)
		requireWaitingOnly(t, d, round, id)
		requireWaitingOnly(t, e, round, id)
		if n == 1 {
			e.stop()
			deadline := time.Now().Add(3 * time.Second)
			for len(a.state().Waiting) != 1 && time.Now().Before(deadline) {
				time.Sleep(20 * time.Millisecond)
			}
			requireReleased(t, e)
			chat(t, abc, round, 2, []byte("after waiting stream loss"), false)
			subscribeWaiting(t, e, "")
		}
		deadline := time.Now().Add(55 * time.Second)
		st := a.state()
		for st.Candidate == "" && time.Now().Before(deadline) {
			time.Sleep(500 * time.Millisecond)
			st = a.state()
		}
		if st.CandidateKind != "rotate" || st.Base != round || st.Revision != initial.Revision || len(st.Waiting) != 2 {
			t.Fatal("expected independent scheduled rotation")
		}
		offerRound(t, abc, st, 0)
		if n == 1 {
			e.room("leave", 200)
		} else {
			admin.admin("/admin/room/kick", fieldsMap{"room": "friends", "entry_id": e.entry})
		}
		requireReleased(t, e)
		if now := a.state(); now.Active != round || now.Candidate != st.Candidate ||
			len(now.Waiting) != 1 || now.Waiting[0].Entry != d.entry {
			t.Fatal("ending the other request changed the pending rotation or remaining place")
		}
		chat(t, abc, round, 0, []byte("still preparing"), false)
		// On the first rotation seal near second 49, update the active pair
		// at second 55 and defer the read until verify_ready. On the second
		// one update a different pair after all three VERIFY_READY calls.
		untilSwitch := time.Now().Add(time.Duration(permit(t, a, round).Rotation.NextInMS) * time.Millisecond)
		time.Sleep(time.Until(untilSwitch.Add(-11 * time.Second)))
		digest := buildReady(t, abc, st.Candidate)
		update := func() {
			sas(t, abc[n-1], abc[n])
			for _, j := range []int{n - 1, n} {
				p := abc[j]
				revisions[j]++
				m := binary.BigEndian.AppendUint16(nil, p.verifiedMask(abc))
				equal(t, p.c.OK(70, must(hex.DecodeString(round)), m), scalar(revisions[j]))
			}
			refreshReportRows(t, abc, round, revisions)
		}
		if n == 1 {
			time.Sleep(time.Until(untilSwitch.Add(-5 * time.Second)))
			if a.state().VerifyReady {
				t.Fatal("rotation opened confirmation early")
			}
			update()
		}
		x := newConfirmation(t, abc, st, digest)
		x.readAll()
		if n == 2 {
			update()
		}
		late := a.c.OK(57, []byte("undelivered before rotation"))
		voice.switchRound(x, stop)
		round = st.Candidate
		checkReportRows(t, abc, round, revisions)
		rejectOldContent(abc, a, st.Base, round, late, descriptor)
		minimum := 50
		if n == 2 {
			minimum = 2
		}
		stop = refreshPermits(t, abc, round, minimum)
		for _, p := range abc {
			lease := permit(t, p, round)
			if r := lease.Rotation; r.Number != n+1 || r.Reason != "scheduled_rotation" || r.Members != 3 || len(lease.Boxes) != 2 {
				t.Fatal("waiting changed the rotation series or the permit audience")
			}
		}
		finish() // Both recipients fetch, authenticate and decrypt across the switch.
		requireWaitingOnly(t, d, round, id)
		row := d.state().Waiting[0]
		if row.Entry != original.Entry || row.Status != original.Status || !slices.Equal(row.Pairs, original.Pairs) ||
			row.ExpiresInMS >= original.ExpiresInMS-int64(n)*50_000 {
			t.Fatal("rotation changed the request, its answers or the idle deadline")
		}
		chat(t, abc, round, n, []byte("after rotation"), false)
	}
	// Also start and complete a new file entirely on the third round.
	id := fmt.Sprintf("%032x", 3)
	_, _, finish := startFile(t, f, abc, abc[2], round, id)
	finish()
	requireWaitingOnly(t, d, round, id)
	time.Sleep(3 * time.Second) // Observe progress echoes on the last round too.
	for _, p := range abc {
		permit(t, p, round)
	}
	t.Logf("same request still waiting after two scheduled rotations and %s", time.Since(start))
	admin.admin("/admin/room/password", fieldsMap{"room": "friends", "password": "changed room password"})
	requireReleased(t, d)
	if st := a.state(); len(st.Waiting) != 0 || st.Active != round || st.Revision != initial.Revision {
		t.Fatal("password change disturbed admissions or retained the reservation")
	}
	subscribeWaiting(t, d, "changed room password")
	a.post("/room/group/report", report, 403)
	if row := d.state().Waiting[0]; row.Entry == original.Entry || row.Status != "checking" || row.Pairs[0].MemberResult != "" {
		t.Fatal("new request inherited the old eligibility result")
	}
	d.room("leave", 200)
	requireReleased(t, d)
	chat(t, abc, round, 1, []byte("after release"), false)
	for _, p := range abc {
		permit(t, p, round)
	}
}

// A pending request must not change the normal removal rules for late packets.
func TestFormalDepartureWhileWaiting(t *testing.T) {
	for _, mode := range []string{"stream", "heartbeat"} {
		t.Run(mode, func(t *testing.T) {
			f := startGateway(t)
			ps := enrollRoom(t, f, 4)
			abc, d := ps[:3], ps[3]
			old := joinVerifiedCallers(t, abc)
			d.reserveAndSubscribe()
			st := abc[0].state()
			report := roomReport(st, abc[0], d, eligibilityResult(d, 1, "unavailable"))
			abc[0].post("/room/group/report", report, 200)
			checkDeparture(t, abc, mode, old, st.Hash)
			now := d.state()
			if !bytes.Equal(now.Session, st.Session) || now.Revision != st.Revision+1 || len(now.Members) != 2 ||
				now.Active != "" || len(now.Waiting) != 1 || now.Waiting[0].Status != "checking" || len(now.Waiting[0].Pairs) != 2 {
				t.Fatal("waiting request did not follow the surviving formal roster")
			}
			abc[0].post("/room/group/report", report, 409)
			abc[0].post("/room/group/report", roomReport(now, abc[0], d, eligibilityResult(d, 1, "unavailable")), 200)
			if row := d.state().Waiting[0]; row.Status != "checking" || row.Pairs[0].MemberResult != "unavailable" {
				t.Fatal("revised roster cannot resume eligibility checks")
			}
		})
	}
}

// Observe the middle recipient's real stream from the three-person
// cutover through scheduled rotation, revocation and survivor rebuild.
func TestFormalRotationWithWaitingEntries(t *testing.T) {
	f := startGateway(t)
	ps := enrollRoom(t, f, 5)
	admin, victim, d, e := ps[0], ps[2], ps[3], ps[4]
	abc := ps[:3]
	order := make(chan string, 8)
	record := func(kind string) {
		select {
		case order <- kind:
		default:
			t.Error("unexpected extra ordered events")
		}
	}
	for _, p := range abc {
		var last string
		p.observe = func(ev group.Event) {
			if last == "" && !(ev.Kind == "switch" && len(ev.Target) == 3 && ev.Target[1] == p.entry) {
				return
			}
			switch ev.Kind {
			case "switch":
				last = ev.Round
				record("commit")
			case "chat":
				if ev.Round != last {
					record("wrong round")
				} else {
					record("chat")
				}
			}
		}
	}
	old := joinVerifiedCallers(t, abc)
	a := abc[0]
	before := a.state()
	stop := refreshPermits(t, abc, old, 50)
	defer stop()
	d.reserveAndSubscribe()
	e.reserveAndSubscribe()
	const path = "/room/group/report"
	// Synthetic reports exercise coordination only. Neither applicant
	// receives a native channel, a permit, or the other's details.
	d.post(path, roomReport(before, d, d,
		eligibilityResult(abc[0], 1, "unavailable"),
		eligibilityResult(abc[1], 1, "eligible"),
		eligibilityResult(abc[2], 1, "eligible"),
	), 200)
	for _, p := range abc[1:] {
		p.post(path, roomReport(before, p, d, eligibilityResult(d, 2, "unavailable")), 200)
		p.post(path, roomReport(before, p, d, eligibilityResult(d, 1, "eligible")), 200)
	}
	row := d.state().Waiting[0]
	if row.Status != "checking" || len(row.Pairs) != 3 || row.Pairs[0].MemberResult != "" ||
		row.Pairs[1].MemberResult != "unavailable" || row.Pairs[2].MemberResult != "unavailable" {
		t.Fatal("one silent member masked another pair, or an old report won")
	}
	for i, p := range abc {
		for _, w := range p.state().Waiting {
			if w.Entry == d.entry && (w.Status != row.Status || !slices.Equal(w.Pairs, row.Pairs[i:i+1])) {
				t.Fatal("formal member received another pair's detail")
			}
		}
	}
	var results []group.ReportResult
	for _, p := range abc {
		p.post(path, roomReport(before, p, e, eligibilityResult(e, 1, "eligible")), 200)
		results = append(results, eligibilityResult(p, 1, "eligible"))
	}
	queued := roomReport(before, e, e, results...)
	e.post(path, queued, 200)
	selected := e.state()
	if selected.Waiting[0].Status != "preparing" || selected.CandidateKind != "add" || selected.Base != "" ||
		selected.Active != "" || len(selected.Target) != 4 || !slices.Contains(selected.Target, e.entry) ||
		slices.Contains(selected.Target, d.entry) || d.state().Candidate != "" {
		t.Fatal("the fully reported request must be selected alone")
	}
	chat(t, abc, old, 1, []byte("while two wait"), false)
	const id = "fedcba9876543210fedcba9876543210"
	a.post("/files/reserve", fieldsMap{
		"room": "friends", "entry_id": a.entry, "round": old, "id": id, "size": 64, "sha384": strings.Repeat("cd", 48),
	}, 200)
	var catalog struct {
		Files []store.Attachment `cbor:"files"`
	}
	unpackInto(t, a.post("/files/catalog", fieldsMap{"room": "friends", "entry_id": a.entry}, 200), &catalog)
	if len(catalog.Files) != 1 || catalog.Files[0].Delivery == nil || catalog.Files[0].Delivery.Pending != 2 {
		t.Fatal("attachment must have exactly the two other formal recipients")
	}
	until := time.Now().Add(55 * time.Second)
	st := a.state()
	for st.CandidateKind != "rotate" && time.Now().Before(until) {
		time.Sleep(150 * time.Millisecond)
		st = a.state()
	}
	if st.Revision != before.Revision || st.Active != old || st.CandidateKind != "rotate" || st.Base != old ||
		len(st.Target) != 3 || len(st.Waiting) != 2 {
		t.Fatal("waiting changed the formal roster or delayed rotation")
	}
	offerRound(t, abc, st, 0)
	for _, p := range []*occupant{d, e} {
		view := p.state()
		if len(view.Members) != 3 || len(view.Waiting) != 1 || view.Waiting[0].Entry != p.entry ||
			view.Active != "" || view.Hash != nil || view.Candidate != "" || view.Base != "" || view.Target != nil || view.RotateChallenges != nil {
			t.Fatal("waiting view included unrelated identities or material")
		}
		for _, op := range []string{"offer", "offers", "consent", "consents", "packages", "publish", "welcome", "ready", "readies", "accept"} {
			p.action(op, group.Request{Round: st.Candidate}, 403)
		}
		p.action("pair", group.Request{Session: st.Session, Round: st.Candidate, Peer: a.entry, Flight: 1}, 403)
		a.action("pair", group.Request{Session: st.Session, Round: st.Candidate, Peer: p.entry, Flight: 1}, 403)
		select {
		case <-p.events:
			t.Fatal("waiting stream received room traffic or closed")
		default:
		}
	}
	d.stop()
	until = time.Now().Add(3 * time.Second)
	for len(a.state().Waiting) != 1 && time.Now().Before(until) {
		time.Sleep(10 * time.Millisecond)
	}
	if after := a.state(); after.Candidate != st.Candidate || after.Active != old || len(after.Waiting) != 1 ||
		after.Waiting[0].Entry != e.entry || after.Revision != st.Revision {
		t.Fatal("losing a waiting stream disturbed the rotation")
	}
	chat(t, abc, old, 2, []byte("still on the original round"), false)
	rotated, _ := confirmRound(t, abc, st, stop)
	retry := e.state()
	if retry.Waiting[0].Status != "preparing" || retry.CandidateKind != "add" || retry.Candidate == selected.Candidate ||
		a.state().Base != rotated {
		t.Fatal("rotation did not reschedule the stalled applicant against the new base")
	}
	if info := permit(t, a, rotated).Rotation; info.Number != 2 || info.Members != 3 || info.Reason != "scheduled_rotation" {
		t.Fatal("waiting reset rotation statistics")
	}
	chat(t, abc, rotated, 0, []byte("after rotation"), false)
	// The second endpoint receives chats from the creator during preparation,
	// from the third peer after D leaves, and from the creator after cutover.
	for _, want := range []string{"commit", "chat", "chat", "commit", "chat"} {
		select {
		case got := <-order:
			if got != want {
				t.Fatalf("stream order: got %s, want %s", got, want)
			}
		default:
			t.Fatal("missing ordered event")
		}
	}
	admin.admin("/admin/ban-device", fieldsMap{"account": victim.d.account, "device": victim.d.id})
	survivors := slices.DeleteFunc(slices.Clone(abc), func(p *occupant) bool { return p == victim })
	for _, p := range survivors {
		p.action("permit", group.Request{Round: rotated}, 403)
		p.action("chat", group.Request{Round: rotated}, 403)
		next := p.state()
		if next.Active != "" || next.Hash != nil || next.CandidateKind != "rebuild" ||
			next.Revision != before.Revision+1 || len(next.Target) != 2 || len(next.Waiting) != 1 {
			t.Fatal("revocation did not retire both receive rounds and isolate the rebuild")
		}
		p.remove(victim)
		if _, ok := p.c.Call(101, p.raw, []byte{248}); ok {
			t.Fatal("removed round still sends")
		}
	}
	fresh, _ := establish(t, survivors, "", 0)
	chat(t, survivors, fresh, 0, []byte("survivors only"), false)
	if info := permit(t, survivors[0], fresh).Rotation; info.Number != 1 || info.Members != 2 || info.Reason != "members_changed" {
		t.Fatal("rebuild did not start a new rotation series")
	}
	view := e.state()
	if len(view.Members) != 2 || view.Revision != before.Revision+1 || view.Active != "" || view.Candidate != "" {
		t.Fatal("remaining request did not follow the reduced formal roster")
	}
	e.post(path, queued, 409)
	if row := view.Waiting[0]; row.Status != "checking" || len(row.Pairs) != 2 ||
		row.Pairs[0].MemberResult != "" || row.Pairs[1].WaitingResult != "" {
		t.Fatal("revocation carried reports into the revised roster")
	}
}
