package group

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"slices"
	"testing"
	"testing/synctest"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func reportPlace(n byte, admitted bool) store.Place {
	return store.Place{
		Entry:   hex.EncodeToString(bytes.Repeat([]byte{n}, 32)),
		Account: hex.EncodeToString(bytes.Repeat([]byte{n + 10}, 32)),
		Device:  bytes.Repeat([]byte{n + 20}, 32), Login: string('a' + n), Admitted: admitted,
	}
}

func result(p store.Place, seq uint64, value string) ReportResult {
	return ReportResult{Peer: p.Entry, Device: p.Device, Seq: seq, Result: value}
}

func reportFor(r *room, sender, request store.Place, results ...ReportResult) Report {
	return Report{
		Room: "friends", Entry: sender.Entry, Session: r.session, Revision: r.revision,
		RequestID: request.Entry, Results: results,
	}
}

func TestReportDirectionsAndAtomicUpdates(t *testing.T) {
	a, b, c := reportPlace(1, true), reportPlace(2, true), reportPlace(3, true)
	d, e := reportPlace(4, false), reportPlace(5, false)
	r := rosterRoom(a, b, c, d, e)
	now := time.Now()
	send := func(from store.Place, items ...ReportResult) {
		t.Helper()
		if err := r.report(reportFor(r, from, d, items...), now); err != nil {
			t.Fatal(err)
		}
	}
	view := func(p store.Place, status string, pairs ...PairView) {
		t.Helper()
		w := r.state(p.Entry, now).Waiting[0]
		if w.Entry != d.Entry || w.Status != status || !slices.Equal(w.Pairs, pairs) {
			t.Fatalf("wrong recipient view or status, expected %s with %d pairs", status, len(pairs))
		}
	}
	send(d, result(a, 1, "unavailable"), result(b, 2, "eligible"), result(c, 1, "eligible"))
	view(a, "checking", PairView{Peer: a.Entry, WaitingResult: "unavailable"})
	send(b, result(d, 2, "unavailable"))
	send(c, result(d, 1, "unavailable"))
	want := []PairView{
		{Peer: a.Entry, WaitingResult: "unavailable"},
		{Peer: b.Entry, MemberResult: "unavailable", WaitingResult: "eligible"},
		{Peer: c.Entry, MemberResult: "unavailable", WaitingResult: "eligible"},
	}
	view(d, "checking", want...)
	for i, p := range []store.Place{a, b, c} {
		view(p, "checking", want[i])
		r.streams[p.Entry].changed = false
	}
	r.streams[d.Entry].changed = false
	if r.streams[e.Entry].changed || len(r.state(e.Entry, now).Waiting) != 1 {
		t.Fatal("a second reservation learned about the first")
	}

	// Stale and identical transmissions do not even dirty a snapshot.
	send(b, result(d, 1, "eligible"))
	send(c, result(d, 1, "unavailable"))
	send(d, result(b, 1, "unavailable"), result(c, 3, "eligible"))
	for _, s := range r.streams {
		if s.changed {
			t.Fatal("unchanged projection caused a notification")
		}
	}
	for _, tc := range []struct {
		name string
		q    Report
		err  error
	}{
		{"same sequence conflict", reportFor(r, d, d, result(a, 2, "eligible"), result(b, 2, "unavailable")), store.ErrConflict},
		{"duplicate", reportFor(r, d, d, result(a, 2, "eligible"), result(a, 3, "unavailable")), store.ErrInvalid},
		{"wrong device", reportFor(r, d, d, result(a, 2, "eligible"), ReportResult{Peer: b.Entry, Device: c.Device, Seq: 3, Result: "eligible"}), store.ErrDenied},
		{"another request", reportFor(r, e, d, result(a, 2, "eligible")), store.ErrDenied},
		{"member to member", reportFor(r, a, d, result(b, 1, "eligible")), store.ErrDenied},
		{"waiting to waiting", reportFor(r, d, d, result(e, 1, "eligible")), store.ErrDenied},
		{"unknown value", reportFor(r, b, d, result(d, 3, "unknown")), store.ErrInvalid},
		{"old verified", reportFor(r, b, d, result(d, 3, "trusted")), store.ErrInvalid},
		{"old missing", reportFor(r, b, d, result(d, 3, "missing")), store.ErrInvalid},
		{"invalid after block", reportFor(r, d, d, result(c, 4, "blocked"), result(a, 2, "unknown")), store.ErrInvalid},
		{"zero sequence", reportFor(r, a, d, result(d, 0, "eligible")), store.ErrInvalid},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if err := r.report(tc.q, now); !errors.Is(err, tc.err) {
				t.Fatalf("got %v, want %v", err, tc.err)
			}
			view(d, "checking", want...)
		})
	}

	send(b, result(d, 3, "eligible"))
	view(b, "checking", PairView{Peer: b.Entry, MemberResult: "eligible", WaitingResult: "eligible"})
	send(c, result(d, 2, "eligible"))
	view(a, "checking", want[0])
	send(a, result(d, 1, "eligible"))
	view(a, "checking", PairView{Peer: a.Entry, MemberResult: "eligible", WaitingResult: "unavailable"})
	send(d, result(a, 2, "eligible"))
	view(a, "queued", PairView{Peer: a.Entry, MemberResult: "eligible", WaitingResult: "eligible"})
	send(d, result(c, 4, "unavailable"))
	view(c, "checking", PairView{Peer: c.Entry, MemberResult: "eligible", WaitingResult: "unavailable"})
	send(d, result(c, 5, "eligible"))
	view(c, "queued", PairView{Peer: c.Entry, MemberResult: "eligible", WaitingResult: "eligible"})
	send(d, result(c, 4, "blocked"))
	view(c, "queued", PairView{Peer: c.Entry, MemberResult: "eligible", WaitingResult: "eligible"})
	send(d, result(c, 6, "blocked"))
	if r.eligible(d.Entry) || r.expired(r.waiting, now) == nil || r.expired(r.waiting, now).Entry != d.Entry {
		t.Fatal("fresh block did not release just this request")
	}
}

