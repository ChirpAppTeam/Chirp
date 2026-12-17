//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"net/http"
	"net/url"
	"slices"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
)

type verification struct {
	room                                           *roomVerification
	saved                                          bool
	invited                                        *directory
	t                                              *tunnel
	login                                          *login
	vault                                          *vault
	purpose                                        string // friend, candidate (new device), issuer (old device)
	id, initial, candidate, issuer, secret, device []byte
	other                                          friend
	qr, code, replacing, replacingPending          string
	until                                          int64
}

func (room *roomVerification) startFriend(ctx context.Context, invitation []byte) (*verification, error) {
	l := room.r.l
	v := &verification{t: l.t, vault: l.v, login: l, purpose: "friend", room: room, invited: l.auth.Load(), until: ticks() + 600000}
	if invitation != nil {
		if len(invitation) != 32 {
			return nil, invalid
		}
		v.id = invitation
		form := obj{"id": v.id, "room_context": room.wire(true)}
		if err := l.t.post(ctx, "/sas/join", form, &v.initial); err != nil {
			return nil, err
		}
		if len(v.initial) == 0 {
			v.end(true)
			return nil, invalid
		}
	} else {
		form := obj{"target": room.other.Account, "target_device": room.other.ID, "room_context": room.wire(false)}
		if err := l.t.post(ctx, "/sas/open", form, &v.id); err != nil {
			return nil, err
		}
	}
	if len(v.id) != 32 {
		return nil, invalid
	}
	if err := room.bind(v.id); err != nil {
		v.end(true)
		return nil, err
	}
	return v, nil
}

func (room *roomVerification) matches(v httpapi.FriendInvitation) bool {
	return room.wire(true).Equal(v.RoomContext) && bytes.Equal(room.other.Account, v.Account) &&
		bytes.Equal(room.other.ID, v.Device) && bytes.Equal(room.other.Hash, v.Fingerprint)
}

// A refresh checks this exact peer without overwriting newer lobby events.
func (room *roomVerification) findInvitation(ctx context.Context) (*httpapi.FriendInvitation, error) {
	l := room.r.l
	var snap httpapi.LobbyState
	if err := l.t.post(ctx, "/state", nil, &snap); err != nil {
		return nil, err
	}
	if err := l.validateLobby(snap); err != nil {
		return nil, err
	}
	var match *httpapi.FriendInvitation
	for _, v := range snap.Invitations {
		if room.matches(v) {
			if match != nil {
				return nil, verificationEnded
			}
			match = &v
		}
	}
	return match, nil
}

