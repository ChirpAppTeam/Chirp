//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
)

func (r *admission) identityRows(c *candidate) [][][]byte {
	rows := make([][][]byte, 0, len(c.roster))
	for _, p := range c.roster {
		hash := c.peers[p.Entry].Hash
		if p.Entry == r.entry {
			hash = r.l.own.fingerprint()
		}
		rows = append(rows, [][]byte{key(p.Entry), key(p.Account), p.Device, hash})
	}
	return rows
}

// Check the authenticated roster, including the frozen certificates. The
// attachment audience and the relay's display reason cannot establish this.
func (r *admission) sameBase(c *candidate) bool {
	a := r.live
	return a != nil && a.name == c.base && a.rosterRevision == c.revision && bytes.Equal(a.session, c.session) &&
		bytes.Equal(a.hash, r.current.Hash) && sameRoster(a.members, c.roster) && r.authorizedRound() &&
		bytes.Equal(a.scopeHash, c.scopeHash) && bytes.Equal(a.scopeHash, r.scopeHash(c.session, c.revision, r.identityRows(c)))
}

func validRotationBoxes(boxes [][]byte, n int) bool {
	if boxes == nil || len(boxes) != n {
		return false
	}
	for _, b := range boxes {
		if len(b) != 35 {
			return false
		}
	}
	return true
}

func (r *admission) checkInit(c *candidate, init *group.RotateInit) (*rotationSample, error) {
	if init == nil || init.Entry != r.entry || len(init.Challenge) != 32 || !bytes.Equal(init.Challenge, c.challenge) ||
		!validRotationBoxes(init.RotateBoxes, len(c.roster)-1) || c.body == nil || !r.sameBase(c) {
		return nil, changed
	}
	g := init.Grant
	if g == nil {
		return nil, nil
	}
	var info rotation
	if g.TTLMS < 1 || g.TTLMS > 3000 || g.RefreshMS != 1000 || unpack(pack(g.Rotation), &info) != nil ||
		info.Reason != "scheduled_rotation" || !info.valid(c.name, len(c.roster)) {
		return nil, invalid
	}
	return &rotationSample{rotation: info, requested: c.tA.Milliseconds()}, nil
}

type firstPermit struct {
	grant, proof int64
	audio        map[string]audioStatus
}

// All ages refer to the first 68 return. Never use the activation return,
// a retry, or the waiting-list sample as an origin for these deadlines.
func rotationInit(c *candidate, init *group.RotateInit, received, h time.Duration, capMS int64, continuous bool) ([]byte, error) {
	if c.tQ <= 0 || c.tQ > c.tA || c.tA > received || received > h || h-c.tQ > 120*time.Second || capMS <= 0 || capMS > 3000 {
		return nil, stale
	}
	var grant []int64
	if g := init.Grant; g != nil {
		grant = []int64{g.TTLMS, g.RefreshMS}
	}
	age := func(t time.Duration) int64 { return (h - t + time.Millisecond - 1).Milliseconds() }
	return array(key(init.Entry), init.Challenge, init.RotateBoxes, grant, age(c.tQ), age(c.tA), age(received), capMS, flag(continuous)), nil
}

func (r *admission) rotate(c *candidate, init *group.RotateInit, received, h time.Duration, capMS, grace int64) (firstPermit, error) {
	var p firstPermit
	continuous := r.allowed() && !r.txExhausted
	body, err := rotationInit(c, init, received, h, capMS, continuous)
	if err != nil {
		return p, err
	}
	raw, err := r.l.t.core.call(rotateActivate, c.round, c.hash, c.tags, scalar(uint64(grace)), body)
	if err != nil {
		return p, err
	}
	var grant, proof int64
	var states []*int
	if fields(raw, &grant, &proof, &states) != nil || states == nil || len(states) != len(c.roster)-1 ||
		grant < 0 || grant > capMS || proof < 0 || proof > min(1000, grant) {
		return p, invalid
	}
	if grant != 0 {
		g := init.Grant
		if !continuous || g == nil || grant <= g.RefreshMS || grant > g.TTLMS {
			return p, invalid
		}
		p.grant = min(h.Milliseconds()+grant, c.tA.Milliseconds()+g.TTLMS, c.end)
		if ticks() >= p.grant {
			return p, stale
		}
	}
	if proof != 0 {
		p.proof = min(h.Milliseconds()+proof, c.tQ.Milliseconds()+5000, received.Milliseconds()+1000, p.grant)
	}
	p.audio = make(map[string]audioStatus, len(states))
	for _, m := range c.roster {
		if m.Entry == r.entry {
			continue
		}
		state := states[0]
		states = states[1:]
		if state != nil {
			if proof == 0 || *state < 1 || *state > 4 {
				return p, invalid
			}
			p.audio[m.Entry] = audioStatus{*state, p.proof}
		}
	}
	return p, nil
}

