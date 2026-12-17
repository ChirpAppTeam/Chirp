//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type replacement struct {
	peers  map[string]peer
	kind   string
	round  string
	hash   []byte
	roster []store.Place
}
type rotation struct {
	Number      uint64 `cbor:"number"`
	Reason      string `cbor:"reason"`
	Established int64  `cbor:"established_at_ms"`
	Switched    int64  `cbor:"switched_at_ms"`
	Server      int64  `cbor:"server_time_ms"`
	Interval    int64  `cbor:"interval_ms"`
	Remaining   int64  `cbor:"next_in_ms"`
	Members     int    `cbor:"members"`
	*group.RotationProgress
}

func (r rotation) valid(round string, count int) bool {
	first := r.Reason == "initial_connection" || r.Reason == "members_changed"
	if r.Number == 0 || r.Number > 1<<63-1 || count < 1 || count > 10 || (r.Number == 1) != first || !first && r.Reason != "scheduled_rotation" && r.Reason != "recovery" ||
		r.Established <= 0 || r.Established > r.Switched || r.Switched > r.Server || r.Server >= 253402300800000 || first && r.Established != r.Switched ||
		r.Interval < 1000 || r.Interval > 86400000 || r.Interval%1000 != 0 || r.Remaining < 0 || r.Remaining > r.Interval || r.Members != count {
		return false
	}
	if p := r.RotationProgress; p != nil {
		if p.CandidateKind == "add" {
			count++
		} else if p.CandidateKind != "rotate" {
			return false
		}
		if p.Base != round || key(p.Candidate) == nil || p.Candidate == round || p.TargetCount != count || count > 10 || p.Ready < 0 || p.Ready > count || p.Accepted < 0 || p.Accepted > p.Ready {
			return false
		}
		if p.VerifyReady {
			return p.Ready == count && (p.CandidateKind == "add" || r.Remaining == 0)
		}
		return p.Accepted == 0
	}
	return true
}

type permit struct {
	Session    []byte   `cbor:"session"`
	Entry      string   `cbor:"entry_id"`
	Round      string   `cbor:"round"`
	TTL        int64    `cbor:"ttl_ms"`
	Refresh    int64    `cbor:"refresh_ms"`
	Boxes      [][]byte `cbor:"audio_boxes"`
	TrustBoxes [][]byte `cbor:"trust_boxes"`
	Rotation   rotation `cbor:"rotation"`
}
type audioStatus struct {
	code  int
	until int64
}

func (r *admission) unbind() {
	if r.tx != nil {
		abiUnbind(r.tx)
		r.tx = nil
	}
	for _, b := range r.rx {
		abiUnbind(b)
	}
	r.rx = nil
}
func (r *admission) activateRound(c *candidate, e group.Event, received int64) error {
	if r.deniedAt != 0 || !r.trustsRoster(e.Members, c.peers) {
		return denied
	}
	if _, err := r.timeLeft(); err != nil {
		return err
	}
	core := r.l.t.core
	if err := r.setCandidateTrustLocked(c); err != nil {
		return err
	}
	if err := core.run(switchBegin, c.round); err != nil {
		return err
	}
	// Old receive is possible only for an already-bound peer. Do not
	// carry an earlier round's grace into another cutover.
	now := ticks()
	r.grace = 0
	if r.live != nil && len(r.rx) > 0 {
		r.grace = min(received+e.OldReceiveMS, r.grant, r.live.deadline, now+r.l.auth.Load().remaining())
	}
	grace := max(0, r.grace-now)
	if err := core.run(activate, c.round, c.hash, c.tags, scalar(uint64(grace))); err != nil {
		return err
	}
	if r.voice == nil {
		r.voice = core.voice()
		if r.voice == nil {
			return nativeError
		}
		r.diagnostics.nativeEpoch = r.l.t.log.epoch()
		abiDrops(r.voice, r.diagnostics.nativeEpoch != 0)
	}
	if r.tx == nil {
		r.tx = abiBind(r.voice, key(r.entry), true)
		if r.tx == nil {
			return nativeError
		}
	}
	if r.rx == nil {
		r.rx = map[string]handle{}
	}
	for _, m := range e.Members {
		if m.Entry == r.entry || r.rx[m.Entry] != nil {
			continue
		}
		b := abiBind(r.voice, key(m.Entry), false)
		if b == nil {
			return nativeError
		}
		r.rx[m.Entry] = b
	}
	// Retain an estimate solely for presentation during a same-roster
	// cutover. No permit, countdown or report can carry to the new round.
	if c.kind == "rotate" && r.live != nil && sameRoster(r.live.members, e.Members) && r.rotation != nil {
		r.rotation.historical = true
	} else {
		r.rotation = nil
	}
	r.prior = e.Base
	r.txExhausted = false
	r.live = &activeRound{peers: c.peers, name: c.name, deadline: c.end, session: e.Session, hash: e.Hash,
		members: e.Members, audience: rosterHash(e.Members), rosterRevision: e.Revision, scopeHash: c.scopeHash}
	r.replacing = nil
	r.suspended = false
	r.grant = 0
	r.rearmExpiry()
	r.audio = nil
	r.revision++
	if err := r.applyIntent(); err != nil {
		return err
	}
	if c.revision != e.Revision {
		r.security.warning, r.security.waitUntil = 0, 0
	}
	return r.sampleSecurity()
}
func (r *admission) allowed() bool {
	return !r.suspended && ticks() < r.grant && r.authorizedRound()
}

