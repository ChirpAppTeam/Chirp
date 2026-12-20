//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"sync/atomic"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type replacement struct {
	sent   atomic.Bool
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

// Only use the union for deciding whether the transport should keep
// reading. The actual packet must be checked against its own source.
func (r *admission) receiveDeadlines() (current, previous int64) {
	if !r.authorizedRound() {
		return 0, 0
	}
	now := ticks()
	cap := min(r.live.deadline, now+r.l.auth.Load().remaining())
	if r.grant > 0 {
		cap = min(cap, r.grant)
	}
	if cap <= now {
		return 0, 0
	}
	if !r.suspended || r.receiveOnly {
		current = min(r.grant, cap)
	}
	if r.grace > now && !r.suspended {
		previous = min(r.grace, cap)
	}
	return
}

func (r *admission) playbackDeadline() int64 {
	current, previous := r.receiveDeadlines()
	return max(current, previous)
}

func (r *admission) authorizedRound() bool {
	if r.ctx.Err() != nil || r.live == nil || r.deniedAt != 0 || ticks() >= r.live.deadline {
		return false
	}
	return r.trustsRoster(r.live.members, r.live.peers)
}
func (r *admission) intent(groupID, op string, enable bool) error {
	if op == "forceMute" || enable && (op == "mute" || op == "interrupt") {
		r.muting.Add(1)
		defer r.muting.Add(-1)
	}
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

// Sample the actual controls under gate, through the irreversible 64/75
// call. A preference alone cannot establish either transmission or receipt.
func (r *admission) localAudio() byte {
	if r.interrupted || !r.allowed() || r.media != nil && !r.media.available() {
		return 0
	}
	return 1 + flag(r.mic) + 2*flag(r.listen)
}

func (r *admission) shouldSend() bool {
	return r.wantMic && !r.forcedMute && !r.interrupted && !r.txExhausted && r.allowed() &&
		(r.media == nil || r.media.available())
}

// Caller holds gate. Never restore from a permit request's old audio report.
func (r *admission) applyIntent() error {
	r.mic = r.shouldSend()
	if r.voice != nil && abiIntent(r.voice, r.mic, r.listen && !r.interrupted) != frameOK {
		r.stop(nativeError)
		return nativeError
	}
	if r.media != nil {
		r.media.mute(!r.mic)
	}
	return nil
}

// One worker per live round, one ticket at a time. All scheduling state is
// protected by gate. A cancelled worker never owns a later round's wakeup.
type permitLoop struct {
	cancel            context.CancelFunc
	wakeup            chan struct{}
	next              time.Duration
	quick             int
	sequence          uint64
	inFlight, waiting bool
}

func (p *permitLoop) wake() {
	if p == nil || p.quick != 0 {
		return
	}
	select {
	case p.wakeup <- struct{}{}:
	default:
	}
}

func (r *admission) wakePermit() {
	r.gate.Lock()
	r.renewals.wake()
	r.gate.Unlock()
}

func (r *admission) cancelRenewals() {
	if p := r.renewals; p != nil {
		r.renewals = nil
		p.cancel()
	}
}

func (r *admission) startRenewals() {
	ctx, cancel := context.WithCancel(r.ctx)
	p := &permitLoop{cancel: cancel, wakeup: make(chan struct{}, 1)}
	if r.live.continuous && len(r.live.members) > 1 {
		p.quick = 4
	}
	r.renewals = p
	r.wg.Go(func() { r.permits(ctx, p) })
}

// Avoid letting a routine refresh race the imminent accept. Join one
// outstanding request, or advance one refresh if it falls within a 300 ms
// exchange or the grant has less than that plus one refresh left.
func (r *admission) beforeAccept(c *candidate) bool {
	p := r.renewals
	if p == nil || r.suspended {
		return false
	}
	now := continuousTime()
	if c.early != 0 {
		if p.waiting && now < c.early {
			return true
		}
		if r.grant > 0 && r.grant <= now.Milliseconds()+1000 {
			// Leave the regular retry and expiry timers in charge.
			p.waiting = true
			return true
		}
		p.waiting = false
		r.preflight = nil
		return false
	}
	if !p.inFlight && p.next > now+300*time.Millisecond && r.grant > now.Milliseconds()+1300 {
		return false
	}
	// A stalled in-flight request must not use up a healthy old lease
	// before the confirmation can even be sent.
	p.waiting = true
	c.early = now + 300*time.Millisecond
	r.preflight = time.After(300 * time.Millisecond)
	if !p.inFlight {
		p.wake()
	}
	return true
}

func (p *permitLoop) schedule(start, done time.Duration, err error, evidence int64) {
	if p.quick > 1 && err == nil {
		p.quick--
		p.next = max(done, start+time.Duration(4-p.quick)*100*time.Millisecond)
		return
	}
	// When two peers exchange arrival order, two consecutive replies
	// can repeat the same echo. The next 1 s tick can then coincide with
	// the 3 s proof deadline. Move that regular request forward once,
	// leaving one RTT. Never change the proof or add a fifth fast request.
	p.next = max(done+150*time.Millisecond, start+time.Second)
	if p.quick == 0 && err == nil && evidence > 0 {
		at := time.Duration(evidence)*time.Millisecond - 300*time.Millisecond
		if at > done {
			p.next = min(p.next, max(done+150*time.Millisecond, at))
		}
	}
	p.quick = 0
}

func (r *admission) nextEvidenceExpiry() int64 {
	end := r.security.expires
	for _, a := range r.audio {
		if a.code != 0 && (end == 0 || a.until < end) {
			end = a.until
		}
	}
	return end
}

func (r *admission) permits(ctx context.Context, loop *permitLoop) {
	timer := time.NewTimer(0)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		case <-loop.wakeup:
		}
		r.gate.Lock()
		if r.renewals != loop || ctx.Err() != nil {
			r.gate.Unlock()
			return
		}
		if delay := loop.next - continuousTime(); loop.quick > 0 && delay > 0 {
			timer.Reset(delay)
			r.gate.Unlock()
			continue
		}
		loop.sequence++
		loop.inFlight = true
		start := continuousTime()
		err := r.renewPermit(ctx, loop, loop.sequence, start.Milliseconds())
		loop.inFlight = false
		if r.renewals != loop || ctx.Err() != nil {
			r.gate.Unlock()
			return
		}
		if err != nil && !transient(err) {
			r.stop(err)
			r.gate.Unlock()
			return
		}
		loop.schedule(start, continuousTime(), err, r.nextEvidenceExpiry())
		timer.Reset(loop.next - continuousTime())
		if loop.waiting {
			loop.waiting = false
			select {
			case r.resume <- struct{}{}:
			default:
			}
		}
		r.gate.Unlock()
		r.requestView()
	}
}

