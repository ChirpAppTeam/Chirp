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
type blockedDevice struct {
	account, fingerprint string
	banned, revoked      bool
}

type directory struct {
	peers           map[string]peer
	friends         []friend // verified projection for the desktop
	book            trustBook
	localUnverified map[string]string
	blocked         map[string]blockedDevice // Only server-confirmed bans and revocations.
	conflicts       map[string]bool
	until, wall     int64
}

func (d *directory) remaining() int64 {
	if d == nil {
		return 0
	}
	return max(0, min(d.until-ticks(), d.wall-nowMS()))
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
	preview      *forgetPreview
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
	// Linearize directory replacement with activation and final content
	// checks. All network, signature and disk work precedes this point.
	r := l.active.Load()
	if r != nil {
		r.gate.Lock()
	}
	l.auth.Store(d)
	if r != nil {
		r.recheckVerification()
		r.gate.Unlock()
	}
	select {
	case l.trustChanged <- struct{}{}:
	default:
	}
}

// A confirmed denial survives a later sync failure. Revision floors
// are committed separately after the second identity comparison.
func (v *vault) recordDenial(t *tunnel, account, device []byte, banned, removed bool) error {
	k, name := t.site.slot(account), hx(device)
	return v.update(func(d *database) error {
		if floor, e := d.floor(t.site); e != nil || floor != t.gen {
			return stale
		}
		h := d.History[k]
		if (!banned || h.Banned) && (!removed || h.Revoked[name]) {
			return unchanged
		}
		if removed {
			if h.Revoked == nil {
				h.Revoked = make(map[string]bool)
			}
			h.Revoked[name] = true
		}
		h.Banned = h.Banned || banned
		d.History[k] = h
		return nil
	})
}
func (l *login) enforceHistory(d *directory) {
	db := l.v.snapshot()
	d.blocked = maps.Clone(d.blocked)
	if d.blocked == nil {
		d.blocked = make(map[string]blockedDevice)
	}
	for id, p := range d.peers {
		h := db.History[l.t.site.slot(p.Account)]
		if h.Banned || h.Revoked[id] {
			d.blocked[id] = blockedDevice{hx(p.Account), hx(p.Hash), h.Banned, h.Revoked[id]}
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
func (l *login) refresh(ctx context.Context) error {
	if err := l.refreshTrust(ctx); err != nil {
		return err
	}
	return l.readProfiles(ctx)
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
	e = l.v.recordDenial(l.t, p.Account, p.ID, false, true)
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
		profile := l.profile(hx(f.Account))
		friends = append(friends, obj{
			"account": hx(f.Account), "id": hx(f.ID), "label": f.Label,
			"name": profile.DisplayName, "avatar": profile.AvatarRevision,
			"platform": d.book.devices[hx(f.ID)].Platform, "fingerprint": hx(f.Hash),
			"authorized": ok && f.same(p.friend) && d.verified(p),
		})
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
	blacklist := make([]obj, 0, len(d.blocked))
	for _, id := range slices.Sorted(maps.Keys(d.blocked)) {
		p := d.blocked[id]
		blacklist = append(blacklist, obj{"account": p.account, "id": id, "fingerprint": p.fingerprint,
			"name": l.profile(p.account).DisplayName, "banned": p.banned, "revoked": p.revoked})
	}
	return obj{"used": d.book.used, "limit": trustLimit, "friends": friends, "members": members, "blacklist": blacklist,
		"sequence": sequence, "deadline": min(d.until, ticks()+d.remaining())}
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
	l.wg.Go(func() {
		monitor(15*time.Second, func(ctx context.Context) error {
			err := l.refreshTrust(ctx)
			// An identity conflict quarantines the affected entries, without
			// renewing the old grant or terminating unrelated live peers.
			if errors.Is(err, changed) && len(l.auth.Load().conflicts) > 0 && l.requireCurrent() == nil {
				onUpdate("warning", obj{"error": changed})
				return nil
			}
			return err
		}, true)
	})
	l.wg.Go(func() { monitor(20*time.Second, l.readProfiles, true) })
	l.wg.Go(func() { monitor(time.Second, func(context.Context) error { return l.requireCurrent() }, false) })
}

type observation struct {
	peer
	end      int64
	revision uint64
	blocked  bool
}

// Positive revision floors are staged until the final sync comparison.
// Permanent denial evidence is applied immediately, even on failed refreshes.
func (l *login) observe(ctx context.Context, b trustBook, account, device, root []byte, floor uint64) (observation, error) {
	if len(account) != 32 || len(device) != 32 || len(root) != 2592 {
		return observation{}, invalid
	}
	if bytes.Equal(account, l.own.Account) && !bytes.Equal(root, l.own.Root) {
		return observation{}, changed
	}
	f := friend{Account: account, Root: root, ID: device}
	if err := l.compareIdentity(b, f); err != nil {
		return observation{}, err
	}
	nonce := id()
	h := l.v.snapshot().History[l.t.site.slot(account)]
	var signed []byte
	if err := l.t.post(ctx, "/status", obj{"account": account, "device": device, "nonce": nonce}, &signed); err != nil {
		return observation{}, err
	}
	raw, err := l.t.core.call(verifyStatus, signed, account, device, root, nonce, scalar(max(h.Revision, floor)))
	if err != nil {
		return observation{}, err
	}
	var gen, rev, start, refresh, end uint64
	var banned, removed bool
	var bundle cbor.RawMessage
	var issuer []byte
	if fields(raw, &gen, &rev, &start, &refresh, &end, &banned, &removed, &bundle, &issuer) != nil || l.t.gen != gen || rev == 0 || end > l.t.expiry || end <= start || end-start > 60 {
		return observation{}, invalid
	}
	a, err := l.t.core.verify(bundle)
	if err != nil || !bytes.Equal(a.ID, device) || !bytes.Equal(a.Account, account) {
		return observation{}, changed
	}
	f.Hash = a.Hash
	blocked := h.Banned || h.Revoked[hx(device)]
	if banned || removed {
		blocked = true
		err = l.v.recordDenial(l.t, account, device, banned, removed)
		if err != nil {
			l.cancel(err)
			return observation{}, err
		}
		l.prune()
	}
	if err = l.compareIdentity(b, f); err != nil {
		return observation{}, err
	}
	return observation{peer: peer{f, bundle}, end: int64(end) * 1000, revision: rev, blocked: blocked}, nil
}

func (l *login) commitRevisions(revisions map[string]uint64) error {
	err := l.v.update(func(db *database) error {
		if floor, e := db.floor(l.t.site); e != nil || floor != l.t.gen {
			return stale
		}
		dirty := false
		for slot, rev := range revisions {
			h := db.History[slot]
			if rev < h.Revision {
				return stale
			}
			if rev > h.Revision {
				h.Revision = rev
				db.History[slot] = h
				dirty = true
			}
		}
		if !dirty {
			return unchanged
		}
		return nil
	})
	if err != nil {
		l.cancel(err)
	}
	return err
}

func (l *login) status(ctx context.Context, account, device, root []byte) (peer, int64, error) {
	if err := l.requireCurrent(); err != nil {
		return peer{}, 0, err
	}
	o, err := l.observe(ctx, l.auth.Load().book, account, device, root, 0)
	if err != nil {
		return peer{}, 0, err
	}
	if o.blocked {
		return peer{}, o.end, revoked
	}
	if o.end <= nowMS() {
		return peer{}, 0, stale
	}
	if err = l.commitRevisions(map[string]uint64{l.t.site.slot(account): o.revision}); err != nil {
		return peer{}, 0, err
	}
	return o.peer, o.end, l.requireCurrent()
}

func (l *login) require(ctx context.Context, f friend) error {
	if err := l.auth.Load().continuity(f); err != nil {
		return err
	}
	o, err := l.observe(ctx, l.auth.Load().book, f.Account, f.ID, f.Root, 0)
	if err != nil {
		return err
	}
	if o.blocked {
		return revoked
	}
	if !f.same(o.friend) {
		return changed
	}
	if !bytes.Equal(f.Account, l.own.Account) {
		if _, err = l.loadTrust(ctx); err != nil {
			return err
		}
		if err = l.compareIdentity(l.auth.Load().book, f); err != nil {
			return err
		}
	}
	if o.end <= nowMS() {
		return stale
	}
	return l.commitRevisions(map[string]uint64{l.t.site.slot(f.Account): o.revision})
}

func (l *login) refreshTrust(ctx context.Context) error {
	l.refreshMu.Lock()
	defer l.refreshMu.Unlock()
	if err := context.Cause(l.ctx); err != nil {
		return err
	}
	old := l.auth.Load()
	if old != nil && old.remaining() == 0 {
		l.cancel(stale)
		return stale
	}
	next := &directory{peers: make(map[string]peer), until: ticks() + 60000, wall: nowMS() + 60000}
	// Fetch and validate the complete finite sequence first. No challenges,
	// sync reads or history mutations are triggered by a truncated stream.
	targets, err := l.t.statusTargets(ctx, l.own)
	if err != nil {
		return err
	}
	var baseline trustBook
	if old == nil {
		baseline, err = l.readTrust(ctx)
		if err != nil {
			return err
		}
	} else {
		baseline = old.book
	}

	revisions := make(map[string]uint64, len(targets))
	var conflict bool
	for _, a := range targets {
		slot := l.t.site.slot(a.Account)
		for _, dev := range a.Devices {
			o, e := l.observe(ctx, baseline, a.Account, dev, a.Root, revisions[slot])
			if e == changed {
				// Keep checking the rest for independently signed denials.
				conflict = true
				continue
			}
			if e != nil {
				return e
			}
			revisions[slot] = o.revision
			next.wall = min(next.wall, o.end)
			next.peers[hx(dev)] = o.peer
		}
	}
	if conflict {
		return changed
	}
	if old = l.auth.Load(); old != nil {
		if err = l.requireCurrent(); err != nil {
			return err
		}
		for id := range old.peers {
			if _, ok := next.peers[id]; !ok {
				return directoryInvalid
			}
		}
	}
	// A second cold read also covers changes during a long first scan.
	// Bind every observed device, including revoked rows, before committing.
	remote, err := l.readTrust(ctx)
	if err != nil {
		return err
	}
	if err = l.bindTrust(next, remote); err != nil {
		return err
	}
	l.enforceHistory(next)
	own, ok := next.peers[hx(l.own.ID)]
	if !ok || !bytes.Equal(own.bundle, l.own.bundle()) {
		l.cancel(revoked)
		return revoked
	}
	if err = l.checkRefresh(ctx, next); err != nil {
		return err
	}
	if err = l.commitRevisions(revisions); err != nil {
		return err
	}
	if err = l.checkRefresh(ctx, next); err != nil {
		return err
	}
	l.install(next)
	return nil
}
func (l *login) checkRefresh(ctx context.Context, next *directory) error {
	if next.remaining() == 0 || l.auth.Load() != nil && l.auth.Load().remaining() == 0 {
		l.cancel(stale)
		return stale
	}
	if err := context.Cause(l.ctx); err != nil {
		return err
	}
	return ctx.Err()
}
