//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"context"
	"errors"
	"maps"
	"path/filepath"
	"sync/atomic"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func chooseDevice(d *device) forgetDevice { return forgetDevice{hx(d.ID), hx(d.fingerprint())} }
func TestTrustForget(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	a, _ := f.register(t, "Ice", nil)
	b, _ := f.register(t, "Snow", a)
	z, _ := f.register(t, "Sky", a)
	child := enrollDirectoryChild(t, b)
	check(t, a.refresh(ctx))
	r, c := pinFixture(t, a, b.own, z.own)
	_, err := r.pinBuilt(ctx, c)
	check(t, err)
	app := &application{l: a}
	first, last := chooseDevice(b.own), chooseDevice(z.own)
	preview := func(targets ...forgetDevice) (obj, error) {
		return app.trustCommand(ctx, "previewForget", arguments{Devices: targets})
	}
	confirm := func(p obj, yes bool) error {
		_, err := app.trustCommand(ctx, "forgetSeen", arguments{Token: p["token"].(string), Confirmed: yes})
		return err
	}
	if _, err = preview(first); err == nil {
		t.Fatal("offered an active device")
	}
	waiting := &group.State{Waiting: []group.WaitingEntry{{Place: c.roster[1]}}, Target: []string{c.roster[1].Entry}}
	r.view.Store(&snapshot{State: waiting})
	if _, err = preview(first); err == nil {
		t.Fatal("offered a pending candidate")
	}
	a.active.Store(nil)
	app.sas = &ceremony{x: &verification{purpose: "friend", room: &roomVerification{r: r, other: c.peers[c.roster[1].Entry]}}}
	if _, err = preview(first); err == nil {
		t.Fatal("offered a device during verification")
	}
	app.sas = nil
	for _, bad := range [][]forgetDevice{nil, {first, first}, {chooseDevice(a.own)}, {{first.Device, last.Fingerprint}}} {
		if _, err = preview(bad...); err == nil {
			t.Fatal("invalid selection")
		}
	}
	p, err := preview(first)
	check(t, err)
	if err = confirm(p, false); err == nil {
		t.Fatal("skipped second confirmation")
	}
	if err = confirm(p, true); err == nil {
		t.Fatal("replayed consumed token")
	}
	p, err = preview(first)
	check(t, err)
	a.active.Store(r)
	if err = confirm(p, true); !errors.Is(err, trustChanged) {
		t.Fatal("new candidate after preview", err)
	}
	a.active.Store(nil)
	p, err = preview(first)
	check(t, err)
	// Another device has just verified a selected row. A changed version
	// and stale certificate selection both require a new review.
	rows := maps.Clone(a.auth.Load().book.devices)
	verified := rows[first.Device]
	verified.State, verified.Label = verifiedDevice, "Pin"
	rows[first.Device] = verified
	writeTrust(t, a, rows)
	if err = confirm(p, true); err != trustChanged {
		t.Fatal("stale token allowed", err)
	}
	if _, err = preview(first); err == nil {
		t.Fatal("offered verified device")
	}
	r, c = pinFixture(t, a, child)
	_, err = r.pinBuilt(ctx, c)
	check(t, err)
	a.active.Store(nil)
	usage, err := app.trustCommand(ctx, "trustUsage", arguments{})
	check(t, err)
	if len(usage["devices"].([]obj)) != 2 {
		t.Fatal("wrong eligible set")
	}
	p, err = preview(chooseDevice(child), last)
	check(t, err)
	if len(p["forgottenRoots"].([]string)) != 1 || p["forgottenRoots"].([]string)[0] != hx(z.own.Account) {
		t.Fatal("did not preserve verified sibling root")
	}
	check(t, confirm(p, true))
	if err = confirm(p, true); err == nil {
		t.Fatal("replayed successful token")
	}
	d := a.auth.Load()
	if p["releasedBytes"] != usage["used"].(int)-d.book.used || len(d.book.devices) != 1 || len(d.book.roots) != 1 ||
		!sameRecord(d.book.devices[first.Device], verified) {
		t.Fatal("wrong selection, roots or released bytes")
	}
	if _, result := d.eligibility(hx(z.own.Account), z.own.ID); result != "eligible" {
		t.Fatal("forgotten device rejected on first encounter")
	}
	r, c = pinFixture(t, a, z.own)
	_, err = r.pinBuilt(ctx, c)
	check(t, err)
	if a.auth.Load().book.devices[last.Device].State != seenDevice {
		t.Fatal("re-encounter not pinned")
	}
}