// Enter and return with gate held. Only the HTTP exchange runs unlocked.
func (r *admission) renewPermit(ctx context.Context, loop *permitLoop, sequence uint64, start int64) error {
	a := r.live
	if _, err := r.timeLeft(); err != nil {
		return err
	}
	if _, err := r.syncLocalMask(); err != nil {
		return err
	}
	state := r.localAudio()
	data, e := r.l.t.core.call(permitBegin, key(a.name), []byte{state})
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
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	var p permit
	r.gate.Unlock()
	e = r.l.t.post(ctx, "/room/group/permit", q, &p)
	r.gate.Lock()
	return r.finishPermit(loop, sequence, a, start, token, p, e)
}

func (r *admission) obsolete(loop *permitLoop, sequence uint64, a *activeRound) bool {
	return r.ctx.Err() != nil || a != r.live || r.suspended || loop != r.renewals || !loop.inFlight || loop.sequence != sequence
}

func (r *admission) finishPermit(loop *permitLoop, sequence uint64, a *activeRound, start int64, token []byte, p permit, e error) error {
	if r.obsolete(loop, sequence, a) {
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
			if expected == nil || !expected.sent.Load() || !r.authorizedRound() || !r.trustsRoster(expected.roster, expected.peers) || !errors.As(e, &se) || unpack(se.wire, &next) != nil || next.Code != "ROUND_REPLACED" ||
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
		!validTrustBoxes(p.TrustBoxes, len(a.members)-1, true) || p.Boxes == nil || len(p.Boxes) != len(a.members)-1 || !p.Rotation.valid(a.name, len(a.members)) {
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
	if fields(result, &reports, &flag, &reserved) != nil || flag || len(reserved) != 0 || len(reports) != len(a.members)-1 {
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
	r.grant = until
	r.audio = audio
	if err := r.sampleSecurity(); err != nil {
		return err
	}
	r.rotation = &rotationSample{rotation: p.Rotation, requested: start, expires: until}
	r.revision++
	if r.mic != r.shouldSend() {
		return r.applyIntent()
	}
	return nil
}