func TestReportInvalidation(t *testing.T) {
	a, b := reportPlace(1, true), reportPlace(2, true)
	d, e := reportPlace(3, false), reportPlace(4, false)
	r := rosterRoom(a, b, d, e)
	now := time.Now()
	original := reportFor(r, a, d, result(d, 1, "unavailable"))
	if err := r.report(original, now); err != nil {
		t.Fatal(err)
	}
	if err := r.report(reportFor(r, a, e, result(e, 1, "unavailable")), now); err != nil {
		t.Fatal(err)
	}
	d.Device = nonce()
	r.updatePlaces([]store.Place{a, b, d, e})
	if !errors.Is(r.report(original, now), store.ErrDenied) {
		t.Fatal("old device still accepted")
	}
	st := r.state(a.Entry, now)
	if st.Revision != original.Revision || st.Waiting[0].Status != "checking" || st.Waiting[0].Pairs[0].MemberResult != "" ||
		st.Waiting[1].Status != "checking" || st.Waiting[1].Pairs[0].MemberResult != "unavailable" {
		t.Fatal("waiting replacement affected the wrong request")
	}
	b.Device = nonce()
	r.updatePlaces([]store.Place{a, b, d, e})
	row := r.state(e.Entry, now).Waiting[0]
	if !errors.Is(r.report(original, now), store.ErrConflict) || row.Status != "checking" || row.Pairs[0].MemberResult != "" {
		t.Fatal("formal replacement did not invalidate all directions")
	}
	// A new session can reuse the same revision number.
	a.Device = nonce()
	r.updatePlaces([]store.Place{a, d, e})
	if r.revision != original.Revision || bytes.Equal(r.session, original.Session) ||
		!errors.Is(r.report(original, now), store.ErrConflict) {
		t.Fatal("old session matched a new roster")
	}
}

