package group

import (
	"bytes"
	"cmp"
	"encoding/hex"
	"slices"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// Keep a separate same-roster build before the earlier of rotation and
// recovery. Local gateway measurements and the margin are in the 2A handoff.
const (
	rotationBudget = 4 * time.Second
	addIdle        = 2 * rotationBudget
	maxAddAttempts = 2 // One immediate retry, shared by all requests on this base.
)

func (r *room) dropCandidate() {
	c := r.next
	if c == nil {
		return
	}
	// Even the third flight can still be in transit. Both endpoints discard
	// every link first made here unless this candidate actually committed.
	for _, s := range r.streams {
		s.discard(func(e Event) bool { return e.Kind == "pair" && e.Round == c.id })
	}
	r.next = nil
	r.signal(c.members)
}

// Reservation order selects exactly one applicant. Only after selection
// does entry order determine the creator and all wire positions.
func (r *room) applicant(now time.Time) *store.Place {
	var first *store.Place
	for i := range r.waiting {
		p := &r.waiting[i]
		if len(r.members) != 0 && (r.streams[p.Entry] == nil || !r.eligible(p.Entry)) {
			continue
		}
		if now.Before(r.deadline(p.Entry)) && (first == nil || p.ReservationOrder < first.ReservationOrder) {
			first = p
		}
	}
	return first
}

func (r *room) startCandidate(now time.Time, joining *store.Place) {
	c := &candidate{
		id: hex.EncodeToString(nonce()), session: r.session, kind: "rebuild",
		members: slices.Clone(r.members), start: now, progress: now,
		rows: make(map[string]*material), flights: make(map[[2]string][][]byte),
	}
	if r.active != nil {
		c.kind, c.base = "rotate", r.active.id
	}
	if joining != nil {
		c.joining, c.kind = joining.Entry, "first"
		if r.active != nil {
			c.kind = "add"
			r.active.addAttempts++
		}
		c.members = append(c.members, *joining)
		slices.SortFunc(c.members, func(a, b store.Place) int { return cmp.Compare(a.Entry, b.Entry) })
	}
	r.next = c
	r.buildProgress(c, selectedStage, now)
	r.signal(c.members)
}

func (a *active) rotationDue() time.Time {
	due := a.switched.Add(Rotate)
	if recovery := a.start.Add(recoverAfter); recovery.Before(due) {
		return recovery
	}
	return due
}

func (a *active) additionDeadline(c *candidate) time.Time {
	stop := a.rotationDue().Add(-rotationBudget)
	if idle := c.progress.Add(addIdle); idle.Before(stop) {
		return idle
	}
	return stop
}

func (r *room) scheduleAddition(now time.Time) {
	a := r.current()
	if a == nil || a.rotateFirst {
		return
	}
	stop := a.rotationDue().Add(-rotationBudget)
	c := r.next
	if c != nil && c.kind == "add" {
		if !now.Before(a.additionDeadline(c)) {
			r.dropCandidate()
			a.rotateFirst = true
			return
		}
		if c.base == a.id && bytes.Equal(c.session, r.session) && r.eligible(c.joining) {
			return // Freeze the target even when an earlier reservation qualifies.
		}
		r.dropCandidate()
	} else if c != nil && (c.kind != "rotate" || c.verifyReady) {
		return
	}
	p := r.applicant(now)
	if p == nil {
		return
	}
	if a.addAttempts >= maxAddAttempts || !now.Add(rotationBudget).Before(stop) {
		a.rotateFirst = true
		return
	}
	r.dropCandidate()
	r.startCandidate(now, p)
}

func (r *room) refreshRounds(now time.Time) {
	if a := r.active; a != nil {
		a.expireAudio(now)
		a.expireTrust(now)
		if !now.Before(a.start.Add(hardStop)) {
			r.retire()
		}
	}
	a := r.active
	recovering := a != nil && !now.Before(a.start.Add(recoverAfter))
	if c := r.next; c != nil {
		if !now.Before(c.start.Add(recoverAfter)) || (recovering && c.start.Before(a.start.Add(recoverAfter))) {
			r.dropCandidate()
		}
	}
	if a != nil && !recovering {
		r.scheduleAddition(now)
	}
	if r.next == nil {
		switch {
		case len(r.members) == 0:
			if p := r.applicant(now); p != nil {
				r.startCandidate(now, p)
			}
		case a == nil || recovering || !now.Before(a.switched.Add(Rotate-prepareAhead)):
			// Even after an early stall, keep the normal preparation time
			// so waiting cannot age the next key early.
			r.startCandidate(now, nil)
		}
	}
	if c := r.next; c != nil && !c.verifyReady && c.readyCount == len(c.members) {
		if a == nil || c.kind == "add" || !now.Before(a.rotationDue()) {
			c.verifyReady = true
			r.buildProgress(c, verifyingStage, now)
			r.signal(c.members)
		}
	}
}

// Check the frozen identities and stream eligibility under the hub lock.
// A rotate repeats this check after waiting for SQLite outside the lock.
func (r *room) canCommit(c *candidate) bool {
	if !bytes.Equal(c.session, r.session) || !c.verifyReady || len(c.accepts) != len(c.members) ||
		c.readyCount != len(c.members) || len(c.hash) != 48 {
		return false
	}
	for _, p := range c.members {
		if _, ok := c.accepts[p.Entry]; !ok || r.streams[p.Entry] == nil {
			return false
		}
		if current := r.place(p.Entry); current == nil || !current.SameIdentity(p) || (!p.Admitted && p.Entry != c.joining) {
			return false
		}
	}
	a := r.current()
	switch c.kind {
	case "first":
		return a == nil && len(r.members) == 0 && c.base == "" && c.joining != ""
	case "rebuild":
		return r.active == nil && c.base == "" && c.joining == ""
	case "rotate":
		return a != nil && c.base == a.id && c.joining == "" &&
			slices.EqualFunc(r.members, c.members, store.Place.SameIdentity) && len(c.challenges) == len(c.members)
	case "add":
		return a != nil && c.base == a.id && r.eligible(c.joining)
	}
	return false
}

// Waiting for SQLite's writer counts against selection and key age. A
// committed promotion is final even if the write itself ran late. Rotation
// changes no SQL places and must still be eligible on return to the hub.
func (r *room) commitDeadline(c *candidate) time.Time {
	end := c.start.Add(recoverAfter)
	limit := func(t time.Time) {
		if t.Before(end) {
			end = t
		}
	}
	if c.joining != "" {
		limit(r.deadline(c.joining))
	}
	if a := r.active; a != nil {
		limit(a.start.Add(hardStop))
		if recovery := a.start.Add(recoverAfter); c.start.Before(recovery) {
			limit(recovery)
		}
		if c.kind == "add" {
			limit(a.additionDeadline(c))
		}
	}
	return end
}