// A local unmute during the first-permit gap is only intent. The recorder
// and the final frame handoff each still require the new sending permit.
func (r *admission) canPrepareMic() bool {
	if r.interrupted || r.txExhausted || r.forcedMute {
		return false
	}
	return r.allowed() || !r.suspended && r.prior != "" && r.grant == 0 && r.playbackDeadline() > ticks()
}

// While a verified switch is in flight, receive can outlive the old
// sender. Only the native binding knows which packet belongs to which
// round and whether the individual direction is still authorized.
func (r *admission) playbackDeadline() int64 {
	until := r.grace
	if !r.suspended {
		until = max(until, r.grant)
	}
	if until <= ticks() || !r.authorizedRound() {
		return 0
	}
	return min(until, r.live.deadline, ticks()+r.l.auth.Load().remaining())
}

func (r *admission) authorizedRound() bool {
	if r.ctx.Err() != nil || r.live == nil || r.deniedAt != 0 || ticks() >= r.live.deadline {
		return false
	}
	return r.trustsRoster(r.live.members, r.live.peers)
}
func (r *admission) intent(groupID, op string, enable bool) error {
	r.gate.Lock()
	defer r.gate.Unlock()
	if r.ctx.Err() != nil {
		return noRoom
	}
	switch op {
	case "forceMute":
		// Reject even an unmute already on its way from the desktop.
		// The desktop acknowledges the stop with the existing mute command.
		r.wantMic, r.forcedMute = false, true
	case "mute":
		if enable {
			r.forcedMute = false
		} else {
			if !r.canPrepareMic() || r.live.name != groupID {
				return noPermit
			}
			if r.media != nil && !r.media.available() {
				return noPermit
			}
		}
		r.wantMic = !enable
	case "listening":
		if r.media != nil && r.listen != enable {
			r.media.resetReception()
		}
		r.listen = enable
	case "interrupt":
		if r.media != nil && r.interrupted != enable {
			r.media.resetReception()
		}
		r.interrupted = enable
		if enable {
			r.wantMic = false
		}
	default:
		return invalid
	}
	r.revision++
	return r.applyIntent()
}

