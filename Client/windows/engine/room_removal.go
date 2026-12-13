//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// Roster checks at the handoff boundary cannot rely on the event loop having
// consumed the latest trust update. Pin the verified certificate bundles from
// the actual MLS exchange. A directory may contain other devices of that user.
func (r *admission) trustsRoster(members []store.Place, pins map[string]peer) bool {
	d := r.l.auth.Load()
	if d.remaining() <= 0 || len(members) == 0 || len(pins) != len(members)-1 {
		return false
	}
	own := false
	for _, m := range members {
		if r.withdrawn(m.Entry) {
			return false
		}
		p, status := d.lookup(m.Account, m.Device)
		if m.Entry == r.entry {
			if status == "unavailable" || !bytes.Equal(p.ID, r.l.own.ID) || !bytes.Equal(p.Account, r.l.own.Account) {
				return false
			}
			own = true
			continue
		}
		pin, ok := pins[m.Entry]
		if !ok || status != "trusted" || !pin.same(p.friend) || !bytes.Equal(pin.bundle, p.bundle) {
			return false
		}
	}
	return own
}

func (r *admission) withdrawn(entry string) bool {
	_, ok := r.withdrawals.Load(entry)
	return ok
}

func (r *admission) awaitingRemoval() bool {
	r.gate.Lock()
	defer r.gate.Unlock()
	return r.deniedAt != 0
}

// A successful kick or signed denial may arrive before the ordered room event.
// Block the affected places immediately. Only an ordered state can rebuild a
// smaller roster. New places have their own entry IDs.
func (r *admission) withdraw(matches func(store.Place) bool) {
	if r == nil || r.ctx.Err() != nil {
		return
	}
	r.gate.Lock()
	s := r.view.Load()
	if s == nil || r.ctx.Err() != nil {
		r.gate.Unlock()
		return
	}
	removed, changedView := false, false
	check := func(p store.Place) {
		if !matches(p) {
			return
		}
		if p.Entry == r.entry {
			r.stop(noRoom)
			return
		}
		r.withdrawals.Store(p.Entry, true)
		changedView = true
		if p.Admitted && r.live != nil && find(r.live.members, p.Entry) != nil {
			removed = true
		}
	}
	for _, p := range s.Members {
		check(p)
	}
	for _, w := range s.Waiting {
		check(w.Place)
	}
	// A switch and its UI snapshot are published in quick succession.
	if r.live != nil {
		for _, p := range r.live.members {
			check(p)
		}
	}
	if removed && r.deniedAt == 0 {
		r.deniedAt = ticks()
		if err := r.suspendSending(false); err != nil {
			r.stop(err)
		}
	}
	r.gate.Unlock()
	if changedView {
		select {
		case r.l.trustChanged <- struct{}{}:
		default:
		}
		r.publish()
	}
}