func (t *tunnel) startDevice(ctx context.Context, vault *vault) (*verification, error) {
	if e := t.clock.require(); e != nil {
		return nil, e
	}
	db := vault.snapshot()
	if _, ok := db.Attempts[t.site.scope()]; ok || db.Pickup[t.site.scope()] != nil {
		return nil, failure("PICKUP_PENDING")
	}
	secret, e := t.core.call(deviceNew)
	if e != nil {
		return nil, e
	}
	keys, e := t.core.public(secret)
	if e != nil {
		clear(secret)
		return nil, e
	}
	x := &verification{t: t, vault: vault, purpose: "candidate", device: id(), secret: secret, until: ticks() + 300000}
	x.candidate = array(6, "pair-candidate", t.site.SID, t.site.Origin, x.device, keys[0], keys[1], keys[2])
	if e = t.post(ctx, "/sas/open", obj{"candidate": x.candidate}, &x.id); e != nil {
		clear(secret)
		return nil, e
	}
	if len(x.id) != 32 {
		clear(secret)
		return nil, invalid
	}
	x.qr = t.site.link("pair", url.Values{"session": {b64(x.id)}, "hash": {b64(digest(x.candidate))}})
	return x, nil
}
func (l *login) joinDevice(ctx context.Context, link string) (*verification, error) {
	if e := l.t.clock.require(); e != nil {
		return nil, e
	}
	if len(l.own.Chain) >= 8 {
		return nil, failure("DEVICE_CHAIN_LIMIT")
	}
	q, e := parseCode(link, "pair", "sid", "origin", "session", "hash")
	if e != nil || !l.t.site.check(q) {
		return nil, changed
	}
	x := &verification{t: l.t, vault: l.v, login: l, purpose: "issuer", id: un64(q.Get("session"), 32), until: ticks() + 300000}
	hash := un64(q.Get("hash"), 48)
	if x.id == nil || hash == nil {
		return nil, invalid
	}
	if e = l.t.post(ctx, "/sas/join", obj{"id": x.id, "hash": hash}, &x.candidate); e != nil {
		return nil, e
	}
	if !bytes.Equal(digest(x.candidate), hash) {
		x.end(true)
		return nil, changed
	}
	return x, nil
}
func (x *verification) end(cancel bool) {
	clear(x.secret)
	_ = x.t.core.run(sasCancel)
	if cancel {
		ctx, stop := context.WithTimeout(context.Background(), time.Second)
		defer stop()
		_ = x.t.post(ctx, "/sas/cancel", obj{"id": x.id}, nil)
	}
}
func (x *verification) next(ctx context.Context, kind string) ([]byte, error) {
	args := obj{"id": x.id}
	if kind == "watch" {
		args["watch"] = true
	}
	for ticks() < x.until {
		var m struct {
			Kind string `cbor:"kind"`
			Wire []byte `cbor:"wire,omitempty"`
		}
		if e := x.t.post(ctx, "/sas/next", args, &m); e != nil {
			// The relay closes when the other side declines or cancels.
			// Map this only for polling, not for other authorization failures.
			if status(e, http.StatusForbidden) && errors.Is(e, denied) {
				return nil, failure("VERIFICATION_ENDED")
			}
			return nil, e
		}
		if m.Kind == "wait" {
			continue
		}
		if kind == "watch" || m.Kind != kind || ticks() >= x.until {
			return nil, invalid
		}
		// confirm checks the exact tag length and fails verification even
		// when the relay returned a tag envelope without a payload.
		if kind != "tag" && len(m.Wire) == 0 {
			return nil, invalid
		}
		return m.Wire, nil
	}
	return nil, failure("VERIFICATION_ENDED")
}
func (x *verification) send(ctx context.Context, kind string, wire []byte) error {
	if err := x.awaitRoom(ctx); err != nil {
		return err
	}
	if ticks() >= x.until || len(wire) == 0 || len(wire) > 4096 {
		return invalid
	}
	return x.t.post(ctx, "/sas/send", obj{"id": x.id, "kind": kind, "wire": wire}, nil)
}
func (x *verification) checkPeer(ctx context.Context, b []byte) error {
	if x.purpose == "friend" && (x.room == nil || !bytes.Equal(b, x.room.other.bundle)) {
		return changed
	}
	var a, root []byte
	var chain [][]byte
	if fields(b, &a, &root, &chain) != nil || len(a) != 32 || len(root) != 2592 || len(chain) == 0 {
		return invalid
	}
	if x.purpose == "friend" {
		if !bytes.Equal(x.room.other.Account, a) {
			return changed
		}
		l := x.login
		l.refreshMu.Lock()
		defer l.refreshMu.Unlock()
		if _, err := l.loadTrust(ctx); err != nil {
			return err
		}
		if h := l.auth.Load().book.roots[hx(a)]; h != nil && !bytes.Equal(h, digest(root)) {
			return l.conflict(a, nil)
		}
	} else if x.purpose == "candidate" {
		if acc := x.vault.snapshot().Accounts[x.t.site.slot(a)]; acc != nil {
			for _, known := range []*device{acc.Active, acc.Pending} {
				if known != nil && !bytes.Equal(known.Root, root) {
					return changed
				}
			}
		}
	}
	c, e := x.t.core.verify(b)
	if e != nil {
		return e
	}
	if !bytes.Equal(c.Account, a) || !bytes.Equal(c.Hash, digest(chain[len(chain)-1])) {
		return changed
	}
	x.other = friend{Account: a, Root: root, ID: c.ID, Hash: c.Hash}
	switch x.purpose {
	case "friend":
		if err := x.login.compareIdentity(x.login.auth.Load().book, x.other); err != nil {
			return err
		}
		if !x.other.same(x.room.other.friend) {
			return changed
		}
		if err := x.login.require(ctx, x.other); err != nil {
			return err
		}
		if !x.trustUnchanged() {
			return trustChanged
		}
		return nil
	case "candidate":
		d := x.vault.snapshot()
		h := d.History[x.t.site.slot(a)]
		if h.Banned || h.Revoked[hx(c.ID)] {
			return revoked
		}
		choice, err := d.Accounts[x.t.site.slot(a)].replacement()
		if err != nil {
			return err
		}
		x.replacing, x.replacingPending = choice.Active, choice.Pending
		x.issuer = b
	default:
		return invalid
	}
	return nil
}
func (x *verification) exchange(ctx context.Context) error {
	start := x.purpose == "candidate" || x.purpose == "friend" && x.initial == nil
	c := x.t.core
	var out []byte
	var err error
	if start {
		b, e := x.next(ctx, "peer")
		if e != nil {
			return e
		}
		if e = x.checkPeer(ctx, b); e != nil {
			return e
		}
		if x.purpose == "candidate" {
			out, err = c.call(candidateStart, x.candidate, b, x.secret[96:], x.id)
		} else {
			out, err = c.call(sasStart, x.login.own.bundle(), b, x.login.own.Secret[96:])
		}
	} else {
		if x.purpose == "friend" {
			if e := x.checkPeer(ctx, x.initial); e != nil {
				return e
			}
		}
		first, e := x.next(ctx, "flight")
		if e != nil {
			return e
		}
		d := x.login.own
		if x.purpose == "issuer" {
			out, err = c.call(candidateReply, d.bundle(), x.candidate, d.Secret[96:], first, x.id)
		} else {
			out, err = c.call(sasReply, d.bundle(), x.initial, d.Secret[96:], first)
		}
	}
	if err != nil {
		return err
	}
	if err = x.send(ctx, "flight", out); err != nil {
		return err
	}
	b, err := x.next(ctx, "flight")
	if err != nil {
		return err
	}
	out, err = c.call(sasReceive, b)
	if err != nil {
		return err
	}
	if err = x.send(ctx, "flight", out); err != nil {
		return err
	}
	if start {
		last, e := x.next(ctx, "flight")
		if e != nil {
			return e
		}
		final, e := c.call(sasReceive, last)
		if e != nil {
			return e
		}
		if len(final) != 0 {
			return invalid
		}
	}
	code, err := c.call(sasCode)
	if err != nil || len(code) != 14 || code[4] != '-' || code[9] != '-' {
		return invalid
	}
	x.code = string(code)
	return x.awaitRoom(ctx)
}
func (x *verification) compareView() obj {
	name := ""
	if x.purpose == "issuer" {
		return obj{"id": hx(x.id), "code": x.code, "purpose": x.purpose, "account": hx(x.login.own.Account),
			"fingerprint": hx(digest(x.candidate)), "name": x.login.profile(hx(x.login.own.Account)).DisplayName}
	}
	if x.login != nil {
		name = x.login.profile(hx(x.other.Account)).DisplayName
	}
	return obj{"id": hx(x.id), "purpose": x.purpose, "code": x.code, "name": name, "account": hx(x.other.Account), "device": hx(x.other.ID), "fingerprint": hx(x.other.Hash), "replace": x.replacing, "replacePending": x.replacingPending}
}
func (x *verification) confirm(ctx context.Context, code, label, replace string) (obj, error) {
	if x.code == "" || code != x.code || replace != x.replacing || ticks() >= x.until {
		return nil, changed
	}
	if x.purpose != "friend" {
		if err := x.t.clock.require(); err != nil {
			return nil, err
		}
	}
	if x.purpose == "friend" && !validLabel(label) {
		return nil, failure("INVALID_LABEL")
	}
	if x.purpose == "candidate" {
		if err := x.rememberCandidate(); err != nil {
			return nil, err
		}
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if err := x.awaitRoom(ctx); err != nil {
		return nil, err
	}
	tag, e := x.t.core.call(sasConfirm, []byte(code))
	if e != nil {
		return nil, e
	}
	if e = x.send(ctx, "tag", tag); e != nil {
		return nil, e
	}
	peerTag, e := x.next(ctx, "tag")
	if e != nil {
		return nil, e
	}
	if len(peerTag) != 48 {
		return nil, x.badTag(invalid)
	}
	proof, e := x.t.core.call(sasFinish, peerTag)
	if e != nil {
		return nil, x.badTag(e)
	}
	defer clear(proof)
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	switch x.purpose {
	case "friend":
		if len(proof) != 48 || !bytes.Equal(proof, x.other.Hash) {
			return nil, x.badTag(changed)
		}
		if e = x.saveVerified(ctx, label); e != nil {
			return nil, e
		}
		return obj{"saved": true}, nil
	case "candidate":
		if len(proof) != 80 || !bytes.Equal(proof[:48], x.other.Hash) {
			return nil, changed
		}
		claim, e := x.next(ctx, "claim")
		if e != nil {
			return nil, e
		}
		if len(claim) != 32 {
			return nil, invalid
		}
		if e = x.vault.update(func(d *database) error {
			k := x.t.site.scope()
			if d.Pickup[k] != nil {
				return failure("PICKUP_PENDING")
			}
			d.Pickup[k] = &pickup{Issuer: x.issuer, Claim: claim, Key: bytes.Clone(proof[48:]), ID: x.device,
				Secret: bytes.Clone(x.secret), Replacing: replace, ReplacingPending: x.replacingPending}
			return nil
		}); e != nil {
			return nil, e
		}
		d, e := x.t.collect(ctx, x.vault)
		if e != nil {
			return nil, e
		}
		defer d.wipe()
		return d.summary(), nil
	case "issuer":
		return x.issueChild(ctx, proof)
	}
	return nil, invalid
}

// The confirmation authenticates this SAS exchange, independently of MLS.
func (x *verification) badTag(err error) error {
	if x.purpose != "friend" {
		return err
	}
	return failure("SAS_TAG_INVALID")
}
func (x *verification) issueChild(ctx context.Context, proof []byte) (obj, error) {
	if e := x.t.clock.require(); e != nil {
		return nil, e
	}
	if len(proof) != 80 || !bytes.Equal(proof[:48], digest(x.candidate)) {
		return nil, changed
	}
	var version uint64
	var kind, origin string
	var sid, dev, sig, loginKey, peerKey []byte
	if fields(x.candidate, &version, &kind, &sid, &origin, &dev, &sig, &loginKey, &peerKey) != nil || version != 6 || kind != "pair-candidate" || !bytes.Equal(sid, x.t.site.SID) || origin != x.t.site.Origin || len(dev) != 32 {
		return nil, invalid
	}
	l := x.login
	d := l.own
	l.refreshMu.Lock()
	defer l.refreshMu.Unlock()
	if e := l.require(ctx, friend{Account: d.Account, Root: d.Root, ID: d.ID, Hash: d.fingerprint()}); e != nil {
		return nil, e
	}
	cert, e := x.t.core.call(issue, d.bundle(), d.Secret[:32], dev, sig, loginKey, peerKey)
	if e != nil {
		return nil, e
	}
	box, e := cryptBox(proof[48:], d.Sync, dev, true)
	if e != nil {
		return nil, e
	}
	fp := hx(digest(cert))
	if e = x.vault.update(func(db *database) error {
		a := db.slot(x.t.site, d.Account)
		if !slices.Contains(a.Review, fp) {
			a.Review = append(a.Review, fp)
		}
		return nil
	}); e != nil {
		return nil, e
	}
	var claim []byte
	if e = x.t.clock.require(); e != nil {
		return nil, e
	}
	if e = x.t.post(ctx, "/pair", obj{"cert": cert, "box": box}, &claim); e != nil {
		return nil, failure("PAIR_REVIEW_REQUIRED")
	}
	defer clear(claim)
	if len(claim) != 32 || x.send(ctx, "claim", claim) != nil {
		return nil, failure("PAIR_REVIEW_REQUIRED")
	}
	return obj{"issued": true, "fingerprint": fp, "id": hx(dev)}, nil
}
