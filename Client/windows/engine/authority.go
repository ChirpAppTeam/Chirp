//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"maps"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type peer struct {
	friend
	bundle []byte
}
type directory struct {
	peers       map[string]peer
	friends     []friend
	until, wall int64
}

func (d *directory) remaining() int64 {
	if d == nil {
		return 0
	}
	return max(0, min(d.until-ticks(), d.wall-nowMS()))
}
func (d *directory) trusted(p peer) bool {
	for _, f := range d.friends {
		if p.same(f) {
			return true
		}
	}
	return false
}
func (d *directory) lookup(a string, device []byte) (peer, string) {
	if d.remaining() <= 0 {
		return peer{}, "unavailable"
	}
	p, ok := d.peers[hx(device)]
	if !ok || hx(p.Account) != a {
		return peer{}, "unavailable"
	}
	if !d.trusted(p) {
		return p, "missing"
	}
	return p, "trusted"
}

type lobbySnapshot struct {
	httpapi.LobbyState
	sequence int64
}
type login struct {
	active       atomic.Pointer[admission]
	automatic    bool
	t            *tunnel
	v            *vault
	own          *device
	user         me
	marker       []byte
	ctx          context.Context
	cancel       context.CancelCauseFunc
	wg           sync.WaitGroup
	refreshMu    sync.Mutex
	profileMu    sync.Mutex
	viewSequence atomic.Int64
	auth         atomic.Pointer[directory]
	profiles     atomic.Pointer[map[string]store.MemberProfile]
	lobby        atomic.Pointer[lobbySnapshot]
	trustChanged chan struct{}
}

func (t *tunnel) signIn(ctx context.Context, v *vault, d *device, cond loginCondition) (*login, error) {
	history := v.snapshot().History[t.site.slot(d.Account)]
	if history.Banned || history.Revoked[hx(d.ID)] {
		return nil, revoked
	}
	m, marker, e := t.authenticate(ctx, d, cond)
	if e != nil {
		return nil, e
	}
	l := &login{t: t, v: v, own: d, user: m, marker: marker, trustChanged: make(chan struct{}, 1)}
	l.ctx, l.cancel = context.WithCancelCause(context.Background())
	success := false
	defer func() {
		if !success {
			l.cancel(denied)
			t.close()
			clear(marker)
		}
	}()
	if e = l.refresh(ctx); e != nil {
		return nil, e
	}
	var lobby httpapi.LobbyState
	if e = t.post(ctx, "/state", nil, &lobby); e != nil {
		return nil, e
	}
	if e = l.setLobby(lobby); e != nil {
		return nil, e
	}
	if e = t.clock.require(); e != nil {
		return nil, e
	}
	if e = l.requireCurrent(); e != nil {
		return nil, e
	}
	if e = ctx.Err(); e != nil {
		return nil, e
	}
	if e = v.promote(t.site, d, l.profile(hx(d.Account)).DisplayName, cond.remember); e != nil {
		return nil, e
	}
	l.own = v.snapshot().Accounts[t.site.slot(d.Account)].Active
	success = true
	return l, nil
}
func (l *login) requireCurrent() error {
	if err := context.Cause(l.ctx); err != nil {
		return err
	}
	if l.auth.Load().remaining() == 0 {
		l.cancel(stale)
		return stale
	}
	return nil
}

func (l *login) install(d *directory) {
	l.auth.Store(d)
	select {
	case l.trustChanged <- struct{}{}:
	default:
	}
}

