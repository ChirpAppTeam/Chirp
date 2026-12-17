//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
)

const verificationEnded failure = "VERIFICATION_ENDED"

var roomChanging = errors.New("waiting for a confirmed roster")

// A verification follows two admissions, never an account, a candidate or
// a round number. The peers are immutable snapshots of the full MLS bundles.
type roomVerification struct {
	r                                         *admission
	site                                      site
	room, entry, peerEntry, token, invitation string
	session                                   []byte
	me, other                                 peer
	platform                                  string
	ctx                                       context.Context
	cancel                                    context.CancelFunc
	// The pipe reader may only reject a comparison already presented by
	// the actor. The gate serializes this decision with confirm and cancel.
	compareUntil int64
	mismatch     bool
}

func (r *admission) sasToken(session []byte, me peer, entry string, other peer) string {
	s := r.l.t.site
	scope := []any{httpapi.ApplicationProfile, s.SID, s.Origin, r.room, session}
	return hx(digest(array("sas-room", scope,
		[][]byte{key(r.entry), me.Account, me.ID, me.Hash},
		[][]byte{key(entry), other.Account, other.ID, other.Hash})))
}

// Caller holds gate. Only a confirmed, pinned device can be selected.
func (r *admission) sasTarget(s *snapshot, entry string) *roomVerification {
	if s == nil || r.live == nil || r.live.name != s.Active || r.deniedAt != 0 || r.ctx.Err() != nil ||
		r.live.deadline <= ticks() || !bytes.Equal(s.Session, r.live.session) || r.withdrawn(entry) || r.withdrawn(r.entry) {
		return nil
	}
	d := r.l.auth.Load()
	mine, theirs := find(s.Members, r.entry), find(s.Members, entry)
	if mine == nil || theirs == nil || !mine.Admitted || !theirs.Admitted || entry == r.entry {
		return nil
	}
	me, ok := r.self(d, *mine)
	other := r.live.peers[entry]
	if !ok || !d.pinned(other) || hx(other.Account) != theirs.Account || !bytes.Equal(other.ID, theirs.Device) {
		return nil
	}
	return &roomVerification{r: r, site: r.l.t.site, room: r.room, session: s.Session, entry: r.entry,
		peerEntry: entry, me: me, other: other, platform: group.DevicePlatform(theirs.Platform),
		token: r.sasToken(s.Session, me, entry, other)}
}

func (r *admission) verificationFor(want friend, token string) (*roomVerification, error) {
	if r == nil || unhex(token, 48) == nil {
		return nil, verificationEnded
	}
	r.gate.Lock()
	defer r.gate.Unlock()
	if s := r.view.Load(); s != nil && r.l.active.Load() == r {
		for _, m := range s.Members {
			if m.Account == hx(want.Account) && bytes.Equal(m.Device, want.ID) {
				v := r.sasTarget(s, m.Entry)
				if v != nil && v.token == token && bytes.Equal(v.other.Hash, want.Hash) {
					return v, nil
				}
			}
		}
	}
	return nil, verificationEnded
}

func (v *roomVerification) wire(incoming bool) *httpapi.SASRoomContext {
	c := &httpapi.SASRoomContext{Room: v.room, Session: v.session, FromEntry: v.entry,
		ToEntry: v.peerEntry, FromHash: v.me.Hash, ToHash: v.other.Hash}
	if incoming {
		c.FromEntry, c.ToEntry = c.ToEntry, c.FromEntry
		c.FromHash, c.ToHash = c.ToHash, c.FromHash
	}
	return c
}

func (v *roomVerification) describe(out obj) {
	out["source"], out["room"], out["session"] = "room", v.room, hx(v.session)
	out["entry"], out["peerEntry"], out["verification"] = v.entry, v.peerEntry, v.token
	out["account"], out["device"], out["fingerprint"] = hx(v.other.Account), hx(v.other.ID), hx(v.other.Hash)
	out["name"] = v.r.l.profile(hx(v.other.Account)).DisplayName
	out["platform"] = v.platform
}