func TestTrustRemovalAndRecovery(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	admin, _ := f.register(t, "Hill", nil)
	a, backup := f.register(t, "Bay", admin)
	b, _ := f.register(t, "Oak", admin)
	verifyFriends(t, a, b)
	k := hx(b.own.ID)
	before := a.auth.Load().book
	live := a.t
	a.t = directoryRelay(t, live, func(path string, _, data []byte) (int, []byte) {
		t.Errorf("local removal made a network request to %s", path)
		return 503, pack("BUSY")
	})
	check(t, a.editFriend(ctx, "remove", a.auth.Load().friends[0], ""))
	a.t = live
	assertLocal := func(l *login) {
		t.Helper()
		d := l.auth.Load()
		p, state := d.eligibility(hx(b.own.Account), b.own.ID)
		if state != "eligible" || !d.pinned(p) || d.verified(p) || len(d.friends) != 0 || len(l.friendsView()["blacklist"].([]obj)) != 0 {
			t.Fatal("local removal lost or treated as a ban")
		}
	}
	assertLocal(a)
	check(t, a.refresh(ctx))
	assertLocal(a)
	remote, err := a.readTrust(ctx)
	check(t, err)
	if remote.version != before.version || !maps.EqualFunc(remote.devices, before.devices, sameRecord) {
		t.Fatal("local removal was uploaded")
	}
	v, err := loadVault(filepath.Dir(a.v.path), testProtection)
	check(t, err)
	conn, _ := f.connect(t)
	resumed, err := conn.signIn(ctx, v, a.own, loginCondition{})
	check(t, err)
	defer resumed.cancel(context.Canceled)
	assertLocal(resumed)
	app := &application{l: resumed}
	if _, err = app.trustCommand(ctx, "previewForget", arguments{Devices: []forgetDevice{chooseDevice(b.own)}}); err == nil {
		t.Fatal("forgot removal")
	}
	r, c := pinFixture(t, resumed, b.own)
	_, err = r.pinBuilt(ctx, c)
	check(t, err)
	assertLocal(resumed)
	resumed.active.Store(nil)
	r, c = pinFixture(t, resumed, admin.own)
	_, err = r.pinBuilt(ctx, c)
	check(t, err)
	resumed.active.Store(nil)
	assertLocal(resumed)
	restore, fresh := f.connect(t)
	en, err := restore.enroll("", password, backup, true)
	check(t, err)
	check(t, fresh.stage(f.s, en.device, identityReplacement{}))
	request, err := restore.receipt(ctx, en.device, true)
	check(t, err)
	f.approve(t, admin, request)
	recovered, err := restore.signIn(ctx, fresh, en.device, loginCondition{})
	check(t, err)
	defer recovered.cancel(context.Canceled)
	table := recovered.auth.Load().book
	if !sameRecord(table.devices[k], before.devices[k]) || table.devices[hx(admin.own.ID)].State != seenDevice || len(table.devices) != 2 || len(recovered.auth.Load().friends) != 1 {
		t.Fatal("another sync edit leaked local removal to the recovered device")
	}
	verifyFriends(t, recovered, b)
}

func TestTrustFullStore(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	a, _ := f.register(t, "West", nil)
	b, _ := f.register(t, "East", a)
	z, _ := f.register(t, "Star", a)
	check(t, a.refresh(ctx))
	p := a.auth.Load().peers[hx(b.own.ID)]
	r := pinOf(p.friend, verifiedDevice)
	r.Label = "long enough"
	writeTrust(t, a, sizedTrust(t, a.own, trustLimit, r))
	check(t, a.refreshTrust(ctx))
	room, c := pinFixture(t, a, z.own)
	if _, err := room.pinBuilt(ctx, c); err != trustFull {
		t.Fatal("over limit", err)
	}
	a.active.Store(nil)
	if a.auth.Load().book.used != trustLimit || !a.auth.Load().verified(p) {
		t.Fatal("existing friend lost")
	}
	check(t, a.editFriend(ctx, "remove", p.friend, ""))
	app := &application{l: a}
	usage, err := app.trustCommand(ctx, "trustUsage", arguments{})
	check(t, err)
	if len(usage["devices"].([]obj)) != 0 || usage["used"] != trustLimit || usage["limit"] != trustLimit ||
		a.auth.Load().verified(p) || !a.auth.Load().pinned(p) {
		t.Fatal("local removal lost at capacity or made a protected pin forgettable")
	}
	raw, err := a.readTrust(ctx)
	check(t, err)
	if !sameRecord(raw.devices[hx(p.ID)], r) || raw.version != 1 {
		t.Fatal("local removal changed the shared store")
	}
}

