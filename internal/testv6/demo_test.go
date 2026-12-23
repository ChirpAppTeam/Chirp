//go:build integration

package testv6

import (
	"archive/zip"
	"bytes"
	"io"
	"log/slog"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpserver"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// Use the same encrypted files and passwords the reviewer receives, the
// Apple native core, and a real gateway reopened after key rotation.
func TestDemoReview(t *testing.T) {
	exe := BuildBridge(t)
	ctx := t.Context()
	dir := t.TempDir()
	output := filepath.Join(dir, "offline")
	path := filepath.Join(dir, "data", "chirp.db")
	check(t, authorization.InitDemo(ctx, path, "https://fixture.test:443", output, password))
	db := must(store.Open(ctx, path))
	check(t, authorization.Rotate(ctx, db, filepath.Join(output, "server-root.chirproot"), password))
	check(t, db.Close())

	notes := must(os.ReadFile(filepath.Join(output, "Chirp-App-Review.txt")))
	passwords := regexp.MustCompile(`(?m)^Password +([A-Z2-7]{26,})$`).FindAllSubmatch(notes, -1)
	archive := must(zip.OpenReader(filepath.Join(output, "Chirp-Demo.zip")))
	defer archive.Close()
	if len(passwords) != 3 || len(archive.File) != 3 {
		t.Fatal("incomplete review material")
	}
	var backups [3][]byte
	for j, name := range []string{"Robin", "Wren", "Finch"} {
		entry := must(archive.Open(name + ".chirpkey"))
		backups[j] = must(io.ReadAll(entry))
		check(t, entry.Close())
	}

	db = must(store.Open(ctx, path))
	t.Cleanup(func() { check(t, db.Close()) })
	check(t, authorization.ConfigureDemo(ctx, db, true))
	keys := must(authorization.Load(ctx, db))
	g := must(httpserver.NewGateway(ctx, db, keys, slog.Default()))
	t.Cleanup(func() { check(t, g.Close()) })
	srv := httptest.NewTLSServer(g)
	t.Cleanup(srv.Close)
	f := &gatewayFixture{gateway: g, server: srv, db: db, exe: exe, instance: keys.Instance, discovery: keys.Public}
	if !bytes.Contains(notes, []byte(authorization.Invite(f.instance))) {
		t.Fatal("wrong connection code after rotation")
	}

	recoverAccount := func(j int, device byte) *occupant {
		t.Helper()
		n := f.open(t, true)
		secret := n.c.OK(12, []byte("chirpkey"), passwords[j][1], backups[j])
		d := rootDevice(n, secret, seed(device))
		form := fieldsMap{"request": applicationID(), "account": d.account, "root": d.root, "cert": d.chain[0]}
		bad := fieldsMap{"request": applicationID(), "account": d.account, "root": d.root, "cert": corrupt(d.chain[0])}
		n.post("/recover", bad, 400)
		reply := n.post("/recover", form, 200)
		equal(t, reply, n.post("/recover", form, 200))
		equal(t, reply, n.post("/request", fieldsMap{"request": form["request"]}, 200))
		var receipt store.Request
		unpackInto(t, reply, &receipt)
		if receipt.State != "approved" || receipt.Kind != "recover" {
			t.Fatal("automatic approval missing")
		}
		n.post("/me", fieldsMap{}, 403)
		n.login(d)
		var who struct {
			Admin bool `cbor:"is_admin"`
		}
		unpackInto(t, n.post("/me", fieldsMap{}, 200), &who)
		if who.Admin != (j == 0) {
			t.Fatal("wrong demo role")
		}
		n.post("/status/targets", fieldsMap{}, 200)
		n.post("/state", fieldsMap{}, 200)
		return &occupant{nativeTunnel: n, d: d, verified: make(map[string][]byte)}
	}
	original := recoverAccount(0, 41)
	admin := recoverAccount(0, 42)
	original.post("/me", fieldsMap{}, 403)
	member := recoverAccount(1, 43)
	disposable := recoverAccount(2, 44)
	for _, p := range []*occupant{admin, disposable} {
		var ct []byte
		unpackInto(t, p.post("/account/delete/challenge", fieldsMap{}, 200), &ct)
		want := 200
		if p == admin {
			want = 409
		}
		p.post("/account/delete", fieldsMap{"mac": p.mac(p.d, ct)}, want)
	}
	disposable.post("/me", fieldsMap{}, 403)
	// A matching nickname on the demo server conveys no special rights.
	guest := f.connect(t)
	secret := guest.c.OK(1)
	d := rootDevice(guest, secret, seed(45))
	r := guest.register(d, "Robin")
	admin.admin("/admin/approve", fieldsMap{"request": r.ID, "fingerprint": r.Fingerprint})
	guest.activate(d, secret)
	guest.login(d)
	next := rootDevice(guest, secret, seed(46))
	var pending store.Request
	unpackInto(t, guest.post("/recover", fieldsMap{"request": applicationID(), "account": d.account, "root": d.root, "cert": next.chain[0]}, 200), &pending)
	if pending.State != "pending" {
		t.Fatal("ordinary account recovery must still need approval")
	}

	ps := []*occupant{admin, member}
	sas(t, admin, member)
	round, _ := admitInTurn(t, ps)
	for i, p := range ps {
		chat(t, ps, round, i, []byte("demo message"), false)
		plain := []byte{248, byte(i), 1}
		equal(t, plain, ps[1-i].c.OK(102, p.raw, p.c.OK(101, p.raw, plain)))
	}
	_, _, finish := startFile(t, f, ps, admin, round, strings.Repeat("ab", 16))
	finish()
}
