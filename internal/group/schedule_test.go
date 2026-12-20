package group

import (
	"bytes"
	"encoding/hex"
	"errors"
	"slices"
	"testing"
	"testing/synctest"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func liveRoom(places ...store.Place) *room {
	r := rosterRoom(places...)
	r.commit(&candidate{id: hex.EncodeToString(bytes.Repeat([]byte{42}, 32)), members: r.members,
		start: time.Now(), hash: make([]byte, 48)}, time.Now())
	return r
}

func reportOne(t *testing.T, r *room, from, request, peer store.Place, seq uint64, value string, now time.Time) {
	t.Helper()
	if err := r.report(reportFor(r, from, request, result(peer, seq, value)), now); err != nil {
		t.Fatal(err)
	}
}

func qualify(t *testing.T, r *room, p store.Place, now time.Time) {
	t.Helper()
	for _, m := range r.members {
		reportOne(t, r, m, p, p, 1, "eligible", now)
		reportOne(t, r, p, p, m, 1, "eligible", now)
	}
}

func TestAdditionSkipsUnavailableAndFreezesOnlyOneTarget(t *testing.T) {
	e, a, b, d := reportPlace(1, false), reportPlace(2, true), reportPlace(3, true), reportPlace(4, false)
	a.Alias = "media"
	d.ReservationOrder, e.ReservationOrder = 1, 2
	r := liveRoom(e, a, b, d)
	now := time.Now()
	old := r.current()
	reportOne(t, r, a, d, d, 1, "eligible", now)
	reportOne(t, r, d, d, a, 1, "eligible", now)
	reportOne(t, r, b, d, d, 1, "unavailable", now)
	reportOne(t, r, d, d, b, 1, "eligible", now)
	if r.next != nil {
		t.Fatal("partial eligibility occupied the slot")
	}
	qualify(t, r, e, now)
	c := r.next
	member, selected, other := r.state(a.Entry, now), r.state(e.Entry, now), r.state(d.Entry, now)
	if c == nil || c.kind != "add" || !bytes.Equal(c.session, r.session) || member.Base != old.id || member.Active != old.id ||
		member.Creator != e.Entry || !slices.Equal(member.Target, []string{e.Entry, a.Entry, b.Entry}) ||
		selected.Candidate != c.id || !slices.Equal(selected.Target, member.Target) || selected.Base != "" ||
		selected.Active != "" || selected.Hash != nil || selected.Members[0].Alias != "" || len(selected.Waiting) != 1 ||
		selected.Waiting[0].Status != "preparing" || other.Candidate != "" || other.Base != "" || other.Target != nil ||
		len(other.Waiting) != 1 || other.Waiting[0].Status != "checking" {
		t.Fatal("wrong creator, target or recipient visibility")
	}
	// The original ordered decision cannot describe a later preparation.
	s := r.streams[a.Entry]
	prior, _ := r.poll(s, now)
	next, _ := r.poll(s, now)
	if prior.Kind != "switch" || prior.State != nil || prior.Round != old.id ||
		next.State == nil || next.State.Candidate != c.id || next.State.Waiting[0].Status != "preparing" {
		t.Fatal("later selection crossed the queued decision")
	}
	reportOne(t, r, b, d, d, 2, "eligible", now)
	if r.next != c || r.waitingStatus(d.Entry) != "queued" {
		t.Fatal("earlier request displaced an ongoing addition")
	}
	reportOne(t, r, e, e, a, 2, "unavailable", now)
	if r.next == c || r.next.joining != d.Entry || r.next.id == c.id || r.waitingStatus(e.Entry) != "checking" ||
		r.content(a.Entry, old.id, now) != old || r.content(d.Entry, old.id, now) != nil {
		t.Fatal("lost authorization did not release just the affected candidate")
	}
	// A second applicant leaving cannot interrupt D or clear formal pairs.
	second := r.next
	r.updatePlaces([]store.Place{a, b, d})
	r.refreshRounds(now)
	if r.next != second || r.current() != old || !r.paired[a.Entry] || !r.paired[b.Entry] {
		t.Fatal("unrelated departure disturbed the addition")
	}
}

func TestQueuedOrderAndRecheckAfterRosterGrowth(t *testing.T) {
	a, e, d := reportPlace(1, true), reportPlace(2, false), reportPlace(3, false)
	d.ReservationOrder, e.ReservationOrder = 1, 2
	r := liveRoom(a, e, d)
	now := r.active.switched.Add(Rotate)
	r.refreshRounds(now)
	rotation := r.next
	rotation.readyCount = 1
	r.refreshRounds(now)
	if !rotation.verifyReady {
		t.Fatal("rotation not in final confirmation")
	}
	qualify(t, r, e, now)
	qualify(t, r, d, now)
	if r.next != rotation || r.waitingStatus(d.Entry) != "queued" || r.waitingStatus(e.Entry) != "queued" {
		t.Fatal("a final confirmation was displaced")
	}
	seedRotationRows(rotation)
	r.commit(rotation, now)
	r.refreshRounds(now)
	if r.next.joining != d.Entry || r.next.base != rotation.id {
		t.Fatal("did not choose earliest reservation on the new base")
	}
	stale := reportFor(r, e, e, result(a, 2, "eligible"))
	r.commit(r.next, now)
	r.refreshRounds(now)
	if !errors.Is(r.report(stale, now), store.ErrConflict) || r.waitingStatus(e.Entry) != "checking" || r.next != nil {
		t.Fatal("stale answers applied to the larger roster")
	}
	reportOne(t, r, e, e, a, 1, "eligible", now)
	reportOne(t, r, a, e, e, 1, "eligible", now)
	reportOne(t, r, d, e, e, 1, "eligible", now)
	if r.next != nil {
		t.Fatal("new pair was only checked one way")
	}
	reportOne(t, r, e, e, d, 1, "eligible", now)
	if r.next == nil || r.next.joining != e.Entry || len(r.next.members) != 3 {
		t.Fatal("fresh results did not schedule the larger roster")
	}
}

func TestAdditionReservesRotationAndHonorsKeyAge(t *testing.T) {
	a, d := reportPlace(1, true), reportPlace(2, false)
	t.Run("early preparation yields but budget is absolute", func(t *testing.T) {
		r := liveRoom(a, d)
		old := r.active
		now := old.switched.Add(Rotate - prepareAhead)
		r.refreshRounds(now)
		early := r.next
		early.readyCount = 1
		qualify(t, r, d, now)
		c := r.next
		if c == early || c.kind != "add" || c.base != old.id || c.readyCount != 0 || c.id == early.id {
			t.Fatal("early preparation did not yield a fresh candidate")
		}
		stop := old.switched.Add(Rotate - rotationBudget)
		c.progress = stop.Add(-time.Second)
		r.refreshRounds(stop.Add(-time.Nanosecond))
		if r.next != c {
			t.Fatal("addition ended early")
		}
		r.refreshRounds(stop)
		rotation := r.next
		if rotation.kind != "rotate" || rotation == early || r.waitingStatus(d.Entry) != "queued" || r.current() != old {
			t.Fatal("did not reserve a fresh independent rotation")
		}
		rotation.readyCount = 1
		r.refreshRounds(old.switched.Add(Rotate))
		if r.next != rotation || !rotation.verifyReady {
			t.Fatal("ordinary rotation did not reach final confirmation on time")
		}
	})
	t.Run("insufficient time never replaces preparation", func(t *testing.T) {
		r := liveRoom(a, d)
		now := r.active.switched.Add(Rotate - 2*rotationBudget)
		r.refreshRounds(now)
		c := r.next
		qualify(t, r, d, now)
		if r.next != c || c.kind != "rotate" || r.waitingStatus(d.Entry) != "queued" {
			t.Fatal("spent the independent rotation budget")
		}
	})
	t.Run("idle yields until rotation despite repeated reports", func(t *testing.T) {
		r := liveRoom(a, d)
		start := r.active.switched
		qualify(t, r, d, start)
		c := r.next
		reportOne(t, r, d, d, a, 2, "eligible", start.Add(addIdle-time.Nanosecond))
		if r.next != c {
			t.Fatal("addition ended before idle deadline")
		}
		r.refreshRounds(start.Add(addIdle))
		if r.next != nil || r.waitingStatus(d.Entry) != "queued" {
			t.Fatal("idle candidate retained or immediately reacquired slot")
		}
		for i := range 12 {
			reportOne(t, r, a, d, d, uint64(i+2), "eligible", start.Add(addIdle+time.Duration(i)*time.Second))
		}
		r.refreshRounds(start.Add(Rotate - prepareAhead))
		rotate := r.next
		if rotate == nil || rotate.kind != "rotate" {
			t.Fatal("repeated applications blocked independent rotation")
		}
		seedRotationRows(rotate)
		r.commit(rotate, start.Add(Rotate))
		r.refreshRounds(start.Add(Rotate))
		if r.next == nil || r.next.joining != d.Entry || r.next.base != rotate.id || r.next.id == c.id {
			t.Fatal("valid request was not retried on the new base")
		}
	})
	t.Run("late activation recovery and hard stop use creation", func(t *testing.T) {
		r := liveRoom(a, d)
		old := r.active
		old.switched = old.start.Add(recoverAfter - 2*rotationBudget)
		qualify(t, r, d, old.switched)
		if r.waitingStatus(d.Entry) != "queued" {
			t.Fatal("activation reset the rotation budget")
		}
		r.refreshRounds(old.start.Add(recoverAfter))
		if r.next.kind != "rotate" || r.next.joining != "" || r.active != old {
			t.Fatal("missing independent recovery")
		}
		end := old.start.Add(hardStop)
		if r.content(a.Entry, old.id, end.Add(-time.Nanosecond)) != old || r.content(a.Entry, old.id, end) != nil {
			t.Fatal("incorrect hard stop")
		}
		r.refreshRounds(end)
		if r.active != nil || r.next.kind != "rebuild" || r.next.includes(d.Entry) {
			t.Fatal("hard stop did not retire the old roster before rebuilding")
		}
	})
}

// Start at publication and drive the relay's ready and accept barriers.
// The caller controls when a changed roster becomes visible to the scheduler.
func confirmTarget(t *testing.T, r *room, kind string) *candidate {
	t.Helper()
	c := r.next
	if c == nil || c.kind != kind {
		t.Fatalf("expected %s candidate", kind)
	}
	c.published = true
	count := len(c.members) - 1
	for _, p := range c.members {
		c.rows[p.Entry] = &material{consented: true}
		q := ReportRequest{
			Request:    Request{Entry: p.Entry, Round: c.id, Hash: bytes.Repeat([]byte{byte(count)}, 48), Data: make([]byte, count*32)},
			TrustBoxes: make([][]byte, count),
		}
		for i := range q.TrustBoxes {
			q.TrustBoxes[i] = bytes.Repeat([]byte{p.Device[0]}, candidateBoxSize)
		}
		if _, err := c.handle("ready", q, r); err != nil {
			t.Fatal(err)
		}
	}
	if kind == "rotate" {
		for _, p := range c.members {
			q := Request{Entry: p.Entry, Round: c.id, Challenge: p.Device}
			if _, err := c.handle("readies", ReportRequest{Request: q}, r); err != nil {
				t.Fatal(err)
			}
		}
	}
	for _, p := range c.members {
		q := ReportRequest{Request: Request{Room: store.DefaultRoomID, Entry: p.Entry, Round: c.id, Hash: c.hash}}
		if kind == "rotate" {
			q.RotateBoxes = rotationRow(c, p.Entry)
		}
		if _, err := c.handle("accept", q, r); err != nil {
			t.Fatal(err)
		}
	}
	if r.next != c || !r.canCommit(c) || !time.Now().Before(r.commitDeadline(c)) {
		t.Fatal("target no longer eligible for commit")
	}
	return c
}

func TestAdditionRotationOrder(t *testing.T) {
	for _, name := range []string{"addition-first", "rotation-first"} {
		t.Run(name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				places := make([]store.Place, store.MaxRoomMembers)
				for i := range places {
					places[i] = reportPlace(byte(i+1), i < len(places)-1)
				}
				d := places[len(places)-1]
				r := liveRoom(places...)
				old, revision := r.active, r.revision
				for _, p := range r.members {
					r.poll(r.streams[p.Entry], time.Now()) // Initial decision.
				}
				time.Sleep(48 * time.Second)
				r.refreshRounds(time.Now())
				rotation := r.next
				if rotation == nil || rotation.kind != "rotate" {
					t.Fatal("missing scheduled preparation")
				}
				// One nanosecond separates the last opportunity to preempt
				// preparation from the eight seconds reserved for rotation.
				delay := 4 * time.Second
				if name == "addition-first" {
					delay -= time.Nanosecond
				}
				time.Sleep(delay)
				qualify(t, r, d, time.Now())
				base := old.id
				if name == "rotation-first" {
					if r.next != rotation || r.waitingStatus(d.Entry) != "queued" || r.state(d.Entry, time.Now()).Candidate != "" {
						t.Fatal("newcomer displaced or saw the reserved rotation")
					}
					time.Sleep(8 * time.Second)
					r.commit(confirmTarget(t, r, "rotate"), time.Now())
					r.refreshRounds(time.Now())
					base = rotation.id
					for _, p := range r.members {
						if e, ok := r.poll(r.streams[p.Entry], time.Now()); !ok || e.Kind != "switch" || e.Round != rotation.id ||
							e.Base != old.id || e.Revision != revision || !slices.Equal(e.Target, old.entries) || e.RotateInit.Grant == nil {
							t.Fatal("lost the original roster decision")
						}
					}
				}
				if r.next == nil || r.next.base != base || r.revision != revision || r.content(d.Entry, base, time.Now()) != nil {
					t.Fatal("wrong base or premature admission")
				}
				add := confirmTarget(t, r, "add")
				r.commit(add, time.Now())
				r.refreshRounds(time.Now())
				if r.next != nil || len(r.requests) != 0 || len(r.waiting) != 0 || r.revision != revision+1 {
					t.Fatal("stale candidate, reservation or revision after promotion")
				}
				for _, p := range places {
					s := r.streams[p.Entry]
					wantBase := base
					if p.Entry == d.Entry {
						wantBase = ""
					}
					e, ok := r.poll(s, time.Now())
					if !ok || e.Kind != "switch" || e.Round != add.id || e.Base != wantBase || e.Revision != revision+1 ||
						!slices.Equal(e.Target, ids(places)) || r.content(p.Entry, add.id, time.Now()) == nil {
						t.Fatal("wrong addition decision or inactive admitted member")
					}
					if e, ok := r.poll(s, time.Now()); !ok || e.State == nil || e.State.Active != add.id || len(s.queue) != 0 {
						t.Fatal("duplicate or stale decision after promotion")
					}
				}
			})
		})
	}
}

