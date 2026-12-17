//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"time"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type link struct {
	initiated, done bool
	flight          int
	out             []byte
	received        map[int][]byte
}
type candidate struct {
	session                                                                          []byte
	name, kind, base                                                                 string
	round                                                                            []byte
	revision                                                                         uint64
	end                                                                              int64
	roster                                                                           []store.Place
	peers                                                                            map[string]peer
	links                                                                            map[string]*link
	started, offered, consented, built, published, ready, checked, accepted, aborted bool
	trustBoxes                                                                       [][]byte
	pinned, uncertain                                                                bool
	scopeHash                                                                        []byte
	consentPrepared                                                                  bool
	offer, packageData, consentRow, welcome, hash, readyRow, tags                    []byte
}

func newCandidate(s *group.State, target []store.Place) *candidate {
	return &candidate{
		session: bytes.Clone(s.Session), name: s.Candidate, kind: s.CandidateKind, base: s.Base, round: key(s.Candidate), revision: s.Revision,
		roster: target, peers: map[string]peer{}, links: map[string]*link{},
	}
}

func (c *candidate) preparing(s *group.State, target []store.Place) bool {
	return bytes.Equal(c.session, s.Session) && c.name == s.Candidate && c.kind == s.CandidateKind && c.base == s.Base && c.revision == s.Revision &&
		sameRoster(c.roster, target) && (!c.checked || s.VerifyReady)
}
func (r *admission) trustsCandidate(c *candidate) bool {
	if c.aborted || r.ctx.Err() != nil || r.next != c || r.l.active.Load() != r {
		return false
	}
	d := r.l.auth.Load()
	for _, p := range c.roster {
		v, ok := r.authorized(d, p)
		if !ok {
			return false
		}
		if p.Entry == r.entry {
			continue
		}
		old, frozen := c.peers[p.Entry]
		if !frozen || !v.same(old.friend) || !bytes.Equal(old.bundle, v.bundle) || c.pinned && !d.pinned(old) {
			return false
		}
	}
	return true
}
func (r *admission) abandon() {
	c := r.next
	if c == nil {
		return
	}
	if c.started {
		_ = r.l.t.core.run(discard, c.round)
		for entry := range c.links {
			// A third flight in transit cannot be treated as a reusable link.
			if r.links[entry] == nil {
				_ = r.l.t.core.run(removeEntry, key(entry))
			}
		}
	}
	r.gate.Lock()
	if r.replacing != nil && r.replacing.round == c.name {
		r.replacing = nil
	}
	r.gate.Unlock()
	r.next = nil
}

// The same status can also carry LOGIN_EXPIRED or DENIED. Only a failure
// local to a preparation step can leave the existing call running.
func temporaryRoundError(err error) bool {
	var response *serviceError
	if !errors.As(err, &response) {
		return !errors.Is(err, context.Canceled) && (transient(err) || errors.Is(err, busy))
	}
	switch response.status {
	case 409, 429, 503:
		switch response.code {
		case "CONFLICT", busy, "MAINTENANCE", "INTERNAL", "REQUEST_FAILED":
			return true
		}
	}
	return false
}

func conflictingStep(err error) bool {
	return status(err, 409) && errors.Is(err, failure("CONFLICT"))
}