// A denial stays effective even if a response raced a newer revision. Enforce
// both generation and account floors again when committing the observation.
func (v *vault) record(t *tunnel, account, device []byte, revision uint64, banned, removed bool) (bool, error) {
	k := t.site.slot(account)
	name := hx(device)
	deniedNow, late := false, false
	e := v.update(func(d *database) error {
		floor, e := d.floor(t.site)
		if e != nil || floor != t.gen {
			return stale
		}
		h := d.History[k]
		late = revision > 0 && revision < h.Revision
		previous := h.Banned || h.Revoked[name]
		deniedNow = previous || banned || removed
		if revision <= h.Revision && (!banned || h.Banned) && (!removed || h.Revoked[name]) {
			return unchanged
		}
		if h.Revoked == nil {
			h.Revoked = map[string]bool{}
		}
		if removed {
			h.Revoked[name] = true
		}
		h.Banned = h.Banned || banned
		h.Revision = max(h.Revision, revision)
		d.History[k] = h
		return nil
	})
	if e == nil && late {
		e = stale
	}
	return deniedNow, e
}
func (l *login) enforceHistory(d *directory) {
	db := l.v.snapshot()
	for id, p := range d.peers {
		h := db.History[l.t.site.slot(p.Account)]
		if h.Banned || h.Revoked[id] {
			delete(d.peers, id)
		}
	}
}
func (l *login) prune() {
	old := l.auth.Load()
	if old == nil {
		return
	}
	next := *old
	next.peers = maps.Clone(old.peers)
	l.enforceHistory(&next)
	db := l.v.snapshot()
	l.active.Load().withdraw(func(p store.Place) bool {
		h := db.History[l.t.site.slot(key(p.Account))]
		return h.Banned || h.Revoked[hx(p.Device)]
	})
	if len(next.peers) != len(old.peers) {
		l.install(&next)
	}
	if _, ok := next.peers[hx(l.own.ID)]; !ok {
		l.cancel(revoked)
	}
}
func (l *login) status(ctx context.Context, account, device, root []byte) (peer, int64, error) {
	if len(account) != 32 || len(device) != 32 || len(root) != 2592 {
		return peer{}, 0, invalid
	}
	nonce := id()
	h := l.v.snapshot().History[l.t.site.slot(account)]
	var signed []byte
	if e := l.t.post(ctx, "/status", obj{"account": account, "device": device, "nonce": nonce}, &signed); e != nil {
		return peer{}, 0, e
	}
	raw, e := l.t.core.call(verifyStatus, signed, account, device, root, nonce, scalar(h.Revision))
	if e != nil {
		return peer{}, 0, e
	}
	var gen, rev, start, refresh, end uint64
	var banned, removed bool
	var bundle cbor.RawMessage
	var issuer []byte
	if fields(raw, &gen, &rev, &start, &refresh, &end, &banned, &removed, &bundle, &issuer) != nil || l.t.gen != gen || rev == 0 || end > l.t.expiry || end <= start || end-start > 60 {
		return peer{}, 0, invalid
	}
	blocked, e := l.v.record(l.t, account, device, rev, banned, removed)
	if blocked {
		l.prune()
	}
	if e != nil {
		if errors.Is(e, storeError) {
			l.cancel(e)
		}
		return peer{}, 0, e
	}
	if blocked {
		return peer{}, int64(end) * 1000, revoked
	}
	a, e := l.t.core.verify(bundle)
	if e != nil || !bytes.Equal(a.ID, device) || !bytes.Equal(a.Account, account) {
		return peer{}, 0, changed
	}
	p := peer{friend{Account: account, Root: root, ID: device, Hash: a.Hash}, bundle}
	return p, int64(end) * 1000, nil
}
func (l *login) require(ctx context.Context, f friend) error {
	p, until, e := l.status(ctx, f.Account, f.ID, f.Root)
	if e != nil {
		return e
	}
	if until <= nowMS() || !f.same(p.friend) {
		return changed
	}
	return nil
}
func (l *login) refresh(ctx context.Context) error {
	if err := l.refreshTrust(ctx); err != nil {
		return err
	}
	return l.readProfiles(ctx)
}

