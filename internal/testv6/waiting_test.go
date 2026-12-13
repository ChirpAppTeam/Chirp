package testv6

import (
	"bytes"
	"encoding/hex"
	"fmt"
	"net/http"
	"slices"
	"strings"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func trustResult(peer *occupant, seq uint64, value string) group.ReportResult {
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
	report := roomReport(a.state(), a, d, trustResult(d, 1, "missing"))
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

// Supply a starting roster for tests that isolate rebuild and waiting behavior.
// Only test fixtures call AdmitRound outside the normal confirmation path.
func seedFormalRoster(t *testing.T, f *gatewayFixture, ps []*occupant) {
	t.Helper()
	for _, p := range ps {
		q := fieldsMap{"room": "friends", "voice_profile": group.VoiceProfile}
		unpackInto(t, p.post("/room/reserve", q, 200), &p.entry)
		p.raw = must(hex.DecodeString(p.entry))
		roster, err := f.db.Places(t.Context(), store.DefaultRoomID)
		check(t, err)
		check(t, f.db.AdmitRound(t.Context(), store.DefaultRoomID, roster, time.Now().Add(time.Minute)))
	}
	slices.SortFunc(ps, func(a, b *occupant) int { return bytes.Compare(a.raw, b.raw) })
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
		st.CandidateKind == "" && st.Creator == "" && st.Base == "" && !st.VerifyReady && len(st.Target) == 0 &&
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

// Keep the same unverified request through two ordinary 60 s rotations.
// ABC join normally. Only the media hop is local to the test driver.
func TestWaitingAcrossScheduledRotations(t *testing.T) {
	f := startGateway(t)
	ps := enrollRoom(t, f, 5)
	admin, abc, d, e := ps[0], ps[:3], ps[3], ps[4]
	for _, p := range abc {
		p.audio = 4 // All three are sending and listening throughout.
	}
	prepareWaitingVoice(t, abc)
	round := joinVerifiedCallers(t, abc)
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
	report := roomReport(initial, a, d, trustResult(d, 1, "missing"))
	a.post("/room/group/report", report, 200)
	original := d.state().Waiting[0]
	if original.Status != "verification" {
		t.Fatal("missing pair did not enter verification")
	}
	for n := 1; n <= 2; n++ {
		subscribeWaiting(t, e, "")
		id := fmt.Sprintf("%032x", n)
		chat(t, abc, round, n, []byte("while waiting"), false)
		_, _, finish := startFile(t, f, abc, a, round, id)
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
		round, _ = confirmRound(t, abc, st, func() {
			stop()
			voice.switching.Add(1)
		})
		voice.switching.Add(1)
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
		t.Fatal("new request inherited the old verification")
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
			report := roomReport(st, abc[0], d, trustResult(d, 1, "missing"))
			abc[0].post("/room/group/report", report, 200)
			checkDeparture(t, abc, mode, old, st.Hash)
			now := d.state()
			if !bytes.Equal(now.Session, st.Session) || now.Revision != st.Revision+1 || len(now.Members) != 2 ||
				now.Active != "" || len(now.Waiting) != 1 || now.Waiting[0].Status != "checking" || len(now.Waiting[0].Pairs) != 2 {
				t.Fatal("waiting request did not follow the surviving formal roster")
			}
			abc[0].post("/room/group/report", report, 409)
			abc[0].post("/room/group/report", roomReport(now, abc[0], d, trustResult(d, 1, "missing")), 200)
			if d.state().Waiting[0].Status != "verification" {
				t.Fatal("revised roster cannot resume verification")
			}
		})
	}
}

// Start from an already formal roster, as after loss of a coordinator's
// in-memory round. Only the fixture writes admissions. The rebuild, rotation,
// content, revocation and subsequent rebuild go through the real gateway.
func TestFormalRotationWithWaitingEntries(t *testing.T) {
	f := startGateway(t)
	ps := enrollRoom(t, f, 5)
	admin, victim, d, e := ps[0], ps[2], ps[3], ps[4]
	abc := ps[:3]
	for i, p := range abc {
		for _, peer := range abc[i+1:] {
			sas(t, p, peer)
		}
	}
	seedFormalRoster(t, f, abc)
	// Observe the actual stream before the native test driver filters
	// snapshots. Keep only the relative order, never a packet or identity.
	order := make(chan string, 8)
	record := func(kind string) {
		select {
		case order <- kind:
		default:
			t.Error("unexpected extra ordered events")
		}
	}
	var last string
	observe := func(ev group.Event) {
		switch {
		case ev.Kind == "switch":
			last = ev.Round
			record("commit")
		case ev.Kind == "chat":
			if ev.Round != last {
				record("wrong round")
			} else {
				record("chat")
			}
		}
	}
	for i, p := range abc {
		if i == 1 {
			p.subscribeObserving(observe)
		} else {
			p.subscribe()
		}
		p.enter()
	}
	a := abc[0]
	old, _ := establish(t, abc, "", 3)
	before := a.state()
	stop := refreshPermits(t, abc, old, 50)
	defer stop()
	d.reserveAndSubscribe()
	e.reserveAndSubscribe()
	const path = "/room/group/report"
	// Synthetic reports exercise coordination only. Neither applicant
	// receives a native channel, a permit, or the other's details.
	d.post(path, roomReport(before, d, d,
		trustResult(abc[0], 1, "unavailable"),
		trustResult(abc[1], 1, "trusted"),
		trustResult(abc[2], 1, "trusted"),
	), 200)
	for _, p := range abc[1:] {
		p.post(path, roomReport(before, p, d, trustResult(d, 2, "missing")), 200)
		p.post(path, roomReport(before, p, d, trustResult(d, 1, "trusted")), 200)
	}
	row := d.state().Waiting[0]
	if row.Status != "verification" || len(row.Pairs) != 3 || row.Pairs[0].MemberResult != "" ||
		row.Pairs[1].MemberResult != "missing" || row.Pairs[2].MemberResult != "missing" {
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
		p.post(path, roomReport(before, p, e, trustResult(e, 1, "trusted")), 200)
		results = append(results, trustResult(p, 1, "trusted"))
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
			view.Active != "" || view.Hash != nil || view.Candidate != "" || view.Base != "" || view.Target != nil {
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
