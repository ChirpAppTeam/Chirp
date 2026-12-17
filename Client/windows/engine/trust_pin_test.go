//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"maps"
	"path/filepath"
	"sync/atomic"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// Exercise the post-BUILD storage boundary without authorizing a real
// unverified room. State and proof completion are inputs supplied by P05.
func pinFixture(t *testing.T, l *login, others ...*device) (*admission, *candidate) {
	t.Helper()
	state := &group.State{VoiceProfile: group.VoiceProfile, Session: id(), Revision: 1, Candidate: hx(id()), CandidateKind: "rebuild", Waiting: []group.WaitingEntry{}}
	for i, d := range append([]*device{l.own}, others...) {
		entry := hx(trustID(i + 1))
		state.Members = append(state.Members, store.Place{Entry: entry, Account: hx(d.Account), Device: d.ID, Admitted: true})
		state.Target = append(state.Target, entry)
	}
	state.Creator = state.Target[0]
	r := l.admission("friends", state.Creator, nil, func(string, any) {})
	r.current = state
	r.view.Store(&snapshot{State: state, received: ticks()})
	c := newCandidate(state, state.Members)
	c.started, c.built, c.end, c.hash = true, true, ticks()+60000, digest(id())
	for _, m := range c.roster[1:] {
		c.peers[m.Entry] = l.auth.Load().peers[hx(m.Device)]
	}
	r.next = c
	l.active.Store(r)
	t.Cleanup(func() { l.active.CompareAndSwap(r, nil); r.stop(context.Canceled) })
	return r, c
}

func trustRequest(t *testing.T, l *login, version int64, records map[string]trustRecord) store.Sync {
	t.Helper()
	plain, err := encodeTrust(l.own.Account, records)
	check(t, err)
	row, err := sealTrust(l.t.site, l.own, version, plain)
	check(t, err)
	return row
}
func writeTrust(t *testing.T, l *login, records map[string]trustRecord) {
	t.Helper()
	row := trustRequest(t, l, l.auth.Load().book.version, records)
	var receipt store.Sync
	check(t, l.t.post(t.Context(), "/sync/put", row, &receipt))
}
func trustRecords(rows ...trustRecord) map[string]trustRecord {
	m := make(map[string]trustRecord)
	for _, r := range rows {
		m[hx(r.ID)] = r
	}
	return m
}
func TestTrustPinBuilt(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	a, _ := f.register(t, "River", nil)
	b, _ := f.register(t, "Brook", a)
	z, _ := f.register(t, "Lake", a)
	check(t, a.refresh(ctx))
	entry, err := a.preflight(ctx, "friends", "", true)
	check(t, err)
	check(t, a.admission("friends", entry, nil, nil).release(ctx))
	_ = a.friendsView()
	r, c := pinFixture(t, a, b.own, z.own)
	c.built = false
	if _, err = r.pinBuilt(ctx, c); err == nil {
		t.Fatal("unproved candidate pinned")
	}
	c.built = true
	frozen := c.session
	c.session = id()
	if _, err = r.pinBuilt(ctx, c); err == nil {
		t.Fatal("wrong session pinned")
	}
	c.session = frozen
	last := c.roster[2].Entry
	old := c.peers[last]
	bad := old
	bad.Hash = digest(id())
	c.peers[last] = bad
	if _, err = r.pinBuilt(ctx, c); err == nil {
		t.Fatal("changed certificate pinned")
	}
	c.peers[last] = old
	first, err := a.readTrust(ctx)
	check(t, err)
	if first.version != 0 || len(first.devices) != 0 {
		t.Fatal("browsing, reservation or failed proof pinned a peer")
	}
	v, err := r.pinBuilt(ctx, c)
	check(t, err)
	if v != 1 || len(a.auth.Load().book.devices) != 2 || len(a.auth.Load().friends) != 0 {
		t.Fatal("non-atomic first pin or fake friend")
	}
	again, err := r.pinBuilt(ctx, c)
	check(t, err)
	if again != 1 {
		t.Fatal("duplicate write")
	}
	c.aborted = true
	if _, err = r.pinBuilt(ctx, c); err == nil {
		t.Fatal("aborted candidate accepted")
	}
	c.aborted = false
	r.withdrawals.Store(last, true)
	if _, err = r.pinBuilt(ctx, c); err == nil {
		t.Fatal("known pins skipped current authorization")
	}
	a.active.Store(nil)
	next, err := loadVault(filepath.Dir(a.v.path), testProtection)
	check(t, err)
	conn, _ := f.connect(t)
	resumed, err := conn.signIn(ctx, next, a.own, loginCondition{})
	check(t, err)
	defer resumed.cancel(context.Canceled)
	for _, other := range []*login{b, z} {
		p, state := resumed.auth.Load().eligibility(hx(other.own.Account), other.own.ID)
		if state != "eligible" || resumed.auth.Load().verified(p) || !bytes.Equal(p.Root, other.own.Root) ||
			!bytes.Equal(resumed.auth.Load().book.roots[hx(p.Account)], digest(other.own.Root)) {
			t.Fatal("wrong identity after restart")
		}
		if !resumed.auth.Load().pinned(p) || resumed.auth.Load().book.devices[hx(p.ID)].State != seenDevice {
			t.Fatal("lost durable first contact")
		}
	}
	second, other := pinFixture(t, resumed, b.own)
	second.room = "other"
	v, err = second.pinBuilt(ctx, other)
	check(t, err)
	if v != 1 {
		t.Fatal("re-pinned across rooms")
	}
}