// Caller holds gate. A switch, suspension or retirement disables the
// sender without discarding the choice. Never restore from a permit request's
// old audio report: a mute can arrive while that request is in flight.
func (r *admission) applyIntent() error {
	canSend := r.wantMic && !r.interrupted && !r.txExhausted && r.allowed()
	r.mic = canSend && (r.media == nil || r.media.available())
	if r.voice != nil && abiIntent(r.voice, r.mic, r.listen && !r.interrupted) != frameOK {
		r.stop(nativeError)
		return nativeError
	}
	if r.media != nil {
		r.media.mute(!r.mic)
	}
	return nil
}
func (r *admission) wakePermit() {
	select {
	case r.renew <- struct{}{}:
	default:
	}
}
func (r *admission) permits() {
	timer := time.NewTimer(time.Second)
	defer timer.Stop()
	for {
		select {
		case <-r.ctx.Done():
			return
		case <-timer.C:
		case <-r.renew:
		}
		start := ticks()
		if err := r.renewPermit(); err != nil {
			if !transient(err) {
				r.stop(err)
				return
			}
		}
		timer.Reset(time.Duration(max(150, 1000-(ticks()-start))) * time.Millisecond)
		r.requestView()
	}
}
func (r *admission) renewPermit() error {
	r.gate.Lock()
	a := r.live
	if a == nil || r.suspended || r.ctx.Err() != nil {
		r.gate.Unlock()
		return nil
	}
	if _, err := r.timeLeft(); err != nil {
		r.gate.Unlock()
		return err
	}
	if _, err := r.syncLocalMask(); err != nil {
		r.gate.Unlock()
		return err
	}
	state := byte(0)
	if !r.interrupted {
		state = 1 + flag(r.mic) + 2*flag(r.listen)
	}
	start := ticks()
	data, e := r.l.t.core.call(permitBegin, key(a.name), []byte{state})
	r.gate.Unlock()
	if e != nil {
		return e
	}
	var token []byte
	var boxes, trust [][]byte
	if fields(data, &token, &boxes, &trust) != nil || trust == nil || len(trust) != len(boxes) || len(token) != 32 || boxes == nil || len(boxes) != len(a.members)-1 {
		return invalid
	}
	defer clear(token)
	defer clear(data)
	for _, box := range trust {
		if len(box) != 42 || binary.BigEndian.Uint64(box) == 0 {
			return invalid
		}
	}
	q := group.ReportRequest{Request: group.Request{Room: r.room, Entry: r.entry, Round: a.name, Session: a.session, AudioBoxes: &boxes}, TrustBoxes: trust}
	ctx, cancel := context.WithTimeout(r.ctx, 3*time.Second)
	defer cancel()
	var p permit
	r.gate.Lock()
	current := a == r.live && !r.suspended && r.authorizedRound()
	r.gate.Unlock()
	if !current {
		return nil
	}
	e = r.l.t.post(ctx, "/room/group/permit", q, &p)
	r.gate.Lock()
	defer r.gate.Unlock()
	if r.ctx.Err() != nil || a != r.live || r.suspended {
		return nil
	}
	if _, err := r.timeLeft(); err != nil {
		return err
	}
	if e != nil {
		if status(e, 409) {
			var se *serviceError
			var next group.RoundReplaced
			expected := r.replacing
			if expected == nil || !r.authorizedRound() || !r.trustsRoster(expected.roster, expected.peers) || !errors.As(e, &se) || unpack(se.wire, &next) != nil || next.Code != "ROUND_REPLACED" ||
				!bytes.Equal(next.Session, a.session) || next.Entry != r.entry || next.Round != a.name || next.Replacement != expected.round || !bytes.Equal(next.Hash, expected.hash) {
				return invalid
			}
			return r.suspendSending(true)
		}
		if status(e, 403) && errors.Is(e, denied) {
			r.deniedAt = ticks()
			if err := r.suspendSending(false); err != nil {
				return err
			}
			r.wg.Go(func() { r.requireReplacement(a, false) })
			return nil
		}
		if status(e, 429) && errors.Is(e, busy) || transient(e) && !errors.As(e, new(*serviceError)) {
			return offline
		}
		return invalid
	}
	if _, err := r.syncLocalMask(); err != nil {
		return err
	}
	if !bytes.Equal(p.Session, a.session) || p.Entry != r.entry || p.Round != a.name || p.TTL < 1 || p.TTL > 3000 || p.Refresh != 1000 ||
		!validTrustBoxes(p.TrustBoxes, len(boxes), true) || p.Boxes == nil || len(p.Boxes) != len(boxes) || !p.Rotation.valid(a.name, len(a.members)) {
		return invalid
	}
	for _, box := range p.Boxes {
		if box != nil && len(box) != 37 {
			return invalid
		}
	}
	now := ticks()
	until := min(start+p.TTL, a.deadline, now+r.l.auth.Load().remaining())
	if now >= until {
		return offline
	}
	result, e := r.l.t.core.call(permitFinish, key(a.name), token, scalar(uint64(p.TTL)), scalar(uint64(p.Refresh)), pack(p.Boxes), pack(p.TrustBoxes))
	if e != nil {
		if e != nativeError && ticks() >= until {
			return offline
		}
		return e
	}
	var reports [][]int64
	var flag bool
	var reserved []any
	if fields(result, &reports, &flag, &reserved) != nil || flag || len(reserved) != 0 || len(reports) != len(boxes) {
		return invalid
	}
	audio := map[string]audioStatus{}
	for _, m := range a.members {
		if m.Entry == r.entry {
			continue
		}
		row := reports[0]
		reports = reports[1:]
		if row == nil {
			continue
		}
		if len(row) != 2 || row[0] < 0 || row[0] > 4 || row[1] < 0 || row[1] > 3000 {
			return invalid
		}
		audio[m.Entry] = audioStatus{int(row[0]), min(until, now+row[1])}
	}
	if !r.authorizedRound() || ticks() >= until {
		return stale
	}
	if err := r.sampleSecurity(); err != nil {
		return err
	}
	r.grant = until
	r.rearmExpiry()
	r.audio = audio
	r.rotation = &rotationSample{rotation: p.Rotation, requested: start, expires: until}
	r.revision++
	if r.wantMic && !r.mic {
		return r.applyIntent()
	}
	return nil
}
