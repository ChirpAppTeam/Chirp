//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"strings"
	"unicode"
	"unicode/utf8"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type cert struct{ Account, ID, Sign, Login, Peer, Hash []byte }

func (c *core) verify(bundle []byte) (cert, error) {
	b, err := c.call(verifyDevice, bundle)
	if err != nil {
		return cert{}, err
	}
	var a cert
	if fields(b, &a.Account, &a.ID, &a.Sign, &a.Login, &a.Peer, &a.Hash) != nil || len(a.Account) != 32 || len(a.ID) != 32 || len(a.Hash) != 48 {
		return cert{}, invalid
	}
	return a, nil
}
func (c *core) public(secret []byte) ([][]byte, error) {
	if len(secret) != 160 {
		return nil, invalid
	}
	s, e := c.call(signPublic, secret[:32])
	if e != nil {
		return nil, e
	}
	l, e := c.call(kemPublic, secret[32:96])
	if e != nil {
		return nil, e
	}
	p, e := c.call(kemPublic, secret[96:])
	if e != nil {
		return nil, e
	}
	return [][]byte{s, l, p}, nil
}
func (c *core) verifyLocal(d *device) error {
	if d == nil || len(d.Sync) != 32 || len(d.Secret) != 160 {
		return invalid
	}
	verified, e := c.verify(d.bundle())
	if e != nil {
		return e
	}
	keys, e := c.public(d.Secret)
	if e != nil {
		return e
	}
	if !bytes.Equal(verified.Account, d.Account) || !bytes.Equal(verified.ID, d.ID) || !bytes.Equal(verified.Hash, d.fingerprint()) ||
		!bytes.Equal(verified.Sign, keys[0]) || !bytes.Equal(verified.Login, keys[1]) || !bytes.Equal(verified.Peer, keys[2]) {
		return changed
	}
	return nil
}
func (c *core) issueRoot(material []byte) (*device, error) {
	if len(material) != 96 {
		return nil, invalid
	}
	root, e := c.call(signPublic, material[:32])
	if e != nil {
		return nil, e
	}
	secret, e := c.call(deviceNew)
	if e != nil {
		return nil, e
	}
	d := &device{Account: bytes.Clone(material[64:]), Root: root, ID: id(), Chain: [][]byte{}, Secret: secret, Sync: bytes.Clone(material[32:64]), Request: hx(id())}
	ok := false
	defer func() {
		if !ok {
			d.wipe()
		}
	}()
	keys, e := c.public(secret)
	if e != nil {
		return nil, e
	}
	leaf, e := c.call(issue, d.bundle(), material[:32], d.ID, keys[0], keys[1], keys[2])
	if e != nil {
		return nil, e
	}
	d.Chain = [][]byte{leaf}
	if e = c.verifyLocal(d); e != nil {
		return nil, e
	}
	ok = true
	return d, nil
}

type enrollment struct {
	device *device
	backup []byte
	site   site
}

func validName(name string) bool {
	if name == "" || strings.TrimSpace(name) != name || !utf8.ValidString(name) || utf8.RuneCountInString(name) > 80 {
		return false
	}
	visible := false
	for _, r := range name {
		if unicode.IsControl(r) || unicode.In(r, unicode.Bidi_Control, unicode.Zl, unicode.Zp) {
			return false
		}
		if !unicode.IsSpace(r) && !unicode.IsMark(r) && r != '\u2800' && !unicode.In(r, unicode.Cf, unicode.Other_Default_Ignorable_Code_Point, unicode.Variation_Selector) {
			visible = true
		}
	}
	return visible
}
func (t *tunnel) enroll(name string, password, file []byte, recovering bool) (*enrollment, error) {
	if len(password) < 16 || len(password) > 1024 {
		return nil, failure("INVALID_PASSWORD")
	}
	var material, backup []byte
	var e error
	if recovering {
		if len(file) == 0 || len(file) > 4096 {
			return nil, invalid
		}
		material, e = t.core.call(restoreKey, []byte("chirpkey"), password, file)
		if e != nil {
			return nil, failure("RECOVERY_INVALID")
		}
	} else {
		name = strings.TrimSpace(name)
		if !validName(name) {
			return nil, failure("INVALID_NAME")
		}
		material, e = t.core.call(accountNew)
		if e != nil {
			return nil, e
		}
		backup, e = t.core.call(backupKey, []byte("chirpkey"), password, material)
	}
	defer clear(material)
	if e != nil {
		return nil, e
	}
	d, e := t.core.issueRoot(material)
	if e != nil {
		return nil, e
	}
	if recovering {
		d.Kind = "recover"
		d.Confirmed = true
	} else {
		d.Kind = "register"
		d.Name = name
	}
	return &enrollment{d, backup, t.site}, nil
}
func (en *enrollment) readBack(t *tunnel, password, file []byte) error {
	d := en.device
	if !t.site.same(en.site) || d.Kind != "register" {
		return invalid
	}
	d.Confirmed = false
	if len(file) == 0 || !bytes.Equal(file, en.backup) {
		return changed
	}
	material, e := t.core.call(restoreKey, []byte("chirpkey"), password, file)
	if e != nil || len(material) != 96 {
		return failure("RECOVERY_INVALID")
	}
	defer clear(material)
	root, e := t.core.call(signPublic, material[:32])
	if e != nil || !bytes.Equal(root, d.Root) || !bytes.Equal(material[64:], d.Account) || !bytes.Equal(material[32:64], d.Sync) {
		return changed
	}
	d.Confirmed = true
	return nil
}

