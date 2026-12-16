//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"sync"
	"sync/atomic"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type eventSink func(string, any)
type timedEvent struct {
	event    group.Event
	received int64
}
type snapshot struct {
	*group.State
	received int64
	retrying []string // reservation IDs for display only, never an admission condition
	// A membership switch omits pending requests until the next full state.
	// Preserve only the IDs used for local reminder preferences.
	reservations []string
}
type activeRound struct {
	peers                   map[string]peer
	name                    string
	deadline                int64
	session, hash, audience []byte
	members                 []store.Place
}
type roomMedia interface {
	start(context.Context, *admission) error
	roster([]store.Place)
	mute(bool)
	retry(string, string, string) error
	resetReception()
	close()
	diagnostic(string, string) obj
	available() bool
}
type contentHandler interface {
	received(*activeRound, string, []byte) error
	activated()
	close()
}
type admission struct {
	withdrawals   sync.Map // entry IDs withdrawn outside the ordered stream
	l             *login
	room, entry   string
	notify        eventSink
	ctx           context.Context
	stop          context.CancelCauseFunc
	streamCancel  context.CancelFunc
	wg            sync.WaitGroup
	released      sync.Once
	leaveError    error
	events        chan timedEvent
	save          chan savePoint
	renew, expiry chan struct{}
	view          atomic.Pointer[snapshot]
	media         roomMedia
	files         contentHandler
	mediaStarted  bool
	// Owned exclusively by the event loop.
	current     *group.State
	next        *candidate
	entered     bool
	retired     string
	links       map[string][]byte
	reports     map[string]*report
	pending     map[string]string
	lastRefresh int64
	decisions   map[string]struct{}
	// Admission, media and native handoff are guarded together. Never hold
	// gate over HTTP. An old permit response can only affect its own round.
	gate                                  sync.Mutex
	live                                  *activeRound
	replacing                             *replacement
	suspended                             bool
	grant, grace                          int64
	prior                                 string
	revision                              uint64
	rotation                              *rotationSample
	audio                                 map[string]audioStatus
	voice, tx                             handle
	diagnostics                           voiceDiagnostics
	rx                                    map[string]handle
	deniedAt                              int64
	render                                sync.Mutex
	mic, listen, interrupted, txExhausted bool
	sender                                sync.Mutex
}