func TestReportFloodPreservesOrderedQueue(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, b := reportPlace(1, true), reportPlace(2, true)
		d, e := reportPlace(3, false), reportPlace(4, false)
		r := rosterRoom(a, b, d, e)
		now := time.Now()
		r.commit(&candidate{id: "old", members: r.members, start: now}, now)
		s := r.streams[a.Entry]
		s.send(Event{Kind: "chat", Round: "old"})
		r.commit(&candidate{id: "new", members: r.members, start: now}, now)
		for len(s.queue) < queueLimit {
			s.send(Event{Kind: "chat", Round: "new"})
		}
		r.startCandidate(now, nil)
		active, next := r.active, r.next
		for i := range uint64(4 * queueLimit) {
			value := []string{"eligible", "unavailable"}[i%2]
			if err := r.report(reportFor(r, d, d, result(a, i+1, value)), now); err != nil {
				t.Fatal(err)
			}
		}
		if r.current() != active || r.next != next || len(s.queue) != queueLimit || r.streams[e.Entry].changed {
			t.Fatal("reports disturbed a full ordered queue, another request or a round")
		}
		time.Sleep(time.Second)
		for i := range queueLimit + 1 {
			ev, ok := r.poll(s, time.Now())
			if !ok {
				t.Fatal("lost ordered event")
			}
			if i == 0 || i == 2 {
				if ev.Kind != "switch" || (i == 0) != (ev.Round == "old") || ev.State != nil {
					t.Fatal("lost or reordered switch")
				}
			} else if i == 3 {
				w := ev.State.Waiting[0]
				if w.Pairs[0].WaitingResult != "unavailable" || w.ExpiresInMS != 299000 || ev.State.Active != "new" {
					t.Fatal("stale coalesced view")
				}
			} else if ev.Kind != "chat" || (i == 1) != (ev.Round == "old") {
				t.Fatal("chat crossed the cutover")
			}
		}
		if _, ok := r.poll(s, time.Now()); ok {
			t.Fatal("more than one coalesced snapshot")
		}
	})
}

// This is a reproducible Go wire sample for the v1 parser. All IDs are
// synthetic. In particular, unanswered directions are absent, never null.
func TestReportWireSample(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, d := reportPlace(1, false), reportPlace(4, false)
		r := rosterRoom(a, d)
		r.session = bytes.Repeat([]byte{42}, 32)
		now := time.Now()
		r.commit(&candidate{
			id: hex.EncodeToString(bytes.Repeat([]byte{43}, 32)), kind: "first", joining: a.Entry, members: []store.Place{a},
			start: now, hash: bytes.Repeat([]byte{44}, 48),
		}, now)
		q := reportFor(r, a, d, result(d, 1, "unavailable"))
		if err := r.report(q, now); err != nil {
			t.Fatal(err)
		}
		st := r.state(d.Entry, now)
		checkWireSample(t, "testdata/waiting.json", map[string]any{
			"report": q, "waiting_state": st, "member_state": r.state(a.Entry, now),
		})
	})
}

func TestAdditionWireSample(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		d, a, e := reportPlace(1, false), reportPlace(2, true), reportPlace(3, false)
		a.Alias = hex.EncodeToString(bytes.Repeat([]byte{43}, 32))
		r := liveRoom(d, a, e)
		r.session = bytes.Repeat([]byte{41}, 32)
		now := time.Now()
		qualify(t, r, d, now)
		id := hex.EncodeToString(bytes.Repeat([]byte{44}, 32))
		r.next.id = id
		var q Request
		var last Event
		for step := 1; step <= 3; step++ {
			from, to := d, a
			if step == 2 {
				from, to = a, d
			}
			q = Request{Room: "friends", Entry: from.Entry, Peer: to.Entry, Session: r.session, Round: id, Flight: step, Data: flightData(t, step, byte(step))}
			if err := r.pair(q); err != nil {
				t.Fatal(err)
			}
			for {
				ev, ok := r.poll(r.streams[to.Entry], now)
				if !ok {
					t.Fatal("missing pair event")
				}
				if ev.Kind == "pair" {
					last = ev
					break
				}
			}
		}
		checkWireSample(t, "testdata/adding.json", map[string]any{
			"member_state": r.state(a.Entry, now), "selected_state": r.state(d.Entry, now), "other_state": r.state(e.Entry, now),
			"pair_request": q, "pair_event": last,
		})
	})
}