type receiveBinding struct {
	alias string
	track uint64
}

// The old receiver must be the same authenticated direction on the same
// track. A resubscription or newly admitted peer has no previous binding.
func (r *admission) previousDirection(peer string) bool {
	prior, ok := r.previousPeers[peer]
	return ok && (r.media == nil || prior.track != 0 && prior.track == r.media.trackID(peer, prior.alias))
}

// Caller holds gate from final authorization through the security decision
// and snapshot swap. A callback cannot race the native installation.
func (r *admission) activateRound(c *candidate, e group.Event, received time.Duration) error {
	if r.deniedAt != 0 || !r.trustsRoster(e.Members, c.peers) || !r.trustsCandidate(c) {
		return denied
	}
	if _, err := r.timeLeft(); err != nil {
		return err
	}
	var rotation *rotationSample
	var err error
	if c.kind == "rotate" {
		rotation, err = r.checkInit(c, e.RotateInit)
		if err != nil {
			return err
		}
	}
	core := r.l.t.core
	if err = r.setCandidateTrustLocked(c); err != nil {
		return err
	}
	if err = core.run(switchBegin, c.round); err != nil {
		return err
	}
	h := continuousTime()
	now := h.Milliseconds()
	if received <= 0 || received > h || c.end <= now {
		return stale
	}
	if _, err = r.timeLeft(); err != nil {
		return err
	}
	end := min(c.end, now+r.l.auth.Load().remaining())
	ceil := (h + time.Millisecond - 1).Milliseconds()
	// Only previously bound peers can use the predecessor, even after an add.
	var grace int64
	r.grace, r.previousPeers = 0, nil
	if r.live != nil && len(r.rx) != 0 && e.OldReceiveMS > 0 && (!r.suspended || r.receiveOnly) {
		until := min(received.Milliseconds()+e.OldReceiveMS, r.grant, r.live.deadline, end)
		if until > ceil {
			grace = until - ceil
			r.grace = now + grace
			r.previousPeers = make(map[string]receiveBinding, len(r.rx))
			for _, m := range r.current.Members {
				if r.rx[m.Entry] == nil {
					continue
				}
				binding := receiveBinding{alias: m.Alias}
				if r.media != nil {
					binding.track = r.media.trackID(m.Entry, m.Alias)
				}
				r.previousPeers[m.Entry] = binding
			}
		}
	}
	r.cancelRenewals()
	var p firstPermit
	if c.kind == "rotate" {
		p, err = r.rotate(c, e.RotateInit, received, h, min(3000, end-ceil), grace)
		if err != nil {
			return err
		}
		if p.grant > 0 {
			rotation.expires = p.grant
		} else if rotation = r.rotation; rotation != nil {
			rotation.historical = true
		}
	} else if err = core.run(activate, c.round, c.hash, c.tags, scalar(uint64(grace))); err != nil {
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
	r.prior = e.Base
	r.txExhausted = false
	r.live = &activeRound{peers: c.peers, name: c.name, deadline: c.end, session: e.Session, hash: e.Hash,
		members: e.Members, audience: rosterHash(e.Members), rosterRevision: e.Revision, scopeHash: c.scopeHash, continuous: p.grant > 0}
	r.replacing = nil
	r.suspended, r.receiveOnly = false, false
	r.grant, r.audio, r.rotation = p.grant, p.audio, rotation
	r.revision++
	r.delivery++
	if c.revision != e.Revision {
		r.security.warning, r.security.waitUntil = 0, 0
	}
	if err = r.sampleSecurityAtSwitch(c.kind == "rotate", p.proof); err != nil {
		return err
	}
	if _, err = r.timeLeft(); err != nil {
		return err
	}
	if p.grant == 0 || r.mic != r.shouldSend() {
		return r.applyIntent()
	}
	return nil
}
