//go:build windows || (darwin && cgo && chirp_native)

package main

import "time"

func ticks() int64 { return continuousTime().Milliseconds() }

// A lease is a hard deadline, including while permit, heartbeat, file or
// group requests are outstanding. The independent native clock is the last
// line of enforcement for each individual protected direction. Caller holds gate.
func (r *admission) timeLeft() (int64, error) {
	left := r.l.auth.Load().remaining()
	if left <= 0 {
		return 0, stale
	}
	now := ticks()
	if r.live != nil {
		end := r.live.deadline
		if r.grant > 0 {
			end = min(end, r.grant)
		}
		if end <= now {
			return 0, failure("GROUP_LEASE_EXPIRED")
		}
		left = min(left, end-now)
	}
	if r.deniedAt != 0 {
		if now-r.deniedAt >= 3000 {
			return 0, denied
		}
		left = min(left, r.deniedAt+3000-now)
	}
	return left, nil
}

func (r *admission) rearmExpiry() {
	select {
	case r.expiry <- struct{}{}:
	default:
	}
}

func (r *admission) watchExpiry() {
	timer := time.NewTimer(0)
	defer timer.Stop()
	for {
		select {
		case <-r.ctx.Done():
			return
		case <-timer.C:
		case <-r.expiry:
		}
		r.gate.Lock()
		left, err := r.timeLeft()
		now := ticks()
		refresh := r.security.expires > 0 && r.security.expires <= now
		if refresh {
			r.security.setExpiry(now)
		}
		if r.security.expires > now {
			left = min(left, r.security.expires-now)
		}
		for peer, a := range r.audio {
			if a.until <= now {
				delete(r.audio, peer)
				refresh = true
			} else {
				left = min(left, a.until-now)
			}
		}
		if r.grace > now {
			left = min(left, r.grace-now)
		} else if r.grace > 0 {
			r.grace, r.previousPeers = 0, nil
			refresh = true
		}
		if refresh {
			r.revision++
		}
		if err != nil {
			r.stop(err)
		}
		r.gate.Unlock()
		if err != nil {
			return
		}
		if refresh {
			r.requestView()
		}
		// Also notice changes to the signed authorization's wall-clock
		// bound, including after returning from system sleep.
		timer.Reset(time.Duration(min(1000, left)) * time.Millisecond)
	}
}

// Keep the original grant as the expiry bound, even when it can no longer
// authorize sending. A 403 never keeps a receive path open. Caller holds gate.
func (r *admission) suspendSending(keep bool) error {
	r.cancelRenewals()
	r.suspended, r.receiveOnly = true, keep
	r.grace, r.previousPeers = 0, nil
	r.requestView()
	r.audio = nil
	if keep && r.replacing != nil && r.replacing.kind == "rotate" && sameRoster(r.live.members, r.replacing.roster) && r.rotation != nil {
		r.rotation.historical = true
	} else {
		r.rotation = nil
	}
	r.revision++
	r.rearmExpiry()
	if err := r.applyIntent(); err != nil {
		return err
	}
	return r.l.t.core.run(suspend, key(r.live.name), []byte{flag(keep)})
}