func checkWireSample(t *testing.T, path string, values map[string]any) {
	t.Helper()
	sample := map[string]string{}
	for name, value := range values {
		wire, err := httprequest.Encode(value)
		if err != nil {
			t.Fatal(err)
		}
		sample[name] = hex.EncodeToString(wire)
	}
	data, err := json.MarshalIndent(sample, "", "  ")
	if err != nil {
		t.Fatal(err)
	}
	want, err := os.ReadFile(path)
	if err != nil || !bytes.Equal(bytes.TrimSpace(want), data) {
		t.Fatal("request or recipient event differs from the shared CBOR sample", err)
	}
}

// All identities, digests and clocks are synthetic. The HTTP handler
// returns the typed error as CBOR.
func TestSwitchWireSample(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		d, a, b, c, e := reportPlace(1, false), reportPlace(2, true), reportPlace(3, true), reportPlace(4, true), reportPlace(5, false)
		a.Alias = hex.EncodeToString(bytes.Repeat([]byte{55}, 32))
		r := liveRoom(d, a, b, c, e)
		r.session = bytes.Repeat([]byte{41}, 32)
		r.revision = 7
		r.poll(r.streams[a.Entry], time.Now())
		time.Sleep(45 * time.Second)
		now := time.Now()
		qualify(t, r, d, now)
		next := r.next
		next.id = hex.EncodeToString(bytes.Repeat([]byte{44}, 32))
		next.hash = bytes.Repeat([]byte{45}, 48)
		next.readyCount, next.accepts = 4, acceptDigests{a.Entry: {}, b.Entry: {}, c.Entry: {}}
		r.refreshRounds(now)
		request := func(entry, round string, n int) ReportRequest {
			boxes := make([][]byte, n)
			trust := make([][]byte, n)
			for i := range trust {
				trust[i] = binary.BigEndian.AppendUint64(nil, 1)
				trust[i] = append(trust[i], bytes.Repeat([]byte{byte(i + 1)}, 34)...)
			}
			return ReportRequest{
				Request:    Request{Room: "friends", Entry: entry, Session: r.session, Round: round, AudioBoxes: &boxes},
				TrustBoxes: trust,
			}
		}
		permit := func(q ReportRequest) any {
			p, err := r.permit(q, time.Now())
			if err != nil {
				t.Fatal(err)
			}
			return p
		}
		old := request(a.Entry, r.active.id, 2)
		fromB := request(b.Entry, r.active.id, 2)
		fromB.AudioBoxes = &[][]byte{make([]byte, 37), make([]byte, 37)}
		permit(fromB)
		sample := map[string]any{
			"member_state": r.state(a.Entry, now), "selected_state": r.state(d.Entry, now), "other_state": r.state(e.Entry, now),
			"permit_request": old, "permit_before": permit(old),
			"accept_request": Request{Room: "friends", Entry: d.Entry, Round: next.id, Hash: next.hash},
		}
		next.accepts[d.Entry] = [48]byte{}
		r.commit(next, now)
		time.Sleep(280 * time.Millisecond)
		sample["member_switch"], _ = r.poll(r.streams[a.Entry], time.Now())
		sample["selected_switch"], _ = r.poll(r.streams[d.Entry], time.Now())
		sample["other_after"] = r.state(e.Entry, time.Now())
		sample["member_after"] = r.state(a.Entry, time.Now())
		sample["selected_after"] = r.state(d.Entry, time.Now())
		sample["member_permit"] = permit(request(a.Entry, next.id, 3))
		sample["selected_permit"] = permit(request(d.Entry, next.id, 3))
		var replaced *RoundReplaced
		if _, err := r.permit(old, time.Now()); !errors.As(err, &replaced) {
			t.Fatal("missing replacement")
		}
		sample["replaced"] = replaced
		checkWireSample(t, "testdata/switch.json", sample)
	})
}