// Replacing the pending key happens at submission. Replacing a known-good
// identity is deferred until login and the signed directory both succeed.
type identityReplacement struct{ Active, Pending string }

func (a *account) replacement() (identityReplacement, error) {
	var r identityReplacement
	if a == nil {
		return r, nil
	}
	if a.Pending != nil {
		if a.Pending.Kind == "register" {
			return r, failure("ACTIVATION_REQUIRED")
		}
		r.Pending = hx(a.Pending.fingerprint())
	}
	if a.Active != nil {
		r.Active = hx(a.Active.fingerprint())
	}
	return r, nil
}
func (a *account) savePending(d *device, approved identityReplacement) error {
	for _, old := range []*device{a.Active, a.Pending} {
		if old != nil && (!bytes.Equal(d.Account, old.Account) || !bytes.Equal(d.Root, old.Root) || !bytes.Equal(d.Sync, old.Sync)) {
			return changed
		}
	}
	if !d.Confirmed || len(d.leaf()) == 0 {
		return failure("BACKUP_NOT_CONFIRMED")
	}
	if old := a.Pending; old != nil && bytes.Equal(old.ID, d.ID) && old.Request == d.Request &&
		old.Kind == d.Kind && old.Name == d.Name && bytes.Equal(old.bundle(), d.bundle()) {
		return unchanged
	}
	expected, err := a.replacement()
	if err != nil {
		return err
	}
	if expected != approved {
		return failure("REPLACEMENT_REQUIRED")
	}
	duplicate := *d
	duplicate.Secret = bytes.Clone(d.Secret)
	duplicate.Sync = bytes.Clone(d.Sync)
	a.Pending.wipe()
	a.Pending = &duplicate
	return nil
}
func (v *vault) stage(s site, d *device, approved identityReplacement) error {
	return v.update(func(db *database) error {
		return db.slot(s, d.Account).savePending(d, approved)
	})
}
func (t *tunnel) receipt(ctx context.Context, d *device, submit bool) (store.Request, error) {
	var r store.Request
	if d == nil || !d.Confirmed || key(d.Request) == nil || d.Kind != "register" && d.Kind != "recover" {
		return r, invalid
	}
	if e := t.core.verifyLocal(d); e != nil {
		return r, e
	}
	var err error
	if submit {
		err = t.post(ctx, "/"+d.Kind, store.Application{ID: d.Request, Account: d.Account, Root: d.Root, Cert: d.leaf(), Name: d.Name}, &r)
	} else {
		err = t.post(ctx, "/request", obj{"request": d.Request}, &r)
	}
	if err != nil {
		return r, err
	}
	if r.ID != d.Request || r.Kind != d.Kind || !bytes.Equal(r.Account, d.Account) || r.Fingerprint != hx(d.fingerprint()) ||
		(d.Kind == "register" && d.Name != r.Name) || (r.State != "pending" && r.State != "approved" && r.State != "rejected") {
		return store.Request{}, changed
	}
	return r, nil
}

type loginCondition struct {
	remember *bool
	previous []byte
	idle     bool
}

// Only a 409 from the conditional /login itself can offer a new idle-only
// session. Errors from lookup, /me or a later refresh do not authorize it.
type forgottenLogin struct{ *serviceError }