func TestTrustForgetCASAtHardLimit(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	a, _ := f.register(t, "Moon", nil)
	b, _ := f.register(t, "Sun", a)
	check(t, a.refresh(ctx))
	seen := pinOf(a.auth.Load().peers[hx(b.own.ID)].friend, seenDevice)
	rows := sizedTrust(t, a.own, trustLimit, seen)
	writeTrust(t, a, rows)
	check(t, a.refreshTrust(ctx))
	app := &application{l: a}
	preview := func() obj {
		out, err := app.trustCommand(ctx, "previewForget", arguments{Devices: []forgetDevice{chooseDevice(b.own)}})
		check(t, err)
		return out
	}
	confirm := func(p obj) error {
		_, err := app.trustCommand(ctx, "forgetSeen", arguments{Token: p["token"].(string), Confirmed: true})
		return err
	}
	p := preview()
	if p["used"] != trustLimit || p["releasedBytes"] != 174 {
		t.Fatal("wrong hard-limit preview")
	}
	// Generate an actual server-side comparison conflict between the
	// confirmation read and the write, leaving the selection unchanged.
	competing := trustRequest(t, a, 1, rows)
	live := a.t
	var race atomic.Bool
	a.t = directoryRelay(t, live, func(path string, _, data []byte) (int, []byte) {
		if path == "/sync/get" && race.CompareAndSwap(false, true) {
			var receipt store.Sync
			if err := live.post(ctx, "/sync/put", competing, &receipt); err != nil {
				t.Error(err)
			}
		}
		return 200, data
	})
	defer func() { a.t = live }()
	if err := confirm(p); err != trustChanged || a.auth.Load().book.version != 2 || a.auth.Load().book.used != trustLimit {
		t.Fatal("cleanup silently retried", err)
	}
	check(t, confirm(preview()))
	if a.auth.Load().book.used != trustLimit-174 {
		t.Fatal("failed non-growing cleanup in reserve")
	}
	// Pair from an empty vault without the original device's local floor.
	// Only the explicitly selected seen row may be missing.
	a.t = live
	conn, vault := f.connect(t)
	x, err := conn.startDevice(ctx, vault)
	check(t, err)
	y, err := a.joinDevice(ctx, x.qr)
	check(t, err)
	exchange(t, x, y)
	pending := vault.snapshot().Accounts[f.s.slot(a.own.Account)].Pending
	fresh, err := conn.signIn(ctx, vault, pending, loginCondition{})
	check(t, err)
	defer fresh.cancel(context.Canceled)
	book := fresh.auth.Load().book
	delete(rows, hx(b.own.ID))
	if book.version != 3 || book.used != trustLimit-174 || !maps.EqualFunc(rows, book.devices, sameRecord) {
		t.Fatal("paired vault lost protected rows or restored forgotten device")
	}
}

func TestTrustRemovalDiskFailure(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Cedar", nil)
	b, _ := f.register(t, "Ash", a)
	verifyFriends(t, a, b)
	original := a.auth.Load().friends[0]
	a.v.protect = func([]byte, bool) ([]byte, error) { return nil, storeError }
	err := a.editFriend(t.Context(), "remove", original, "")
	_, state := a.auth.Load().eligibility(hx(original.Account), original.ID)
	if err != storeError || state != "eligible" || a.ctx.Err() != nil || len(a.localUnverified()) != 0 || len(a.auth.Load().friends) != 1 {
		t.Fatal("failed disk write partially applied removal or stopped the login", err)
	}
}