func (l *login) preflight(ctx context.Context, room, password string, reserve bool) (string, error) {
	if !store.ValidRoomID(room) || l.ctx.Err() != nil {
		return "", invalid
	}
	q := obj{"room": room, "voice_profile": group.VoiceProfile}
	if password != "" {
		q["password"] = password
	}
	if !reserve {
		return "", l.t.post(ctx, "/room/preflight", q, nil)
	}
	var entry string
	if e := l.t.post(ctx, "/room/reserve", q, &entry); e != nil {
		return "", e
	}
	if key(entry) == nil {
		return "", invalid
	}
	return entry, nil
}
func (l *login) admission(room, entry string, media roomMedia, notify eventSink) *admission {
	ctx, stop := context.WithCancelCause(l.ctx)
	return &admission{l: l, room: room, entry: entry, notify: notify, ctx: ctx, stop: stop,
		events: make(chan timedEvent, 32), save: make(chan savePoint), renew: make(chan struct{}, 1), expiry: make(chan struct{}, 1), media: media,
		links: map[string][]byte{}, reports: map[string]*report{}, pending: map[string]string{}, listen: true}
}
func (r *admission) address() obj { return obj{"room": r.room, "entry_id": r.entry} }
func (r *admission) start() {
	r.l.active.Store(r)
	stream, cancel := context.WithCancel(r.l.ctx)
	r.streamCancel = cancel
	r.wg.Go(func() {
		err := readEvents(stream, r.l.t, "/room/events", r.address(), func(e group.Event) error {
			select {
			case <-r.ctx.Done():
				return nil
			case r.events <- timedEvent{e, ticks()}:
				return nil
			default:
				return failure("ROOM_STREAM_OVERFLOW")
			}
		})
		r.stop(err)
	})
	r.wg.Go(r.logVoice)
	r.wg.Go(r.heartbeat)
	r.wg.Go(r.watchExpiry)
	r.wg.Go(r.permits)
	r.wg.Go(r.loop)
}
func (r *admission) heartbeat() {
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()
	last := ticks()
	for {
		select {
		case <-r.ctx.Done():
			return
		case <-ticker.C:
			if ticks()-last >= 6000 {
				r.stop(noRoom)
				return
			}
			ctx, cancel := context.WithTimeout(r.ctx, 1750*time.Millisecond)
			err := r.l.t.post(ctx, "/room/heartbeat", r.address(), nil)
			cancel()
			if err == nil {
				last = ticks()
			} else if !transient(err) || ticks()-last >= 5000 {
				r.stop(err)
				return
			}
		}
	}
}
func (r *admission) release(ctx context.Context) error {
	var reply struct {
		Entry    string `cbor:"entry_id"`
		Released string `cbor:"released"`
	}
	e := r.l.t.post(ctx, "/room/leave", r.address(), &reply)
	if transient(e) && ctx.Err() == nil {
		e = r.l.t.post(ctx, "/room/leave", r.address(), &reply)
	}
	if e != nil {
		return e
	}
	if reply.Entry != r.entry || reply.Released != "admission" && reply.Released != "reservation" && reply.Released != "absent" {
		return changed
	}
	return nil
}
func (r *admission) leave(ctx context.Context) error {
	r.released.Do(func() {
		r.l.active.CompareAndSwap(r, nil)
		r.stop(context.Canceled)
		r.gate.Lock()
		if r.voice != nil {
			abiRevoke(r.voice)
		}
		r.live = nil
		r.grant, r.grace = 0, 0
		r.mic = false
		r.gate.Unlock()
		// Keep the subscription until the removal transaction has identified the
		// exact entry, even if an application turned formal while cancelling.
		r.leaveError = r.release(ctx)
		r.streamCancel()
		r.wg.Wait()
		if r.media != nil {
			r.media.close()
		}
		if r.files != nil {
			r.files.close()
		}
		r.gate.Lock()
		if r.voice != nil {
			abiRevoke(r.voice)
			r.unbind()
			abiRelease(r.voice)
			r.voice = nil
		}
		r.gate.Unlock()
		_ = r.l.t.core.run(roomLeave)
	})
	return r.leaveError
}
func (r *admission) loop() {
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for r.ctx.Err() == nil {
		var err error
		select {
		case <-r.ctx.Done():
			return
		case ev := <-r.events:
			err = r.receive(ev)
		case <-ticker.C:
			if r.current == nil {
				continue
			}
			err = r.reportWaiting()
		case <-r.l.trustChanged:
			if !r.entered {
				continue
			}
			err = r.updateTrust()
		case p := <-r.save:
			p.done <- r.requireSave(p)
			continue
		}
		if err == nil && r.next != nil && r.ctx.Err() == nil && !r.awaitingRemoval() {
			err = r.progress()
		}
		if err != nil {
			r.stop(err)
			return
		}
		r.publish()
	}
}
func (r *admission) receive(item timedEvent) error {
	e := item.event
	if e.Kind != "state" && r.awaitingRemoval() {
		// Ignore old in-flight media, chat and candidate work. A state
		// must retire the old roster before anything can resume.
		return nil
	}
	switch e.Kind {
	case "state":
		return r.apply(e.State, item.received)
	case "pair":
		if r.current == nil || !bytes.Equal(e.Session, r.current.Session) || key(e.Round) == nil {
			return invalid
		}
		if r.next == nil || e.Round != r.next.name {
			return nil
		}
		if err := r.exchangePair(r.next, e); err != nil {
			return r.failedCandidate(err)
		}
		return nil
	case "switch":
		fingerprint := string(digest(pack(e)))
		if _, seen := r.decisions[fingerprint]; seen {
			return nil
		}
		if err := r.switchTo(e, item.received); err != nil {
			return err
		}
		if r.decisions == nil {
			r.decisions = make(map[string]struct{})
		}
		r.decisions[fingerprint] = struct{}{}
		return nil
	case "chat":
		return r.openMessage(e)
	}
	return invalid
}
func (r *admission) authorized(p store.Place) (peer, bool) {
	if r.withdrawn(p.Entry) {
		return peer{}, false
	}
	d := r.l.auth.Load()
	v, state := d.lookup(p.Account, p.Device)
	if p.Entry == r.entry {
		return v, state != "unavailable" && bytes.Equal(v.bundle, r.l.own.bundle())
	}
	return v, state == "trusted" && (r.links[p.Entry] == nil || bytes.Equal(v.bundle, r.links[p.Entry])) && r.pending[p.Entry] == ""
}
func (r *admission) checkFormal(s *group.State) error {
	if find(s.Members, r.entry) != nil {
		for _, p := range s.Members {
			if _, ok := r.authorized(p); !ok {
				if r.entered {
					_ = r.l.t.core.run(removeEntry, key(p.Entry))
				}
				return changed
			}
		}
	}
	return nil
}
func (r *admission) authorize() error {
	if e := r.l.t.core.run(authBegin); e != nil {
		return e
	}
	n := r.l.auth.Load().remaining()
	if n <= 0 {
		return stale
	}
	return r.l.t.core.run(authFinish, scalar(uint64(n)))
}
func (r *admission) updateTrust() error {
	r.rearmExpiry()
	if r.awaitingRemoval() {
		return nil
	}
	if e := r.checkFormal(r.current); e != nil {
		return e
	}
	if e := r.authorize(); e != nil {
		return e
	}
	if r.next != nil && !r.trustsCandidate(r.next) {
		if e := r.failedCandidate(changed); e != nil {
			return e
		}
	}
	return r.reportWaiting()
}
func (r *admission) clearActive() error {
	r.gate.Lock()
	defer r.gate.Unlock()
	if r.live == nil {
		return nil
	}
	r.retired = r.live.name
	r.unbind()
	r.live = nil
	r.mic = false
	r.prior = ""
	r.grant, r.grace = 0, 0
	r.rotation = nil
	r.audio = nil
	r.revision++
	r.replacing = nil
	r.suspended = false
	r.deniedAt = 0
	if r.voice != nil {
		abiIntent(r.voice, false, r.listen && !r.interrupted)
	}
	if r.media != nil {
		r.media.mute(true)
	}
	return r.l.t.core.run(retire)
}
func (r *admission) apply(s *group.State, received int64) error {
	target, e := validateState(s, r.entry, r.l.own)
	if e != nil {
		return e
	}
	if r.awaitingRemoval() {
		if s.Active != "" {
			return nil
		}
		for _, m := range s.Members {
			if r.withdrawn(m.Entry) {
				return nil
			}
		}
	}
	old := r.current
	formal := find(s.Members, r.entry) != nil
	if old != nil && !bytes.Equal(old.Session, s.Session) {
		if formal || find(old.Members, r.entry) != nil || old.CandidateKind != "" && old.CandidateKind != "add" || r.next != nil && r.next.checked {
			return changed
		}
		if r.entered {
			if e = r.l.t.core.run(roomLeave); e != nil {
				return e
			}
		}
		r.current = nil
		old = nil
		r.entered = false
		r.next = nil
		r.decisions = nil
		r.links = map[string][]byte{}
		r.pending = map[string]string{}
	}
	if old == nil && formal {
		return changed
	}
	if old != nil {
		wasFormal := find(old.Members, r.entry) != nil
		if formal != wasFormal || s.Revision < old.Revision || s.Revision == old.Revision && !sameRoster(old.Members, s.Members) {
			return changed
		}
		if old.Active != "" && s.Active == old.Active && (!bytes.Equal(s.Hash, old.Hash) || old.Revision != s.Revision) {
			return changed
		}
		for _, p := range s.Members {
			last := find(old.Members, p.Entry)
			if last == nil && formal || last != nil && !samePlace(*last, p) {
				return changed
			}
		}
		for _, w := range old.Waiting {
			for _, next := range s.Waiting {
				if next.Entry == w.Entry && !samePlace(w.Place, next.Place) {
					return changed
				}
			}
		}
		if r.next != nil && r.next.name != s.Candidate {
			r.abandon()
		}
		for _, p := range old.Members {
			if find(s.Members, p.Entry) == nil {
				for _, w := range s.Waiting {
					if w.Entry == p.Entry {
						return changed
					}
				}
				delete(r.links, p.Entry)
				if r.entered {
					if e = r.l.t.core.run(removeEntry, key(p.Entry)); e != nil {
						return e
					}
				}
			}
		}
	}
	if old == nil || old.Revision != s.Revision {
		r.reports = map[string]*report{}
	}
	if s.Active == "" {
		if e = r.clearActive(); e != nil {
			return e
		}
	} else {
		r.gate.Lock()
		match := r.live != nil && r.live.name == s.Active && bytes.Equal(s.Hash, r.live.hash) && sameRoster(r.live.members, s.Members)
		r.gate.Unlock()
		if !match {
			return changed
		}
	}
	if !r.entered {
		if e = r.l.t.core.run(roomEnter, []byte(r.room), s.Session, key(r.entry), r.l.own.bundle()); e != nil {
			return e
		}
		r.entered = true
		if e = r.authorize(); e != nil {
			return e
		}
	}
	r.current = s
	r.view.Store(orderedSnapshot(s, received, r.view.Load(), r.entry))
	r.pruneReports(s, formal)
	if e = r.checkFormal(s); e != nil {
		return e
	}
	if formal && r.media != nil {
		r.media.roster(s.Members)
	}
	if e = r.reportWaiting(); e != nil {
		return e
	}
	if len(target) > 0 {
		if r.next != nil {
			if !r.next.preparing(s, target) {
				return changed
			}
		} else {
			r.next = newCandidate(s, target)
		}
	}
	return nil
}
func (r *admission) switchTo(e group.Event, received int64) error {
	c := r.next
	if !validSwitch(r.current, c, e) || !r.trustsCandidate(c) {
		return changed
	}
	r.gate.Lock()
	if r.ctx.Err() != nil || r.live == nil && e.Base != "" || r.live != nil && r.live.name != e.Base {
		r.gate.Unlock()
		return changed
	}
	err := r.activateRound(c, e, received)
	r.gate.Unlock()
	if err != nil {
		return err
	}
	if e.Base != "" {
		r.retired = e.Base
	}
	for entry, p := range c.peers {
		r.links[entry] = p.bundle
	}
	r.next = nil
	s := &group.State{VoiceProfile: group.VoiceProfile, Session: e.Session, Revision: e.Revision, Members: e.Members, Active: e.Round, Hash: e.Hash, Waiting: []group.WaitingEntry{}}
	if e.Revision == r.current.Revision {
		s.Waiting = r.current.Waiting
		// A pure key switch is not a new waiting-time observation.
		received = r.view.Load().received
	} else {
		r.reports = map[string]*report{}
	}
	r.current = s
	r.view.Store(newSnapshot(s, received, r.view.Load()))
	r.wakePermit()
	if r.media != nil {
		r.media.roster(s.Members)
		if !r.mediaStarted {
			r.mediaStarted = true
			r.wg.Go(func() {
				if e := r.media.start(r.ctx, r); e != nil {
					r.stop(e)
				}
			})
		}
	}
	if r.files != nil {
		r.files.activated()
	}
	return nil
}
