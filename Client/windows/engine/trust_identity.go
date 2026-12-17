//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"maps"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// Authorization is a live signed grant. A private trust row cannot create it.
func (d *directory) authorized(account string, device []byte) (peer, bool) {
	if d.remaining() <= 0 {
		return peer{}, false
	}
	p, ok := d.peers[hx(device)]
	return p, ok && hx(p.Account) == account && bytes.Equal(p.ID, device)
}
func (d *directory) continuity(p friend) error {
	if d.conflicts[hx(p.ID)] || d.conflicts["account/"+hx(p.Account)] {
		return changed
	}
	return d.book.check(p.Account, p.Root, p.ID, p.Hash)
}

// This is only the device predicate. It grants no room membership,
// media permit, or right to publish before a successful BUILD and pin.
func (d *directory) eligibility(account string, device []byte) (peer, string) {
	if d == nil {
		return peer{}, "unavailable"
	}
	k := hx(device)
	if row, ok := d.book.devices[k]; ok && hx(row.Account) != account {
		return peer{}, "blocked"
	}
	if _, blocked := d.blocked[k]; blocked || d.conflicts[k] || d.conflicts["account/"+account] {
		return peer{}, "blocked"
	}
	if known, ok := d.peers[k]; ok && hx(known.Account) != account {
		return peer{}, "blocked"
	}
	p, ok := d.authorized(account, device)
	if !ok {
		return peer{}, "unavailable"
	}
	if len(p.Hash) != 48 || len(p.bundle) == 0 || d.continuity(p.friend) != nil {
		return peer{}, "blocked"
	}
	return p, "eligible"
}

// Keep the sync book intact. A local removal affects only this device's
// verified projection, never eligibility, identity continuity or sync writes.
func (d *directory) verifiedHere(r trustRecord) bool {
	return r.State == verifiedDevice && d.localUnverified[hx(r.ID)] != hx(r.Hash)
}
func (d *directory) verified(p peer) bool {
	v, state := d.eligibility(hx(p.Account), p.ID)
	return state == "eligible" && v.same(p.friend) && d.verifiedHere(d.book.devices[hx(p.ID)])
}

// Only the candidate handshake may use a first contact. Every later handoff
// requires a durable pin as well as the exact certificate chain used by MLS.
func (d *directory) pinned(p peer) bool {
	v, state := d.eligibility(hx(p.Account), p.ID)
	if state != "eligible" || !v.same(p.friend) || !bytes.Equal(v.bundle, p.bundle) {
		return false
	}
	row := d.book.devices[hx(p.ID)]
	// The identity pin remains valid after a local trust removal.
	return row.State.valid() && row.matches(p.friend)
}

func (d *directory) setBook(b trustBook, local map[string]string) {
	d.book, d.localUnverified = b, local
	d.friends = nil
	for _, r := range orderedRecords(b.devices) {
		if !d.verifiedHere(r) {
			continue
		}
		f := friend{Account: r.Account, ID: r.ID, Hash: r.Hash, Label: r.Label}
		if p, ok := d.peers[hx(r.ID)]; ok && r.matches(p.friend) {
			f.Root = p.Root
		}
		d.friends = append(d.friends, f)
	}
}

// Quarantine only the offending identity on the existing grant. Never
// install a partial replacement or extend either deadline on this path.
func (l *login) conflict(account, device []byte) error {
	old := l.auth.Load()
	if old == nil {
		return changed
	}
	next := *old
	next.conflicts = maps.Clone(old.conflicts)
	if next.conflicts == nil {
		next.conflicts = make(map[string]bool)
	}
	if device == nil {
		next.conflicts["account/"+hx(account)] = true
	} else {
		next.conflicts[hx(device)] = true
	}
	l.install(&next)
	l.active.Load().withdraw(func(p store.Place) bool {
		return device == nil && p.Account == hx(account) || bytes.Equal(p.Device, device)
	})
	return changed
}
func (l *login) compareIdentity(b trustBook, p friend) error {
	if err := b.check(p.Account, p.Root, p.ID, p.Hash); err != nil {
		if h := b.roots[hx(p.Account)]; h != nil && !bytes.Equal(h, digest(p.Root)) {
			return l.conflict(p.Account, nil)
		}
		return l.conflict(p.Account, p.ID)
	}
	return nil
}
func (l *login) bindTrust(d *directory, b trustBook) error {
	if old := l.auth.Load(); old != nil {
		for k, prior := range old.book.devices {
			// Only idle seen rows may disappear. Neither removal nor
			// verification ever converts a protected row back to seen.
			if prior.State != seenDevice && b.devices[k].State <= seenDevice {
				return l.conflict(prior.Account, prior.ID)
			}
		}
		for _, r := range b.devices {
			if !old.book.compatible(r) {
				if h := old.book.roots[hx(r.Account)]; h != nil && !bytes.Equal(h, r.RootHash) {
					return l.conflict(r.Account, nil)
				}
				return l.conflict(r.Account, r.ID)
			}
		}
	}
	for _, p := range d.peers {
		if err := l.compareIdentity(b, p.friend); err != nil {
			return err
		}
	}
	d.setBook(b, l.localUnverified())
	return nil
}
