//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
)

// Called on the room actor immediately after BUILD, before the first
// publish or ready. The candidate owns immutable peers captured by entry at
// round start. There is intentionally no IPC or directory-browsing entry.
type pinBatch struct {
	site                      site
	owner, session, candidate []byte
	peers                     []pinPeer
}
type pinPeer struct {
	entry    string
	identity friend
}

func (r *admission) pinBuilt(ctx context.Context, c *candidate) (int64, error) {
	l := r.l
	s := r.view.Load()
	if s == nil || c == nil || !c.started || !c.built || c.aborted || c.ready || c.published || r.next != c || len(c.hash) != 48 {
		return 0, changed
	}
	b := pinBatch{site: l.t.site, owner: l.own.Account, session: c.session, candidate: c.round}
	for _, m := range c.roster {
		if m.Entry == r.entry {
			continue
		}
		p, ok := c.peers[m.Entry]
		if !ok || len(p.Root) != 2592 || len(p.Hash) != 48 || hx(p.Account) != m.Account || !bytes.Equal(p.ID, m.Device) {
			return 0, changed
		}
		b.peers = append(b.peers, pinPeer{m.Entry, p.friend})
	}
	l.refreshMu.Lock()
	defer l.refreshMu.Unlock()
	check := func() error { return r.checkPins(b, c) }
	if err := check(); err != nil {
		return 0, err
	}
	return l.changeTrust(ctx, trustEdit{check: check, apply: func(_ trustBook, next map[string]trustRecord) error {
		if err := check(); err != nil {
			return err
		}
		for _, row := range b.peers {
			k := hx(row.identity.ID)
			if _, ok := next[k]; !ok {
				next[k] = pinOf(row.identity, seenDevice)
			}
		}
		return nil
	}})
}

func (r *admission) checkPins(b pinBatch, c *candidate) error {
	l := r.l
	s := r.view.Load()
	if s == nil || l.active.Load() != r || r.ctx.Err() != nil || r.next != c || c.end <= ticks() || c.aborted ||
		!b.site.same(l.t.site) || !bytes.Equal(b.owner, l.own.Account) || len(b.session) != 32 ||
		!bytes.Equal(s.Session, b.session) || len(b.candidate) != 32 || s.Candidate != hx(b.candidate) ||
		len(b.peers)+1 != len(s.Target) || len(c.peers) != len(b.peers) {
		return changed
	}
	target, err := validateState(s.State, r.entry, l.own)
	if err != nil || !c.preparing(s.State, target) || r.withdrawn(r.entry) {
		return changed
	}
	d := l.auth.Load()
	me := find(target, r.entry)
	if me == nil {
		return changed
	}
	if _, ok := r.self(d, *me); !ok {
		return stale
	}
	for _, row := range b.peers {
		f := row.identity
		p, result := d.eligibility(hx(f.Account), f.ID)
		if result != "eligible" || !p.same(f) || !bytes.Equal(p.bundle, c.peers[row.entry].bundle) || r.withdrawn(row.entry) {
			return changed
		}
	}
	return nil
}