func (e *forgottenLogin) Unwrap() error { return e.serviceError }

type me struct {
	Account []byte `cbor:"account"`
	Device  []byte `cbor:"device"`
	Name    string `cbor:"name"`
	Admin   bool   `cbor:"is_admin"`
}

func (t *tunnel) proof(ctx context.Context, d *device, path string) ([]byte, error) {
	if e := t.clock.require(); e != nil {
		return nil, e
	}
	var ciphertext []byte
	e := t.post(ctx, path+"/challenge", obj{"account": d.Account, "device": d.ID}, &ciphertext)
	if e != nil {
		return nil, e
	}
	if len(ciphertext) != 1568 {
		return nil, invalid
	}
	if e := t.clock.require(); e != nil {
		return nil, e
	}
	return t.core.call(loginProof, d.bundle(), d.Secret[32:96], ciphertext)
}
func (t *tunnel) authenticate(ctx context.Context, d *device, condition loginCondition) (me, []byte, error) {
	var user me
	if e := t.clock.require(); e != nil {
		return user, nil, e
	}
	if e := t.core.verifyLocal(d); e != nil {
		return user, nil, e
	}
	if d.Request != "" {
		r, e := t.receipt(ctx, d, false)
		if missingApplication(e) {
			return user, nil, failure("APPLICATION_NOT_RECEIVED")
		}
		if e != nil {
			return user, nil, e
		}
		if r.State == "rejected" {
			return user, nil, failure("REGISTRATION_REJECTED")
		}
		if r.State != "approved" {
			return user, nil, failure("REGISTRATION_PENDING")
		}
		if d.Kind == "register" {
			mac, err := t.proof(ctx, d, "/activate")
			if err == nil {
				defer clear(mac)
				if err = t.post(ctx, "/activate", obj{"mac": mac, "backup_confirmed": true}, nil); err != nil {
					return user, nil, err
				}
			} else if !status(err, 403) || !errors.Is(err, denied) {
				return user, nil, err
			}
		}
	}
	proof, e := t.proof(ctx, d, "/login")
	if e != nil {
		return user, nil, e
	}
	defer clear(proof)
	form := obj{"mac": proof}
	if condition.previous != nil {
		if len(condition.previous) != 32 || condition.idle {
			return user, nil, invalid
		}
		form["previous"] = condition.previous
	} else if condition.idle {
		form["only_if_idle"] = true
	}
	var response struct {
		Marker []byte `cbor:"continuity"`
	}
	if e = t.clock.require(); e != nil {
		return user, nil, e
	}
	if e = t.post(ctx, "/login", form, &response); e != nil {
		var service *serviceError
		if condition.previous != nil && errors.As(e, &service) && service.status == 409 && service.code == "LOGIN_EXPIRED" {
			return user, nil, &forgottenLogin{service}
		}
		return user, nil, e
	}
	if len(response.Marker) != 32 || condition.previous != nil && !bytes.Equal(condition.previous, response.Marker) {
		return user, nil, changed
	}
	if e = t.post(ctx, "/me", nil, &user); e != nil {
		return user, nil, e
	}
	if !bytes.Equal(d.Account, user.Account) || !bytes.Equal(d.ID, user.Device) || user.Name == "" {
		return me{}, nil, changed
	}
	return user, response.Marker, nil
}
func (v *vault) promote(s site, d *device, profile store.MemberProfile, remember *bool) error {
	return v.update(func(db *database) error {
		a := db.slot(s, d.Account)
		if a.Pending != nil && bytes.Equal(d.ID, a.Pending.ID) {
			a.Active, a.Pending = a.Pending, nil
			a.LocalUnverified = nil
		}
		if a.Active == nil || !bytes.Equal(a.Active.ID, d.ID) {
			return changed
		}
		a.Active.Request = ""
		a.Active.Correctable = false
		a.Active.Kind = ""
		a.Active.Name = profile.DisplayName
		if attempt, ok := db.Attempts[s.scope()]; ok && attempt.matches(d) {
			delete(db.Attempts, s.scope())
		}
		slot, device := s.slot(d.Account), hx(a.Active.ID)
		if db.Launch.matches(slot, device) {
			db.Launch.updateAvatar(profile.AvatarRevision, nil)
			if remember != nil {
				db.Launch.Enabled = *remember
			}
		} else if remember != nil {
			db.Launch = &launchChoice{Slot: slot, Device: device, Enabled: *remember}
		}
		return nil
	})
}
