//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
)

// Bind an action to the two places and roster the user actually saw. The
// directory, a QR code or an invitation may identify a peer but never grants
// permission to complete a different waiting request.
type roomVerification struct {
	room     *admission
	session  []byte
	revision uint64
	entry    string
	peer     friend
}

func (v *roomVerification) token() string {
	return hx(digest(array(v.session, v.revision, v.room.entry, v.entry, v.peer.Account, v.peer.ID, v.peer.Hash)))
}

// Only read published, immutable snapshots. This is also called with the
// login's refresh lock held, so it must not wait for the room actor or HTTP.
func (r *admission) verificationTarget(want friend) *roomVerification {
	if r == nil || r.ctx.Err() != nil {
		return nil
	}
	s := r.view.Load()
	if s == nil {
		return nil
	}
	d := r.l.auth.Load()
	for _, w := range s.Waiting {
		if w.ExpiresInMS <= ticks()-s.received {
			continue
		}
		for _, pair := range w.Pairs {
			if pair.MemberResult != "missing" && pair.WaitingResult != "missing" {
				continue
			}
			p := &w.Place
			if w.Entry == r.entry {
				p = find(s.Members, pair.Peer)
			} else if pair.Peer != r.entry {
				continue
			}
			if p == nil || r.withdrawn(p.Entry) || p.Account != hx(want.Account) || want.ID != nil && !bytes.Equal(want.ID, p.Device) {
				continue
			}
			peer, status := d.lookup(p.Account, p.Device)
			if status == "unavailable" || want.Hash != nil && !bytes.Equal(want.Hash, peer.Hash) ||
				want.Root != nil && !bytes.Equal(want.Root, peer.Root) {
				continue
			}
			return &roomVerification{r, s.Session, s.Revision, p.Entry, peer.friend}
		}
	}
	return nil
}

func (v *roomVerification) check() error {
	if v == nil {
		return nil
	}
	now := v.room.verificationTarget(v.peer)
	if now == nil || now.entry != v.entry || now.revision != v.revision || !bytes.Equal(v.session, now.session) || !v.peer.same(now.peer) {
		return failure("VERIFICATION_ENDED")
	}
	return nil
}

type savePoint struct {
	target   *roomVerification
	exchange string
	saved    bool
	done     chan error
}

// Only the actor may sequence reports. Withhold the tag until a previously
// positive answer has been retired and the server acknowledged "missing".
func (v *roomVerification) saveTrust(ctx context.Context, exchange string, saved bool) error {
	if err := v.check(); err != nil {
		return err
	}
	r := v.room
	p := savePoint{v, exchange, saved, make(chan error, 1)}
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-r.ctx.Done():
		return noRoom
	case r.save <- p:
	}
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-r.ctx.Done():
		return noRoom
	case e := <-p.done:
		return e
	}
}

func (r *admission) requireSave(p savePoint) error {
	v := p.target
	if v == nil || v.room != r || r.current == nil || v.check() != nil {
		return changed
	}
	if p.saved {
		d := r.l.auth.Load()
		peer, state := d.lookup(hx(v.peer.Account), v.peer.ID)
		if r.pending[v.entry] != p.exchange || state != "trusted" || !peer.same(v.peer) {
			return changed
		}
		delete(r.pending, v.entry)
	} else {
		r.pending[v.entry] = p.exchange
	}
	if err := r.reportWaiting(); err != nil {
		return err
	}
	if !p.saved {
		a := r.reports[v.entry]
		if a == nil || !a.ack || a.row.Result != "missing" || r.pending[v.entry] != p.exchange {
			return stale
		}
		return v.check()
	}
	return nil
}