func TestAdditionDepartureOrder(t *testing.T) {
	for _, name := range []string{"departure-first", "addition-first"} {
		t.Run(name, func(t *testing.T) {
			a, b, d := reportPlace(1, true), reportPlace(2, true), reportPlace(3, false)
			r := liveRoom(a, b, d)
			old, revision := r.active.id, r.revision
			qualify(t, r, d, time.Now())
			add := confirmTarget(t, r, "add")
			if name == "addition-first" {
				r.commit(add, time.Now())
				d.Admitted = true
			}
			// One original member leaves before anybody reads the decision.
			r.updatePlaces([]store.Place{a, d})
			r.refreshRounds(time.Now())
			if r.active != nil || r.canCommit(add) || r.streams[b.Entry] != nil || r.next == nil ||
				r.next.kind != "rebuild" || r.next.includes(d.Entry) != d.Admitted || r.next.includes(b.Entry) {
				t.Fatal("departure did not isolate the surviving roster")
			}
			for _, p := range []store.Place{a, d} {
				s := r.streams[p.Entry]
				if e, ok := r.poll(s, time.Now()); !ok || e.State == nil || e.State.Active != "" || len(s.queue) != 0 {
					t.Fatal("superseded decision survived departure")
				}
			}
			rebuild := confirmTarget(t, r, "rebuild")
			r.commit(rebuild, time.Now())
			r.refreshRounds(time.Now())
			if r.current() == nil || r.content(a.Entry, old, time.Now()) != nil || r.content(a.Entry, add.id, time.Now()) != nil ||
				r.content(b.Entry, rebuild.id, time.Now()) != nil || r.active.base != "" || !r.active.grace.IsZero() || r.next != nil {
				t.Fatal("stale authority after rebuild")
			}
			if !d.Admitted {
				if r.waitingStatus(d.Entry) != "checking" {
					t.Fatal("rebuild reused earlier eligibility")
				}
				qualify(t, r, d, time.Now())
				r.commit(confirmTarget(t, r, "add"), time.Now())
			}
			if a2 := r.current(); a2 == nil || !slices.Equal(a2.entries, []string{a.Entry, d.Entry}) ||
				r.revision != revision+2 || len(r.requests) != 0 {
				t.Fatal("survivors failed to resume or release the reservation")
			}
		})
	}
}