func (r *admission) failedCandidate(err error) error {
	c := r.next
	if c == nil || c.accepted || c.checked && (c.kind != "add" || err != changed && err != invalid) || r.ctx.Err() != nil {
		return err
	}
	if c.aborted {
		return nil
	}
	temporary := temporaryRoundError(err)
	if c.kind != "add" {
		// A busy first admission or rebuild may still be pending. Wait for
		// the next state / heartbeat without regenerating an offer or consent.
		if temporary && (status(err, 409) || status(err, 429)) && (c.kind == "first" || c.kind == "rebuild") {
			return nil
		}
		if c.kind != "rotate" || !temporary && err != invalid && err != reportInvalid {
			return err
		}
		r.gate.Lock()
		current := r.allowed() && r.live.name == c.base && sameRoster(r.live.members, c.roster)
		r.gate.Unlock()
		if !current {
			return err
		}
	} else {
		if !temporary && !errors.Is(err, invalid) && err != changed && err != trustFull && err != trustChanged && err != reportInvalid &&
			!(status(err, 403) && errors.Is(err, denied)) {
			return err
		}
		if err := r.checkFormal(r.current); err != nil {
			return err
		}
	}
	r.abandon()
	c.aborted = true
	c.started = false
	r.next = c
	// Only the relay schedules the next attempt. An abort is defined for
	// addition only, and can never change the current media permit.
	if c.kind != "add" {
		return nil
	}
	if v := r.view.Load(); v != nil {
		r.view.Store(v.withFailedAddition())
	}
	if err == trustFull || err == trustChanged || err == reportInvalid || err == changed {
		r.notify("warning", obj{"error": errorCode(err)})
	}
	q := group.Request{Room: r.room, Entry: r.entry, Round: c.name}
	e := r.l.t.post(r.ctx, "/room/group/abort", q, nil)
	if status(e, 429) && errors.Is(e, busy) {
		select {
		case <-time.After(250 * time.Millisecond):
			e = r.l.t.post(r.ctx, "/room/group/abort", q, nil)
		case <-r.ctx.Done():
			return noRoom
		}
	}
	if e == nil || temporaryRoundError(e) || status(e, 403) && errors.Is(e, denied) {
		return nil
	}
	return e
}
func (r *admission) query(c *candidate, op string, q group.Request, dst any) error {
	q.Room = r.room
	q.Entry = r.entry
	q.Round = c.name
	send := func() error {
		if c.end <= ticks() || !r.trustsCandidate(c) || !c.preparing(r.current, c.roster) {
			return changed
		}
		if (op == "ready" || op == "publish" || op == "accept") && (!c.built || !c.pinned || c.trustBoxes == nil) {
			return changed
		}
		ctx, cancel := context.WithTimeout(r.ctx, 5*time.Second)
		defer cancel()
		if op == "accept" {
			if err := r.setCandidateTrust(c); err != nil {
				return err
			}
			if e := r.l.t.core.run(trustCheck, c.round); e != nil {
				return e
			}
			if !r.trustsCandidate(c) {
				return changed
			}
		}
		if op == "ready" {
			return r.l.t.post(ctx, "/room/group/"+op, group.ReportRequest{Request: q, TrustBoxes: c.trustBoxes}, dst)
		}
		return r.l.t.post(ctx, "/room/group/"+op, q, dst)
	}
	e := send()
	// The relay rejects BUSY before applying a step. Successive joins and
	// departures share this budget, including a rebuild down to one member.
	if status(e, 429) && errors.Is(e, busy) {
		select {
		case <-time.After(250 * time.Millisecond):
			e = send()
		case <-r.ctx.Done():
			return noRoom
		}
	}
	return e
}
func (r *admission) pairSend(c *candidate, entry string, l *link) error {
	if l.flight == 0 {
		return nil
	}
	q := group.Request{Session: r.current.Session, Peer: entry, Flight: l.flight, Data: l.out}
	e := r.query(c, "pair", q, nil)
	if e == nil {
		if l.flight == 3 {
			l.done = true
		}
		l.flight = 0
		l.out = nil
	}
	return e
}
func (r *admission) exchangePair(c *candidate, e group.Event) error {
	if c.aborted {
		return nil
	}
	l := c.links[e.From]
	p, ok := c.peers[e.From]
	if l == nil || !ok || !c.started || e.From == r.entry || len(e.Data) == 0 || len(e.Data) > 4096 || e.Flight < 1 || e.Flight > 3 || l.initiated != (e.Flight == 2) {
		return changed
	}
	if old := l.received[e.Flight]; old != nil {
		if !bytes.Equal(old, e.Data) {
			return changed
		}
		return nil
	}
	if l.done || c.checked || l.flight != 0 || e.Flight == 3 && l.received[1] == nil {
		return invalid
	}
	l.received[e.Flight] = e.Data
	var out []byte
	var err error
	switch e.Flight {
	case 1:
		out, err = r.l.t.core.call(pairReply, c.round, key(e.From), p.bundle, r.l.own.Secret[96:], e.Data)
	case 2, 3:
		out, err = r.l.t.core.call(pairFinish, c.round, key(e.From), e.Data)
	}
	if err != nil {
		return err
	}
	if e.Flight == 3 {
		if len(out) != 0 {
			return invalid
		}
		l.done = true
		return nil
	}
	if len(out) == 0 || e.Flight == 2 && len(out) != 80 {
		return invalid
	}
	l.flight = e.Flight + 1
	l.out = out
	return nil
}
func (r *admission) progress() error {
	c := r.next
	if c == nil || c.aborted || c.accepted {
		return nil
	}
	if err := r.advance(c); err != nil {
		return r.failedCandidate(err)
	}
	return nil
}
func (r *admission) advance(c *candidate) error {
	if !r.trustsCandidate(c) {
		return changed
	}
	core := r.l.t.core
	if !c.started {
		c.end = ticks() + 120000
		roster := make([][][]byte, 0, len(c.roster))
		for _, m := range c.roster {
			hash := c.peers[m.Entry].Hash
			if m.Entry == r.entry {
				hash = r.l.own.fingerprint()
			}
			roster = append(roster, [][]byte{key(m.Entry), key(m.Account), m.Device, hash})
			if m.Entry == r.entry || r.links[m.Entry] != nil {
				continue
			}
			c.links[m.Entry] = &link{initiated: bytes.Compare(r.l.own.ID, m.Device) < 0, received: map[int][]byte{}}
		}
		revision := c.revision
		var base any
		switch c.kind {
		case "first", "add":
			// Joining members cannot see the old round. Existing members
			// still check the actual base in validateState and validSwitch.
			revision++
		case "rotate":
			base = key(c.base)
		case "rebuild":
		default:
			return invalid
		}
		c.scopeHash = r.scopeHash(c.session, revision, roster)
		if e := core.run(roundStart, c.round, pack(roster), array(c.kind, base, revision)); e != nil {
			return e
		}
		c.started = true
		for entry, l := range c.links {
			if !l.initiated {
				continue
			}
			out, e := core.call(pairStart, c.round, key(entry), c.peers[entry].bundle, r.l.own.Secret[96:])
			if e != nil {
				return e
			}
			l.flight = 1
			l.out = out
		}
	}
	if c.end <= ticks() {
		return stale
	}
	complete := true
	for entry, l := range c.links {
		if e := r.pairSend(c, entry, l); e != nil {
			if conflictingStep(e) {
				complete = false
				continue
			}
			return e
		}
		complete = complete && l.done
	}
	if !complete {
		return nil
	}
	creator := c.roster[0].Entry == r.entry
	var empty group.Request
	if !c.offered {
		if c.offer == nil {
			b, e := core.call(prepare, c.round, key(c.roster[0].Entry))
			if e != nil {
				return e
			}
			var raw cbor.RawMessage
			if fields(b, &raw, &c.packageData) != nil {
				return invalid
			}
			c.offer = raw
		}
		if e := r.query(c, "offer", group.Request{Data: c.offer, Package: c.packageData}, nil); e != nil {
			if conflictingStep(e) && len(c.roster) > 2 && c.kind != "rotate" {
				return nil
			}
			return e
		}
		c.offered = true
	}
	if !c.consentPrepared {
		var offers [][][]byte
		if e := r.query(c, "offers", empty, &offers); e != nil {
			if conflictingStep(e) && len(c.roster) > 1 {
				return nil
			}
			return e
		}
		if len(offers) != len(c.roster) {
			return invalid
		}
		for i, row := range offers {
			if len(row) != 4 || hx(row[0]) != c.roster[i].Entry || c.roster[i].Entry == r.entry && !bytes.Equal(pack(row), c.offer) {
				return changed
			}
		}
		row, e := core.call(consent, c.round, pack(offers))
		if e != nil {
			return e
		}
		// A single member produces zero consent tags. A nil slice is then
		// valid material, and we must not invoke native consent twice.
		c.consentRow, c.consentPrepared = row, true
	}
	if !c.consented {
		if e := r.query(c, "consent", group.Request{Data: c.consentRow}, nil); e != nil {
			return e
		}
		c.consented = true
	}
	if !c.built {
		var tags, input []byte
		if e := r.query(c, "consents", empty, &tags); e != nil {
			if conflictingStep(e) && len(c.roster) > 1 {
				return nil
			}
			return e
		}
		if len(tags) != 32*(len(c.roster)-1) {
			return invalid
		}
		if creator {
			packages := make([][]byte, 0, len(c.roster)-1)
			for _, m := range c.roster[1:] {
				var pkg []byte
				if e := r.query(c, "packages", group.Request{Peer: m.Entry}, &pkg); e != nil {
					return e
				}
				if len(pkg) == 0 || len(pkg) > 32768 {
					return invalid
				}
				packages = append(packages, pkg)
			}
			input = pack(packages)
		} else {
			if e := r.query(c, "welcome", empty, &input); e != nil {
				if conflictingStep(e) {
					return nil
				}
				return e
			}
			if len(input) == 0 || len(input) > 256<<10 {
				return invalid
			}
		}
		if !r.trustsCandidate(c) {
			return changed
		}
		b, e := core.call(build, c.round, tags, input)
		if e != nil {
			return e
		}
		if fields(b, &c.welcome, &c.hash, &c.readyRow) != nil || len(c.hash) != 48 || len(c.readyRow) != 32*(len(c.roster)-1) {
			return invalid
		}
		c.built = true
	}
	if !c.pinned {
		// Never hold gate across refreshMu, /sync or vault writes. The
		// current round continues to renew independently during this step.
		ctx, cancel := context.WithTimeout(r.ctx, 5*time.Second)
		_, err := r.pinBuilt(ctx, c)
		cancel()
		if err != nil {
			return err
		}
		c.pinned = true
	}
	if c.trustBoxes == nil {
		if err := r.setCandidateTrust(c); err != nil {
			return err
		}
		boxes, e := core.call(trustReady, c.round)
		if e != nil {
			return e
		}
		if unpack(boxes, &c.trustBoxes) != nil || !validTrustBoxes(c.trustBoxes, len(c.roster)-1, false) {
			return reportInvalid
		}
	}
	if creator && !c.published {
		if e := r.query(c, "publish", group.Request{Data: c.welcome}, nil); e != nil {
			return e
		}
		c.published = true
	}
	if !c.ready {
		if e := r.query(c, "ready", group.Request{Hash: c.hash, Data: c.readyRow}, nil); e != nil {
			return e
		}
		c.ready = true
	}
	if !r.current.VerifyReady {
		return nil
	}
	if !c.checked {
		var inbox group.Readies
		if e := r.query(c, "readies", empty, &inbox); e != nil {
			return e
		}
		c.tags = inbox.Data
		if c.tags == nil || len(c.tags) != 32*(len(c.roster)-1) || !validTrustBoxes(inbox.TrustBoxes, len(c.roster)-1, false) {
			return reportInvalid
		}
		if e := core.run(verifyReady, c.round, c.hash, c.tags, pack(inbox.TrustBoxes)); e != nil {
			if e == invalid {
				return reportInvalid
			}
			return e
		}
		c.checked = true
		r.gate.Lock()
		r.replacing = &replacement{peers: c.peers, kind: c.kind, round: c.name, hash: c.hash, roster: c.roster}
		r.gate.Unlock()
	}
	// Only accept is idempotent. Its response never installs keys.
	q := group.Request{Hash: c.hash}
	return c.accept(func() error { return r.query(c, "accept", q, nil) })
}

func (c *candidate) accept(send func() error) error {
	e := send()
	if status(e, 429) && errors.Is(e, busy) {
		// Both tries were refused before commit. The heartbeat may retry
		// this checked candidate while its roster, trust and lifetime hold.
		return nil
	}
	if uncertainAccept(e) {
		// An ambiguous first result might already have committed. Even if
		// this retry is busy, wait for the authenticated ordered decision.
		c.accepted, c.uncertain = true, true
		e = send()
	}
	if e != nil && !uncertainAccept(e) {
		return e
	}
	c.accepted = true
	return nil
}

func uncertainAccept(err error) bool {
	var response *serviceError
	return temporaryRoundError(err) || errors.As(err, &response) && response.status >= 500 && response.status < 600
}