// During a rebuild the old MLS round is gone. Retain a comparison only
// while both original entries and both certificates are still authorized.
func (v *roomVerification) checkLocked() error {
	r := v.r
	s, d := r.view.Load(), r.l.auth.Load()
	if r.ctx.Err() != nil || r.l.active.Load() != r || !v.site.same(r.l.t.site) || r.room != v.room ||
		s == nil || !bytes.Equal(s.Session, v.session) || r.entry != v.entry || r.withdrawn(v.entry) || r.withdrawn(v.peerEntry) {
		return verificationEnded
	}
	a, b := find(s.Members, v.entry), find(s.Members, v.peerEntry)
	if a == nil || b == nil || !a.Admitted || !b.Admitted || b.Account != hx(v.other.Account) || !bytes.Equal(b.Device, v.other.ID) {
		return verificationEnded
	}
	me, ok := r.self(d, *a)
	if !ok || !me.same(v.me.friend) || !bytes.Equal(me.bundle, v.me.bundle) || !d.pinned(v.other) {
		return changed
	}
	if r.live == nil || r.suspended || r.deniedAt != 0 {
		return roomChanging
	}
	p := r.live.peers[v.peerEntry]
	if s.Active != r.live.name || !bytes.Equal(r.live.session, v.session) || !p.same(v.other.friend) ||
		!bytes.Equal(p.bundle, v.other.bundle) || ticks() >= r.live.deadline {
		return changed
	}
	if !r.authorizedRound() {
		return roomChanging
	}
	return nil
}

func (v *roomVerification) bind(id []byte) error {
	r := v.r
	r.gate.Lock()
	defer r.gate.Unlock()
	if err := v.checkLocked(); err != nil && err != roomChanging {
		return err
	}
	if r.verifying != nil || len(id) != 32 {
		return busy
	}
	v.invitation = hx(id)
	v.ctx, v.cancel = context.WithCancel(r.ctx)
	r.verifying = v
	return nil
}

func (v *roomVerification) release() bool {
	v.r.gate.Lock()
	defer v.r.gate.Unlock()
	if v.r.verifying == v {
		v.r.verifying = nil
		v.cancel()
		return v.mismatch
	}
	return false
}

func (v *roomVerification) compare(until int64) bool {
	if v == nil {
		return true
	}
	v.r.gate.Lock()
	defer v.r.gate.Unlock()
	if v.r.verifying != v || v.ctx.Err() != nil {
		return false
	}
	v.compareUntil = until
	return true
}

// Latch the decision before a concurrent confirmation. Cancel only the
// comparison watch, leaving the room and its media permit untouched.
func (r *admission) reportMismatch(a arguments) error {
	if r == nil {
		return verificationEnded
	}
	r.gate.Lock()
	defer r.gate.Unlock()
	v := r.verifying
	if v == nil || v.ctx.Err() != nil || v.invitation != a.ID || v.token != a.Verification ||
		v.compareUntil == 0 || ticks() >= v.compareUntil {
		return verificationEnded
	}
	if err := v.checkLocked(); err != nil && err != roomChanging {
		return err
	}
	v.mismatch = true
	v.cancel()
	return nil
}

func (r *admission) recheckVerification() {
	if v := r.verifying; v != nil {
		if err := v.checkLocked(); err != nil && err != roomChanging {
			v.cancel()
		}
	}
}

func (x *verification) checkRoom() error {
	if x.purpose != "friend" {
		return nil
	}
	v := x.room
	if v == nil {
		return verificationEnded
	}
	v.r.gate.Lock()
	defer v.r.gate.Unlock()
	if v.r.verifying != v || v.ctx.Err() != nil || hx(x.id) != v.invitation || x.login != v.r.l ||
		x.t != x.login.t || x.other.ID != nil && !x.other.same(v.other.friend) {
		return verificationEnded
	}
	if ticks() >= x.until {
		return failure("VERIFICATION_EXPIRED")
	}
	return v.checkLocked()
}

// Never wait under refreshMu. The new round may itself need to pin a
// participant before it can become active.
func (x *verification) awaitRoom(ctx context.Context) error {
	if err := x.checkRoom(); err != roomChanging {
		return err
	}
	retry := time.NewTicker(50 * time.Millisecond)
	defer retry.Stop()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-x.room.ctx.Done():
			return verificationEnded
		case <-retry.C:
			if err := x.checkRoom(); err != roomChanging {
				return err
			}
		}
	}
}

// Identity confirmation (the MLS participant) is distinct from a manual
// verification. Only an exact verified device can supply a private label.
func (d *directory) deviceTrust(p peer) (state, label string) {
	if !d.pinned(p) {
		return "unavailable", ""
	}
	if d.verified(p) {
		return "verified", d.book.devices[hx(p.ID)].Label
	}
	for _, row := range d.book.devices {
		if !bytes.Equal(row.ID, p.ID) && bytes.Equal(row.Account, p.Account) {
			return "newDevice", ""
		}
	}
	return "seen", ""
}