func TestTrustCAS(t *testing.T) {
	for _, mode := range []string{"merge", "verification wins", "lost receipt", "never acknowledged", "changed receipt", "fork after commit", "stale candidate", "disk failure"} {
		t.Run(mode, func(t *testing.T) {
			f := gateway(t)
			ctx := t.Context()
			a, _ := f.register(t, "Sea", nil)
			b, _ := f.register(t, "Reef", a)
			check(t, a.refresh(ctx))
			r, c := pinFixture(t, a, b.own)
			k := hx(b.own.ID)
			p := a.auth.Load().peers[k]
			other := trustRecord{Account: id(), RootHash: digest(id()), ID: id(), Hash: digest(id()), State: verifiedDevice, Label: "new label"}
			concurrent := trustRecords(other)
			if mode == "verification wins" {
				verified := pinOf(p.friend, verifiedDevice)
				verified.Label = "saved"
				concurrent[k] = verified
			}
			competing := trustRequest(t, a, 0, concurrent)
			live := a.t
			var reads, writes atomic.Int32
			a.t = directoryRelay(t, live, func(path string, _, data []byte) (int, []byte) {
				switch path {
				case "/sync/get":
					n := reads.Add(1)
					if n == 1 && (mode == "merge" || mode == "verification wins") {
						var receipt store.Sync
						if err := live.post(ctx, "/sync/put", competing, &receipt); err != nil {
							t.Error(err)
						}
					}
					if n == 2 && mode == "never acknowledged" {
						return 503, pack("BUSY")
					}
					if n == 2 && mode == "fork after commit" {
						competing.Version = 1
						return 200, pack(competing)
					}
				case "/sync/put":
					writes.Add(1)
					switch mode {
					case "lost receipt", "never acknowledged":
						return 503, pack("BUSY")
					case "changed receipt":
						data[len(data)-1] ^= 1
					case "stale candidate":
						r.withdrawals.Store(c.roster[1].Entry, true)
					}
				}
				return 200, data
			})
			defer func() { a.t = live }()
			if mode == "disk failure" {
				a.v.protect = func([]byte, bool) ([]byte, error) { return nil, storeError }
			}
			version, err := r.pinBuilt(ctx, c)
			d := a.auth.Load()
			switch mode {
			case "merge":
				if err != nil || version != 2 || !sameRecord(d.book.devices[hx(other.ID)], other) || d.book.devices[k].State != seenDevice || reads.Load() != 3 {
					t.Fatal("failed bounded merge", err)
				}
			case "lost receipt":
				if err != nil || version != 1 || writes.Load() != 1 || reads.Load() != 2 || !d.book.devices[k].matches(p.friend) {
					t.Fatal("unconfirmed or repeated ambiguous write", err)
				}
			case "verification wins":
				if err != nil || version != 1 || !sameRecord(d.book.devices[k], concurrent[k]) || writes.Load() != 0 {
					t.Fatal("blocked or overwrote concurrent verification", err)
				}
			default:
				if err == nil || version != 0 || writes.Load() != 1 {
					t.Fatal("unconfirmed commitment", err)
				}
				if mode == "fork after commit" && !errors.Is(err, stale) {
					t.Fatal("undetected same-version fork")
				}
				if mode == "disk failure" && (context.Cause(a.ctx) != storeError || d.book.version != 0) {
					t.Fatal("advanced without disk floor")
				}
			}
		})
	}
}

func TestTrustNewDevice(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "North", nil)
	b, _ := f.register(t, "South", a)
	verifyFriends(t, a, b)
	_, err := b.editProfile(t.Context(), "name", "Reed", nil)
	check(t, err)
	child := enrollDirectoryChild(t, b)
	check(t, a.refresh(t.Context()))
	d := a.auth.Load()
	p, result := d.eligibility(hx(b.own.Account), child.ID)
	if result != "eligible" || d.verified(p) || p.Label != "" || len(d.book.devices) != 1 {
		t.Fatal("inherited verification, nickname or pin")
	}
	r, c := pinFixture(t, a, child)
	_, err = r.pinBuilt(t.Context(), c)
	check(t, err)
	a.active.Store(nil)
	d = a.auth.Load()
	if state, label := d.deviceTrust(p); state != "newDevice" || label != "" {
		t.Fatal("private remark leaked to a new device")
	}
	if len(d.friends) != 1 || d.friends[0].Label != "Friend" || a.profile(hx(b.own.Account)).DisplayName != "Reed" || d.book.devices[hx(child.ID)].State != seenDevice || d.book.devices[hx(child.ID)].Label != "" {
		t.Fatal("new device inherited the original label")
	}
	for _, field := range []string{"root", "certificate", "account"} {
		t.Run(field, func(t *testing.T) {
			corrupt := *d
			corrupt.peers = maps.Clone(d.peers)
			swap := p
			switch field {
			case "root":
				swap.Root = a.own.Root
			case "certificate":
				swap.Hash = b.own.fingerprint()
			case "account":
				swap.Account = a.own.Account
			}
			corrupt.peers[hx(p.ID)] = swap
			if _, state := corrupt.eligibility(hx(swap.Account), p.ID); state != "blocked" {
				t.Fatal("substitution accepted")
			}
			if !d.book.devices[hx(p.ID)].matches(p.friend) {
				t.Fatal("overwrote old pin")
			}
		})
	}
	check(t, b.revoke(t.Context(), hx(child.ID), hx(child.fingerprint())))
	check(t, a.refresh(t.Context()))
	if _, state := a.auth.Load().eligibility(hx(b.own.Account), child.ID); state != "blocked" {
		t.Fatal("permanent refusal lost")
	}
	if len((&application{l: a}).forgettable()) != 0 {
		t.Fatal("offered permanently revoked seen")
	}
	if err = a.require(t.Context(), p.friend); err != revoked {
		t.Fatal("revoked proof accepted", err)
	}
}
