package testv6

import (
	"errors"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestGatewayProfile(t *testing.T) {
	f := startGateway(t)
	// A rejection before reading the body may be followed by RST_STREAM
	// for that upload. Use the multiplexing client for these early replies.
	n := f.transport(t, true)
	root := n.c.OK(1)
	d := rootDevice(n, root, seed(88))
	id := applicationID()
	form := fieldsMap{"request": id, "account": d.account, "root": d.root, "cert": d.chain[0], "name": "Robin"}
	required := must(enc.Marshal("PROFILE_REQUIRED"))
	equal(t, n.post("/register", form, 409), required)
	equal(t, n.post("/session/profile", fieldsMap{"profile": "chirp-room-security-v0"}, 409), must(enc.Marshal("PROFILE_MISMATCH")))
	equal(t, n.post("/register", form, 409), required)
	if _, err := f.db.Request(t.Context(), id); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("undeclared registration reached the store: %v", err)
	}
	n.declareProfile()
	n.declareProfile()
	var receipt store.Request
	unpackInto(t, n.post("/register", form, 200), &receipt)
	check(t, f.db.Bootstrap(t.Context(), f.instance.Site, id, receipt.Fingerprint))
	n.activate(d, root)
	n.login(d)
	n.declareProfile()
	sync := n.post("/sync/get", fieldsMap{}, 200)
	n.post("/logout", fieldsMap{}, 200)
	n.post("/me", fieldsMap{}, 403)

	// Same site and device, but a fresh TLS exporter and HTTP/2 connection.
	next := f.transport(t, true)
	equal(t, next.post("/login/challenge", d.ids(), 409), required)
	equal(t, next.post("/events", fieldsMap{}, 409), required)
	next.declareProfile()
	next.login(d)
	equal(t, next.post("/sync/get", fieldsMap{}, 200), sync)
	next.post("/logout", fieldsMap{}, 200)
}

func TestTunnelLogoutDuringUpload(t *testing.T) {
	n, admin := loggedInAdmin(t)
	for range 8 {
		n.stallUpload()
		n.post("/logout", fieldsMap{}, 200)
		n.expectReset()
		n.post("/me", fieldsMap{}, 403)
		n.login(admin)
	}
}