func flightData(t *testing.T, step int, marker byte) []byte {
	t.Helper()
	if step == 3 {
		return bytes.Repeat([]byte{marker}, 80)
	}
	fields := [][]byte{bytes.Repeat([]byte{marker}, 1568), make([]byte, 1584)}
	if step == 2 {
		fields = append(fields, make([]byte, 16))
	}
	wire, err := httprequest.Encode(fields)
	if err != nil {
		t.Fatal(err)
	}
	return wire
}

func TestPairCancellationAndFinalWake(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, b, d, e := reportPlace(1, true), reportPlace(2, true), reportPlace(3, false), reportPlace(4, false)
		// Device order and entry order deliberately disagree.
		b.Device, d.Device = d.Device, b.Device
		r := liveRoom(a, b, d, e)
		qualify(t, r, d, time.Now())
		initial := r.next
		send := func(q Request, want error) {
			t.Helper()
			if got := r.pair(q); !errors.Is(got, want) {
				t.Fatalf("flight %d: got %v, want %v", q.Flight, got, want)
			}
		}
		packet := func(from, to store.Place, step int, marker byte) Request {
			return Request{Session: r.session, Round: r.next.id, Entry: from.Entry, Peer: to.Entry, Flight: step, Data: flightData(t, step, marker)}
		}
		one := packet(a, d, 1, 1)
		two := packet(d, a, 2, 1)
		three := packet(a, d, 3, 1)
		bad := one
		bad.Session = nil
		send(bad, store.ErrInvalid)
		bad.Session = nonce()
		send(bad, store.ErrConflict)
		bad = one
		bad.Round = ""
		send(bad, store.ErrInvalid)
		send(packet(b, d, 1, 1), store.ErrInvalid)
		send(packet(a, b, 1, 1), store.ErrConflict)
		send(packet(a, e, 1, 1), store.ErrDenied)
		send(packet(e, b, 1, 1), store.ErrDenied)
		send(two, store.ErrInvalid)
		send(one, nil)
		send(three, store.ErrInvalid)
		send(two, nil)
		send(three, nil) // Queued does not prove receipt by D.
		send(packet(d, b, 1, 1), nil)
		r.streams[a.Entry].send(Event{Kind: "chat", Round: r.active.id})
		reportOne(t, r, d, d, a, 2, "unavailable", time.Now())
		if r.next != nil || r.waitingStatus(d.Entry) != "checking" {
			t.Fatal("lost eligibility did not cancel the candidate")
		}
		reportOne(t, r, d, d, a, 3, "eligible", time.Now())
		if r.next == nil || r.next == initial || r.next.id == initial.id || len(r.next.flights) != 0 {
			t.Fatal("retry inherited relay state")
		}
		for _, q := range []Request{one, two, three} {
			send(q, store.ErrConflict)
		}
		chats := 0
		for _, s := range r.streams {
			for ev, ok := r.poll(s, time.Now()); ok; ev, ok = r.poll(s, time.Now()) {
				if ev.Kind == "pair" {
					t.Fatal("cancelled packet reached a new attempt")
				}
				if ev.Kind == "chat" && s.entry == a.Entry && ev.Round == r.active.id {
					chats++
				}
			}
		}
		if chats != 1 {
			t.Fatal("cancellation lost or replayed queued chat")
		}
		for _, q := range []Request{packet(a, d, 1, 2), packet(d, a, 2, 2), packet(a, d, 3, 2), packet(d, b, 1, 2), packet(b, d, 2, 2)} {
			send(q, nil)
			send(q, nil)
			conflict := q
			conflict.Data = flightData(t, q.Flight, 3)
			send(conflict, store.ErrConflict)
			ev, ok := r.poll(r.streams[q.Peer], time.Now())
			if !ok || ev.Kind != "pair" || ev.Round != r.next.id || !bytes.Equal(ev.Session, r.session) ||
				ev.From != q.Entry || ev.Flight != q.Flight || !bytes.Equal(ev.Data, q.Data) {
				t.Fatal("wrong recipient, attempt or duplicate relay")
			}
		}
		raw, _ := hex.DecodeString(a.Entry)
		wire, err := httprequest.Encode([][]byte{raw, make([]byte, 32), make([]byte, 2592), {}})
		if err != nil {
			t.Fatal(err)
		}
		offer := func() error {
			_, err := r.next.handle("offer", ReportRequest{Request: Request{Entry: a.Entry, Data: wire}}, r)
			return err
		}
		if !errors.Is(offer(), store.ErrConflict) || r.streams[a.Entry].changed {
			t.Fatal("A advanced without the final BD packet")
		}
		beforeD, beforeE := r.deadline(d.Entry), r.deadline(e.Entry)
		time.Sleep(time.Second)
		last := packet(d, b, 3, 2)
		send(last, nil)
		if ev, ok := r.poll(r.streams[a.Entry], time.Now()); !ok || ev.State == nil || ev.State.Candidate != r.next.id {
			t.Fatal("A was not woken after BD completed")
		}
		if err := offer(); err != nil {
			t.Fatal(err)
		}
		time.Sleep(time.Second)
		send(last, nil)
		if !r.requests[d.Entry].progress.Equal(time.Now().Add(-time.Second)) || !r.deadline(d.Entry).After(beforeD) ||
			!r.deadline(e.Entry).Equal(beforeE) || r.streams[e.Entry].changed || r.streams[a.Entry].changed {
			t.Fatal("duplicate or unrelated progress renewed or woke the wrong participant")
		}
	})
}