func (l *login) refreshTrust(ctx context.Context) error {
	l.refreshMu.Lock()
	defer l.refreshMu.Unlock()
	if l.ctx.Err() != nil {
		return context.Cause(l.ctx)
	}
	if old := l.auth.Load(); old != nil && old.remaining() == 0 {
		l.cancel(stale)
		return stale
	}
	next := &directory{peers: map[string]peer{}, until: ticks() + 60000, wall: nowMS() + 60000}
	var targets []store.StatusAccount
	if e := l.t.post(ctx, "/status/targets", nil, &targets); e != nil {
		return e
	}
	seen, accounts := map[string]bool{}, map[string]bool{}
	for _, a := range targets {
		if len(a.Account) != 32 || len(a.Root) != 2592 || len(a.Devices) == 0 || accounts[hx(a.Account)] {
			return invalid
		}
		accounts[hx(a.Account)] = true
		for _, dev := range a.Devices {
			name := hx(dev)
			if seen[name] {
				return changed
			}
			seen[name] = true
			p, end, e := l.status(ctx, a.Account, dev, a.Root)
			if e != nil && e != revoked {
				return e
			}
			next.wall = min(next.wall, end)
			if e == nil {
				next.peers[name] = p
			}
		}
	}
	// A later device proof can ban the entire account, including earlier
	// devices from this same refresh.
	l.enforceHistory(next)
	own, ok := next.peers[hx(l.own.ID)]
	if !ok || !bytes.Equal(own.bundle, l.own.bundle()) {
		l.cancel(revoked)
		return revoked
	}
	// Apply removals before the optional profile read or any sync I/O.
	// A failed sync may never extend the previous trust list's lifetime.
	if old := l.auth.Load(); old != nil {
		partial := *next
		partial.friends = old.friends
		partial.wall = min(old.wall, next.wall)
		partial.until = min(old.until, next.until)
		l.install(&partial)
		if err := l.requireCurrent(); err != nil {
			return err
		}
	}
	list, _, e := l.readFriends(ctx)
	if e != nil {
		return e
	}
	next.friends = list
	if next.remaining() == 0 || l.auth.Load() != nil && l.auth.Load().remaining() == 0 {
		l.cancel(stale)
		return stale
	}
	if err := context.Cause(l.ctx); err != nil {
		return err
	}
	l.install(next)
	return nil
}
func (l *login) readProfiles(ctx context.Context) error {
	l.profileMu.Lock()
	defer l.profileMu.Unlock()
	if err := l.requireCurrent(); err != nil {
		return err
	}
	var profiles []store.MemberProfile
	if e := l.t.post(ctx, "/profiles", nil, &profiles); e != nil {
		if l.profiles.Load() != nil && transient(e) && ctx.Err() == nil {
			return l.requireCurrent()
		}
		return e
	}
	return l.acceptProfiles(profiles)
}
func (l *login) acceptProfiles(profiles []store.MemberProfile) error {
	seen := make(map[string]bool, len(profiles))
	for _, p := range profiles {
		if !validProfile(p) || seen[hx(p.ID)] {
			return invalid
		}
		seen[hx(p.ID)] = true
	}
	if !seen[hx(l.own.Account)] {
		return changed
	}
	if err := l.requireCurrent(); err != nil {
		return err
	}
	l.mergeProfiles(profiles, true)
	return nil
}
func (l *login) revoke(ctx context.Context, device, fp string) error {
	l.refreshMu.Lock()
	defer l.refreshMu.Unlock()
	target := key(device)
	if target == nil || bytes.Equal(target, l.own.ID) || unhex(fp, 48) == nil {
		return changed
	}
	// /devices can include a child issued after the last directory refresh.
	// Use the signed status for the selected device under our own account
	// root, not the unsigned device row or a cached copy of its certificate.
	p, until, e := l.status(ctx, l.own.Account, target, l.own.Root)
	if e != nil {
		return e
	}
	if until <= nowMS() || hx(p.Hash) != fp {
		return changed
	}
	if e = l.requireCurrent(); e != nil {
		return e
	}
	statement, e := l.t.core.call(revokeDevice, l.own.bundle(), l.own.Secret[:32], p.bundle)
	if e != nil {
		return e
	}
	if e = l.t.core.run(verifyRevoke, l.own.bundle(), p.bundle, statement); e != nil {
		return e
	}
	if e = l.t.post(ctx, "/revoke", obj{"device": p.ID, "statement": statement}, nil); e != nil {
		return e
	}
	_, e = l.v.record(l.t, p.Account, p.ID, 0, false, true)
	l.prune()
	if e != nil {
		l.cancel(e)
	}
	return e
}
func (l *login) friendsView() obj {
	sequence := l.viewSequence.Add(1)
	d := l.auth.Load()
	friends := []obj{}
	for _, f := range d.friends {
		p, ok := d.peers[hx(f.ID)]
		friends = append(friends, obj{"account": hx(f.Account), "id": hx(f.ID), "label": f.Label, "name": l.profile(hx(f.Account)).DisplayName, "avatar": l.profile(hx(f.Account)).AvatarRevision, "fingerprint": hx(f.Hash), "authorized": ok && f.same(p.friend) && d.remaining() > 0})
	}
	members := []obj{}
	if ps := l.profiles.Load(); ps != nil {
		for id, p := range *ps {
			if id != hx(l.own.Account) {
				members = append(members, obj{"account": id, "name": p.DisplayName, "avatar": p.AvatarRevision})
			}
		}
	}
	slices.SortFunc(members, func(a, b obj) int {
		if a["name"] == b["name"] {
			return strings.Compare(a["account"].(string), b["account"].(string))
		}
		return strings.Compare(a["name"].(string), b["name"].(string))
	})
	own := d.peers[hx(l.own.ID)]
	return obj{"friends": friends, "members": members, "code": own.link(l.t.site), "sequence": sequence, "deadline": min(d.until, ticks()+d.remaining())}
}
func (l *login) watch(onUpdate func(string, any)) {
	l.wg.Go(func() {
		e := readEvents(l.ctx, l.t, "/events", obj{}, func(state httpapi.LobbyState) error {
			if err := l.setLobby(state); err != nil {
				return err
			}
			onUpdate("lobby", state)
			return nil
		})
		l.cancel(e)
	})
	monitor := func(interval time.Duration, action func(context.Context) error, publish bool) {
		timer := time.NewTicker(interval)
		defer timer.Stop()
		for {
			select {
			case <-l.ctx.Done():
				return
			case <-timer.C:
				if err := action(l.ctx); err != nil {
					if !transient(err) || l.auth.Load().remaining() <= 0 {
						l.cancel(err)
						return
					}
				} else if publish {
					onUpdate("friends", l.friendsView())
				}
			}
		}
	}
	l.wg.Go(func() { monitor(15*time.Second, l.refreshTrust, true) })
	l.wg.Go(func() { monitor(20*time.Second, l.readProfiles, true) })
	l.wg.Go(func() { monitor(time.Second, func(context.Context) error { return l.requireCurrent() }, false) })
}
