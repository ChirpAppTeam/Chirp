//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"math"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type friend struct {
	_                       struct{} `cbor:",toarray"`
	Account, Root, ID, Hash []byte
	Label                   string
}

func (f friend) same(p friend) bool {
	return bytes.Equal(f.ID, p.ID) && bytes.Equal(f.Account, p.Account) && bytes.Equal(f.Root, p.Root) && bytes.Equal(f.Hash, p.Hash)
}
func (f friend) link(s site) string {
	return s.link("verify", map[string][]string{"account": {b64(f.Account)}, "device": {b64(f.ID)}, "fingerprint": {b64(f.Hash)}})
}
func (s site) verifyLink(raw string) (friend, error) {
	q, e := parseCode(raw, "verify", "origin", "sid", "account", "device", "fingerprint")
	if e != nil || !s.check(q) {
		return friend{}, changed
	}
	f := friend{Account: un64(q.Get("account"), 32), ID: un64(q.Get("device"), 32), Hash: un64(q.Get("fingerprint"), 48)}
	if f.Account == nil || f.ID == nil || f.Hash == nil {
		return friend{}, invalid
	}
	return f, nil
}
func validLabel(s string) bool {
	if len(s) > 64 || strings.TrimSpace(s) != s || !utf8.ValidString(s) {
		return false
	}
	visible := false
	for _, r := range s {
		if unicode.IsControl(r) || unicode.In(r, unicode.Bidi_Control, unicode.Zl, unicode.Zp) {
			return false
		}
		if !unicode.IsSpace(r) && !unicode.In(r, unicode.Cf, unicode.Other_Default_Ignorable_Code_Point, unicode.Variation_Selector) {
			visible = true
		}
	}
	return visible
}
func openFriends(d *device, row store.Sync, previous *account) ([]friend, error) {
	if row.Version < 0 || previous != nil && (row.Version < previous.Version || row.Version == previous.Version && row.Version > 0 && !bytes.Equal(digest(row.Sealed), previous.SyncDigest)) {
		return nil, stale
	}
	if row.Version == 0 {
		if row.Sealed != nil {
			return nil, invalid
		}
		return []friend{}, nil
	}
	b, e := cryptBox(d.Sync, row.Sealed, array(d.Account, uint64(row.Version)), false)
	if e != nil {
		return nil, e
	}
	defer clear(b)
	var list []friend
	if unpack(b, &list) != nil || list == nil {
		return nil, invalid
	}
	seen := map[string]bool{}
	roots := map[string][]byte{}
	for _, p := range list {
		if len(p.Account) != 32 || len(p.Root) != 2592 || len(p.ID) != 32 || len(p.Hash) != 48 || !validLabel(p.Label) || seen[hx(p.ID)] || bytes.Equal(p.Account, d.Account) {
			return nil, invalid
		}
		if old := roots[hx(p.Account)]; old != nil && !bytes.Equal(old, p.Root) {
			return nil, changed
		}
		seen[hx(p.ID)] = true
		roots[hx(p.Account)] = p.Root
	}
	return list, nil
}
func (v *vault) acceptSync(s site, d *device, row store.Sync) ([]friend, error) {
	k := s.slot(d.Account)
	old := v.snapshot().Accounts[k]
	list, e := openFriends(d, row, old)
	if e != nil {
		return nil, e
	}
	if row.Version == 0 {
		return list, nil
	}
	hash := digest(row.Sealed)
	e = v.update(func(db *database) error {
		a := db.slot(s, d.Account)
		if row.Version < a.Version {
			return stale
		}
		if row.Version == a.Version {
			if !bytes.Equal(a.SyncDigest, hash) {
				return stale
			}
			return unchanged
		}
		a.Version = row.Version
		a.SyncDigest = hash
		return nil
	})
	return list, e
}
func (l *login) readFriends(ctx context.Context) ([]friend, int64, error) {
	var data store.Sync
	if e := l.t.post(ctx, "/sync/get", nil, &data); e != nil {
		if !transient(e) {
			l.cancel(e)
		}
		return nil, 0, e
	}
	list, e := l.v.acceptSync(l.t.site, l.own, data)
	if e != nil {
		l.cancel(e)
	}
	return list, data.Version, e
}

// Caller serializes with refreshMu. Publish a fresh read even when the
// following edit fails, and never let a pending local edit mutate this list.
func (l *login) publishFriends(list []friend) error {
	if err := l.requireCurrent(); err != nil {
		return err
	}
	next := *l.auth.Load()
	next.friends = list
	l.install(&next)
	return nil
}

// Serialize CAS and directory installation within this login. A stale rename
// cannot reintroduce an entry removed by another device.
func (l *login) editFriend(ctx context.Context, op string, p friend, label string) error {
	return l.updateFriend(ctx, op, p, label, nil)
}
func (l *login) updateFriend(ctx context.Context, op string, p friend, label string, target *roomVerification) error {
	l.refreshMu.Lock()
	defer l.refreshMu.Unlock()
	list, version, e := l.readFriends(ctx)
	if e != nil {
		return e
	}
	if e = l.publishFriends(list); e != nil {
		return e
	}
	list = slices.Clone(list)
	label = strings.TrimSpace(label)
	if version == math.MaxInt64 || bytes.Equal(p.Account, l.own.Account) || op != "remove" && !validLabel(label) {
		return invalid
	}
	index := -1
	for i, f := range list {
		if bytes.Equal(f.Account, p.Account) && !bytes.Equal(f.Root, p.Root) {
			return changed
		}
		if bytes.Equal(f.ID, p.ID) {
			if !f.same(p) {
				return changed
			}
			index = i
		}
	}
	switch op {
	case "verify":
		if e = l.require(ctx, p); e != nil {
			return e
		}
		p.Label = label
		if index >= 0 {
			list[index] = p
		} else {
			list = append(list, p)
		}
	case "rename":
		if index < 0 || list[index].Label != p.Label {
			return changed
		}
		list[index].Label = label
	case "remove":
		// Removal targets the certificate. A private label edited on
		// another device must not prevent withdrawing that trust.
		if index < 0 {
			return nil
		}
		list = slices.Delete(list, index, index+1)
	default:
		return invalid
	}
	plain := pack(list)
	defer clear(plain)
	if len(plain) > (256<<10)-64 {
		return failure("FRIEND_LIST_FULL")
	}
	sealed, e := cryptBox(l.own.Sync, plain, array(l.own.Account, uint64(version+1)), true)
	if e != nil {
		return e
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	if err := target.check(); err != nil {
		return err
	}
	var receipt store.Sync
	if e = l.t.post(ctx, "/sync/put", store.Sync{Version: version, Sealed: sealed}, &receipt); e != nil {
		return e
	}
	if receipt.Version != version+1 || !bytes.Equal(receipt.Sealed, sealed) {
		l.cancel(changed)
		return changed
	}
	list, e = l.v.acceptSync(l.t.site, l.own, receipt)
	if e != nil {
		l.cancel(e)
		return e
	}
	return l.publishFriends(list)
}
