//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"maps"
	"net/http"
	"strings"
	"unicode"
	"unicode/utf8"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type friend struct {
	Account, Root, ID, Hash []byte
	Label                   string
}

func (f friend) same(p friend) bool {
	return bytes.Equal(f.ID, p.ID) && bytes.Equal(f.Account, p.Account) && bytes.Equal(f.Root, p.Root) && bytes.Equal(f.Hash, p.Hash)
}
func validLabel(s string) bool {
	// A server nickname can contain up to 80 Unicode code points.
	if utf8.RuneCountInString(s) > 80 || strings.TrimSpace(s) != s || !utf8.ValidString(s) {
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

// A removal belongs to the active identity in this local vault. A staged
// replacement reads the shared book without inheriting the old device's choice.
func (l *login) localUnverified() map[string]string {
	a := l.v.snapshot().Accounts[l.t.site.slot(l.own.Account)]
	if a == nil || a.Active == nil || !bytes.Equal(a.Active.ID, l.own.ID) {
		return nil
	}
	return a.LocalUnverified
}

// Caller holds refreshMu. Only a successful new SAS may clear a local removal.
// Never merge these entries into the book used by /sync/put.
func (l *login) setLocalVerification(p friend, verified bool) error {
	id, fingerprint := hx(p.ID), hx(p.Hash)
	d := l.auth.Load()
	if verified && d.localUnverified[id] != fingerprint {
		return nil
	}
	if err := l.v.update(func(db *database) error {
		a := db.slot(l.t.site, l.own.Account)
		if a.Active == nil || !bytes.Equal(a.Active.ID, l.own.ID) {
			return changed
		}
		if verified {
			delete(a.LocalUnverified, id)
		} else {
			if a.LocalUnverified == nil {
				a.LocalUnverified = make(map[string]string)
			}
			a.LocalUnverified[id] = fingerprint
		}
		return nil
	}); err != nil {
		return err
	}
	next := *d
	next.setBook(d.book, l.localUnverified())
	l.install(&next)
	return nil
}

func (l *login) readTrust(ctx context.Context) (trustBook, error) {
	var row store.Sync
	err := l.t.post(ctx, "/sync/get", nil, &row)
	if err != nil {
		if !transient(err) {
			l.cancel(err)
		}
		return trustBook{}, err
	}
	b, err := l.v.acceptSync(l.t.site, l.own, row)
	if err != nil {
		l.cancel(err)
		return trustBook{}, err
	}
	return b, nil
}

// A fresh authenticated read is authoritative even if the edit that follows
// cannot be committed. Never mutate a published map, including on a retry.
func (l *login) publishTrust(b trustBook) error {
	if err := l.requireCurrent(); err != nil {
		return err
	}
	next := *l.auth.Load()
	if err := l.bindTrust(&next, b); err != nil {
		return err
	}
	l.install(&next)
	return nil
}
func (l *login) loadTrust(ctx context.Context) (trustBook, error) {
	b, err := l.readTrust(ctx)
	if err == nil {
		err = l.publishTrust(b)
	}
	return b, err
}

type trustEdit struct {
	// Each attempt starts from a new /sync/get. A comparison conflict for
	// an explicit selection always invalidates its confirmation.
	forget bool
	apply  func(trustBook, map[string]trustRecord) error
	check  func() error
	// For a room comparison, distinguish a committed edit from the fate
	// of the original invitation while the receipt was in flight.
	saved func()
}

func (l *login) changeTrust(ctx context.Context, edit trustEdit) (int64, error) {
	for range 3 {
		b, err := l.loadTrust(ctx)
		if err != nil {
			return 0, err
		}
		next := maps.Clone(b.devices)
		if err = edit.apply(b, next); err != nil {
			return 0, err
		}
		if err = l.checkEdit(ctx, edit); err != nil {
			return 0, err
		}
		// SAS rechecks the latest sync after its signed status request. A
		// no-op must not claim success against an older view either.
		if l.auth.Load().book.version != b.version {
			continue
		}
		if maps.EqualFunc(b.devices, next, sameRecord) {
			if edit.saved != nil {
				edit.saved()
			}
			return b.version, nil
		}
		plain, err := encodeTrust(l.own.Account, next)
		if err != nil {
			return 0, err
		}
		row, err := sealTrust(l.t.site, l.own, b.version, plain)
		clear(plain)
		if err != nil {
			return 0, err
		}
		if err = l.checkEdit(ctx, edit); err != nil {
			return 0, err
		}
		// Once submitted, resolve this exact write even if the user leaves.
		// The login and the transport's per-request timeout still apply.
		settle := ctx
		if edit.saved != nil {
			settle = l.ctx
		}
		var receipt store.Sync
		err = l.t.post(settle, "/sync/put", row, &receipt)
		if status(err, http.StatusConflict) && errors.Is(err, failure("CONFLICT")) {
			if !edit.forget {
				continue
			}
			if _, err = l.loadTrust(ctx); err != nil {
				return 0, err
			}
			return 0, trustChanged
		}
		if err == nil {
			if receipt.Version != row.Version+1 || !bytes.Equal(receipt.Sealed, row.Sealed) {
				l.cancel(changed)
				return 0, changed
			}
			if _, err = l.v.acceptSync(l.t.site, l.own, receipt); err != nil {
				l.cancel(err)
				return 0, err
			}
		} else if !transient(err) && !errors.Is(err, invalid) {
			return 0, err
		}
		// A lost reply is never permission to blindly repeat the write.
		// Only the exact ciphertext at the target version proves this edit.
		fresh, readErr := l.loadTrust(settle)
		if readErr != nil {
			return 0, readErr
		}
		a := l.v.snapshot().Accounts[l.t.site.slot(l.own.Account)]
		if fresh.version != row.Version+1 || a == nil || !bytes.Equal(a.SyncDigest, digest(row.Sealed)) {
			if err != nil && fresh.version == row.Version {
				return 0, err
			}
			return 0, trustChanged
		}
		if edit.saved != nil {
			edit.saved()
		}
		if err = l.checkEdit(ctx, edit); err != nil {
			return 0, err
		}
		return fresh.version, nil
	}
	if _, err := l.loadTrust(ctx); err != nil {
		return 0, err
	}
	return 0, trustChanged
}
func (l *login) checkEdit(ctx context.Context, edit trustEdit) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if err := l.requireCurrent(); err != nil {
		return err
	}
	if edit.check != nil {
		return edit.check()
	}
	return nil
}
func sameRecord(a, b trustRecord) bool {
	return sameTrust(a, b) && a.Platform == b.Platform
}

func sameTrust(a, b trustRecord) bool {
	return bytes.Equal(a.Account, b.Account) && bytes.Equal(a.RootHash, b.RootHash) &&
		bytes.Equal(a.ID, b.ID) && bytes.Equal(a.Hash, b.Hash) && a.Label == b.Label && a.State == b.State
}

func (b trustBook) accountLabel(account []byte) string {
	for _, r := range b.devices {
		if r.State == verifiedDevice && bytes.Equal(r.Account, account) {
			return r.Label
		}
	}
	return ""
}

func setAccountLabel(devices map[string]trustRecord, account []byte, label string) {
	for k, r := range devices {
		if r.State == verifiedDevice && bytes.Equal(r.Account, account) {
			r.Label = label
			devices[k] = r
		}
	}
}

func (l *login) editFriend(ctx context.Context, op string, p friend, label string) error {
	l.refreshMu.Lock()
	defer l.refreshMu.Unlock()
	k := hx(p.ID)
	d := l.auth.Load()
	current := d.book.devices[k]
	if !d.verifiedHere(current) || !bytes.Equal(current.Account, p.Account) || !bytes.Equal(current.Hash, p.Hash) || p.Root != nil && !current.matches(p) {
		return changed
	}
	if op == "remove" {
		return l.setLocalVerification(p, false)
	}
	label = strings.TrimSpace(label)
	if op != "rename" || !validLabel(label) {
		return invalid
	}
	_, err := l.changeTrust(ctx, trustEdit{apply: func(b trustBook, next map[string]trustRecord) error {
		if !sameTrust(current, b.devices[k]) || current.Label != p.Label {
			return changed
		}
		setAccountLabel(next, p.Account, label)
		return nil
	}})
	return err
}

func (x *verification) saveVerified(ctx context.Context, label string) error {
	for {
		if err := x.awaitRoom(ctx); err != nil {
			return err
		}
		if x.saved {
			// Exact readback already succeeded just as a rebuild began.
			return nil
		}
		err := x.writeVerified(ctx, label)
		if err != roomChanging {
			return err
		}
	}
}

// Check the shared record and this device's local decision from invitation
// through confirmation. An older exchange cannot undo a newer removal.
func (x *verification) trustUnchanged() bool {
	d, k := x.login.auth.Load(), hx(x.other.ID)
	// A rename through another verified device must not be overwritten by
	// a pending check for this account's new device.
	return sameTrust(x.invited.book.devices[k], d.book.devices[k]) &&
		x.invited.localUnverified[k] == d.localUnverified[k] &&
		x.invited.book.accountLabel(x.other.Account) == d.book.accountLabel(x.other.Account)
}

func (x *verification) writeVerified(ctx context.Context, label string) error {
	l, p := x.login, x.other
	l.refreshMu.Lock()
	defer l.refreshMu.Unlock()
	if !validLabel(label) || bytes.Equal(p.Account, l.own.Account) {
		return invalid
	}
	k := hx(p.ID)
	if err := x.checkRoom(); err != nil {
		return err
	}
	edit := trustEdit{apply: func(b trustBook, next map[string]trustRecord) error {
		if err := b.check(p.Account, p.Root, p.ID, p.Hash); err != nil {
			return err
		}
		if !x.trustUnchanged() {
			return trustChanged
		}
		if err := l.require(ctx, p); err != nil {
			return err
		}
		r := pinOf(p, verifiedDevice)
		r.Platform = x.room.platform
		next[k] = r
		setAccountLabel(next, p.Account, label)
		return nil
	}}
	var committed bool
	edit.check = x.checkRoom
	edit.saved = func() { committed = true }
	_, err := l.changeTrust(ctx, edit)
	if err == nil || committed {
		// This also runs when the verified record already matches exactly.
		if localErr := l.setLocalVerification(p, true); localErr != nil {
			return localErr
		}
		x.saved = true
	}
	return err
}
