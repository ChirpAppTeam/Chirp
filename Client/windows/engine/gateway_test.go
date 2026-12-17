//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"crypto/sha512"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpserver"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func check(t *testing.T, e error) {
	t.Helper()
	if e != nil {
		t.Fatal(e)
	}
}

type fixture struct {
	server *httptest.Server
	db     *store.Store
	keys   *authorization.Server
	s      site
}

var password = []byte("synthetic-test-file-key")

func gateway(t *testing.T) *fixture {
	t.Helper()
	ctx := t.Context()
	dir := t.TempDir()
	db, e := store.Open(ctx, filepath.Join(dir, "test.db"))
	check(t, e)
	t.Cleanup(func() { db.Close() })
	server := httptest.NewUnstartedServer(nil)
	origin := "https://" + server.Listener.Addr().String()
	instance, e := authorization.Init(ctx, db, origin, filepath.Join(dir, "test.chirproot"), password)
	check(t, e)
	keys, e := authorization.Load(ctx, db)
	check(t, e)
	g, e := httpserver.NewGateway(ctx, db, keys, slog.New(slog.NewTextHandler(io.Discard, nil)))
	check(t, e)
	server.Config.Handler = g
	server.StartTLS()
	t.Cleanup(func() { g.Close(); server.Close() })
	s, e := parseSite(authorization.Invite(instance))
	check(t, e)
	return &fixture{server, db, keys, s}
}
func (f *fixture) transport() *http.Transport {
	tr := outerTransport()
	tr.TLSClientConfig = f.server.Client().Transport.(*http.Transport).TLSClientConfig.Clone()
	tr.Proxy = nil
	return tr
}
func testProtection(b []byte, encrypt bool) ([]byte, error) {
	k := sha512.Sum512_256([]byte("fixture only"))
	return cryptBox(k[:], b, []byte("tests"), encrypt)
}
func (f *fixture) connect(t *testing.T) (*tunnel, *vault) {
	v, e := loadVault(t.TempDir(), testProtection)
	check(t, e)
	a, e := dial(t.Context(), f.s, 0, f.transport())
	check(t, e)
	a.clock = fixtureClock()
	check(t, v.remember(f.s, a.gen))
	t.Cleanup(a.close)
	return a, v
}
func (f *fixture) register(t *testing.T, name string, admin *login) (*login, []byte) {
	ctx := t.Context()
	a, v := f.connect(t)
	en, e := a.enroll(name, password, nil, false)
	check(t, e)
	if v.stage(a.site, en.device, identityReplacement{}) == nil {
		t.Fatal("registration without readback")
	}
	bad := bytes.Clone(en.backup)
	bad[len(bad)-1] ^= 1
	if en.readBack(a, password, bad) == nil {
		t.Fatal("wrong file accepted")
	}
	check(t, en.readBack(a, password, en.backup))
	check(t, v.stage(a.site, en.device, identityReplacement{}))
	en.device.wipe()
	v, e = loadVault(filepath.Dir(v.path), testProtection)
	check(t, e)
	d := v.snapshot().Accounts[a.site.slot(en.device.Account)].Pending
	receipt, e := a.receipt(ctx, d, true)
	check(t, e)
	if receipt.State != "pending" {
		t.Fatal("expected pending")
	}
	again, e := a.receipt(ctx, d, false)
	check(t, e)
	if again.ID != receipt.ID {
		t.Fatal("request identity changed")
	}
	if admin == nil {
		check(t, f.db.Bootstrap(ctx, f.keys.Instance.Site, receipt.ID, receipt.Fingerprint))
	} else {
		f.approve(t, admin, receipt)
	}
	l, e := a.signIn(ctx, v, d, loginCondition{})
	check(t, e)
	if l.user.Admin != (admin == nil) || len(l.marker) != 32 || l.auth.Load().remaining() <= 0 || l.own.Request != "" {
		t.Fatal("incomplete login")
	}
	t.Cleanup(func() { l.cancel(context.Canceled); l.wg.Wait() })
	return l, en.backup
}
func (f *fixture) approve(t *testing.T, admin *login, r store.Request) {
	args := obj{"request": r.ID, "fingerprint": r.Fingerprint}
	intent, e := admin.prepare(t.Context(), "approve", args)
	check(t, e)
	check(t, admin.commit(t.Context(), intent))
	if admin.commit(t.Context(), intent) == nil {
		t.Fatal("reused confirmation")
	}
}
func TestSiteAndWire(t *testing.T) {
	s := site{Origin: "https://HELLO.example", SID: id(), Pin: digest(id())}
	code := s.link("connect", map[string][]string{"v": {"6"}, "root": {b64(s.Pin)}})
	a, e := parseSite(code)
	check(t, e)
	if a.Authority != "hello.example:443" {
		t.Fatal("noncanonical pin scope")
	}
	for _, bad := range []string{code + "#fragment", code + "&v=6", strings.Replace(code, "https", "http", 1), strings.Replace(code, "connect", "verify", 1), code + "&token=value"} {
		if _, e = parseSite(bad); e == nil {
			t.Fatal("accepted malformed code")
		}
	}
	for _, b := range [][]byte{{0x18, 0x01}, {0xa1, 0x61, 'a', 1, 0}, {0x9f, 0x01, 0xff}, {0xa2, 0x61, 'a', 1, 0x61, 'a', 1}} {
		var dst any
		if unpack(b, &dst) == nil {
			t.Fatal("noncanonical CBOR accepted")
		}
	}
}
func TestGatewayRegistration(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Robin", nil)
	check(t, a.t.checkProfile(t.Context()))
	check(t, a.t.post(t.Context(), "/me", nil, &me{}))
	if _, e := dial(t.Context(), f.s, 2, f.transport()); e == nil {
		t.Fatal("generation downgrade")
	}
	s := f.s
	s.Pin = digest(id())
	if _, e := dial(t.Context(), s, 0, f.transport()); e == nil {
		t.Fatal("root mismatch")
	}
	if e := a.v.remember(s, 2); !errors.Is(e, changed) {
		t.Fatal("pin overwritten", e)
	}
	b, backup := f.register(t, "Second", a)
	c, v := f.connect(t)
	recovery, e := c.enroll("", password, backup, true)
	check(t, e)
	if !bytes.Equal(recovery.device.Account, b.user.Account) || bytes.Equal(recovery.device.ID, b.user.Device) {
		t.Fatal("recovery identity")
	}
	check(t, v.stage(c.site, recovery.device, identityReplacement{}))
	r, e := c.receipt(t.Context(), recovery.device, true)
	check(t, e)
	f.approve(t, a, r)
	recovered, e := c.signIn(t.Context(), v, recovery.device, loginCondition{})
	check(t, e)
	if !bytes.Equal(recovered.own.Sync, b.own.Sync) {
		t.Fatal("recovery sync")
	}
	old, _ := f.connect(t)
	if _, _, e = old.authenticate(t.Context(), b.own, loginCondition{previous: b.marker}); !errors.Is(e, denied) {
		t.Fatal("stale login displaced replacement", e)
	}
	if e = c.post(t.Context(), "/me", nil, &me{}); e != nil {
		t.Fatal("replacement lost session", e)
	}
	check(t, c.post(t.Context(), "/logout", nil, nil))
	if _, _, e = old.authenticate(t.Context(), recovered.own, loginCondition{previous: recovered.marker}); !status(e, 409) {
		t.Fatal("missing marker", e)
	}
	_, _, e = old.authenticate(t.Context(), recovered.own, loginCondition{idle: true})
	check(t, e)
}
