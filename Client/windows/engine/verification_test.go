//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"errors"
	"path/filepath"
	"testing"
	"time"
)

func both(t *testing.T, fn func(*verification) error, x, y *verification) {
	t.Helper()
	a := make(chan error, 2)
	go func() { a <- fn(x) }()
	go func() { a <- fn(y) }()
	e := <-a
	if e != nil {
		t.Errorf("first exchange: %v", e)
	}
	check(t, <-a)
	if e != nil {
		t.FailNow()
	}
}
func exchange(t *testing.T, x, y *verification) {
	t.Helper()
	ctx, stop := context.WithTimeout(t.Context(), 5*time.Second)
	defer stop()
	defer x.end(false)
	defer y.end(false)
	both(t, func(v *verification) error { return v.exchange(ctx) }, x, y)
	if x.code != y.code || len(x.code) != 14 {
		t.Fatal("SAS mismatch")
	}
	both(t, func(v *verification) error { _, e := v.confirm(ctx, v.code, "Friend", ""); return e }, x, y)
}
func verifyFriends(t *testing.T, a, b *login) {
	t.Helper()
	ctx := t.Context()
	x, e := a.startFriend(ctx, friend{Account: b.own.Account, ID: b.own.ID, Hash: b.own.fingerprint()}, nil)
	check(t, e)
	inv, e := b.invitation(ctx, hx(x.id), friend{})
	check(t, e)
	y, e := b.startFriend(ctx, friend{Account: inv.Account, ID: inv.Device, Hash: inv.Fingerprint}, inv.ID)
	check(t, e)
	exchange(t, x, y)
	check(t, a.refresh(ctx))
	check(t, b.refresh(ctx))
	if _, s := a.auth.Load().lookup(hx(b.user.Account), b.user.Device); s != "trusted" {
		t.Fatal("missing trust")
	}
}
func TestFriendAndPairing(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	a, _ := f.register(t, "Alex", nil)
	b, _ := f.register(t, "Blair", a)
	verifyFriends(t, a, b)
	original := b.auth.Load().friends[0]
	check(t, b.editFriend(ctx, "rename", original, "备注"))
	if b.editFriend(ctx, "rename", original, "stale") == nil {
		t.Fatal("stale label")
	}
	c, v := f.connect(t)
	x, e := c.startDevice(ctx, v)
	check(t, e)
	if _, e = c.site.verifyLink(x.qr); e == nil {
		t.Fatal("wrong QR purpose")
	}
	y, e := b.joinDevice(ctx, x.qr)
	check(t, e)
	exchange(t, x, y)
	paired := v.snapshot().Accounts[f.s.slot(b.user.Account)].Pending
	if paired == nil || !bytes.Equal(paired.Sync, b.own.Sync) || len(paired.Chain) != 2 {
		t.Fatal("pairing not staged")
	}
	l, e := c.signIn(ctx, v, paired, loginCondition{})
	check(t, e)
	if len(l.auth.Load().friends) != 1 || l.auth.Load().friends[0].Label != "备注" {
		t.Fatal("private friend list not synced")
	}
	check(t, l.revoke(ctx, hx(b.own.ID), hx(b.own.fingerprint())))
	check(t, a.refresh(ctx))
	if _, s := a.auth.Load().lookup(hx(b.own.Account), b.own.ID); s != "unavailable" {
		t.Fatal("revoked peer still allowed")
	}
	if _, s := a.auth.Load().lookup(hx(b.own.Account), paired.ID); s != "missing" {
		t.Fatal("trust followed account")
	}
	check(t, l.editFriend(ctx, "remove", original, ""))
	if len(l.auth.Load().friends) != 0 {
		t.Fatal("removed friend")
	}
}

func TestRevokeNewlyPairedDeviceBeforeDirectoryRefresh(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	issuer, _ := f.register(t, "Cove", nil)
	conn, v := f.connect(t)
	candidate, err := conn.startDevice(ctx, v)
	check(t, err)
	parent, err := issuer.joinDevice(ctx, candidate.qr)
	check(t, err)
	exchange(t, candidate, parent)
	child := v.snapshot().Accounts[f.s.slot(issuer.own.Account)].Pending
	if child == nil {
		t.Fatal("missing paired identity")
	}
	id, fingerprint := hx(child.ID), hx(child.fingerprint())
	if _, exists := issuer.auth.Load().peers[id]; exists {
		t.Fatal("test requires the directory from before pairing")
	}
	list, err := issuer.devices(ctx, false)
	check(t, err)
	if len(list) != 2 {
		t.Fatal("newly issued device should be visible")
	}
	if err = issuer.revoke(ctx, id, hx(issuer.own.fingerprint())); !errors.Is(err, changed) {
		t.Fatal("mismatched fingerprint", err)
	}
	if err = issuer.revoke(ctx, hx(issuer.own.ID), hx(issuer.own.fingerprint())); !errors.Is(err, changed) {
		t.Fatal("revoked own device", err)
	}
	check(t, issuer.revoke(ctx, id, fingerprint))
	list, err = issuer.devices(ctx, false)
	check(t, err)
	for _, row := range list {
		if row["id"] == id && row["fingerprint"] == fingerprint && row["revoked"] == true {
			return
		}
	}
	t.Fatal("revocation not reflected by the site")
}

func TestDeclinedInvitationEndsVerification(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	a, _ := f.register(t, "Cove", nil)
	b, _ := f.register(t, "Lake", a)
	x, err := a.startFriend(ctx, friend{Account: b.own.Account}, nil)
	check(t, err)
	defer x.end(false)
	check(t, b.t.post(ctx, "/sas/decline", obj{"id": x.id}, nil))
	if _, err = x.next(ctx, "peer"); !errors.Is(err, failure("VERIFICATION_ENDED")) {
		t.Fatal("declined invitation should end verification", err)
	}
}

func TestVaultLockAndFloors(t *testing.T) {
	v, e := loadVault(t.TempDir(), testProtection)
	check(t, e)
	s := site{Origin: "https://example.org", Authority: "example.org:443", SID: id(), Pin: digest(id())}
	check(t, v.remember(s, 3))
	if !errors.Is(v.remember(s, 2), stale) {
		t.Fatal("generation rollback")
	}
	k, e := rsa.GenerateKey(rand.Reader, 2048)
	check(t, e)
	pk, e := x509.MarshalPKIXPublicKey(&k.PublicKey)
	check(t, e)
	w, e := v.prepareHello(pk)
	check(t, e)
	sk, e := rsa.DecryptPKCS1v15(rand.Reader, k, w)
	check(t, e)
	check(t, v.setHello(sk, true))
	v, e = loadVault(filepath.Dir(v.path), testProtection)
	check(t, e)
	if v.snapshot() != nil || v.unlock(id()) == nil {
		t.Fatal("opened locked data")
	}
	check(t, v.unlock(sk))
	if !v.snapshot().Last.same(s) {
		t.Fatal("site did not survive locking")
	}
	check(t, v.setHello(sk, false))
}
