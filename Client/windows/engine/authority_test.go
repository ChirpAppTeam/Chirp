//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// Populate a temporary station without retaining a login or vault per
// background identity. Each has a real root, certificate, approval and
// activation proof. Only the measured Windows client needs a backup file.
func enrollDirectoryMember(t *testing.T, f *fixture, admin *login, conn *tunnel, i int) *device {
	t.Helper()
	ctx := t.Context()
	material, err := conn.core.call(accountNew)
	check(t, err)
	defer clear(material)
	d, err := conn.core.issueRoot(material)
	check(t, err)
	defer d.wipe()
	var r store.Request
	check(t, conn.post(ctx, "/register", store.Application{ID: d.Request, Name: fmt.Sprintf("Member%d", i),
		Account: d.Account, Root: d.Root, Cert: d.leaf()}, &r))
	f.approve(t, admin, r)
	mac, err := conn.proof(ctx, d, "/activate")
	check(t, err)
	defer clear(mac)
	check(t, conn.post(ctx, "/activate", obj{"mac": mac, "backup_confirmed": true}, nil))
	return d
}

func enrollDirectoryChild(t *testing.T, l *login) *device {
	t.Helper()
	p := l.own
	secret, err := l.t.core.call(deviceNew)
	check(t, err)
	defer clear(secret)
	keys, err := l.t.core.public(secret)
	check(t, err)
	dev := id()
	cert, err := l.t.core.call(issue, p.bundle(), p.Secret[:32], dev, keys[0], keys[1], keys[2])
	check(t, err)
	box, err := cryptBox(id(), p.Sync, dev, true)
	check(t, err)
	var claim []byte
	check(t, l.t.post(t.Context(), "/pair", obj{"cert": cert, "box": box}, &claim))
	return &device{Account: p.Account, Root: p.Root, ID: dev, Chain: [][]byte{p.leaf(), cert}}
}

func TestDirectoryGateway(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	admin, _ := f.register(t, "Robin", nil)
	issuer, _ := f.connect(t)
	members := []*device{admin.own}
	var banned, revokedDevice *device
	for _, n := range []int{97, 98, 100, 132} {
		if n < 132 {
			for len(members) < n {
				members = append(members, enrollDirectoryMember(t, f, admin, issuer, len(members)))
			}
		} else {
			// One account now spans two parts. Keep a real owner-signed
			// revocation and a separate account ban in the query set.
			for len(members) < n {
				members = append(members, enrollDirectoryChild(t, admin))
			}
			banned, revokedDevice = members[1], members[n-1]
			check(t, admin.revoke(ctx, hx(revokedDevice.ID), hx(revokedDevice.fingerprint())))
			intent, err := admin.prepare(ctx, "ban-account", obj{"account": banned.Account})
			check(t, err)
			check(t, admin.commit(ctx, intent))
		}
		// A new tunnel and empty history for each cold sign-in. Only the
		// measured login runs during refresh, with no lobby watcher.
		conn, v := f.connect(t)
		check(t, v.stage(f.s, admin.own, identityReplacement{}))
		start := time.Now()
		l, err := conn.signIn(ctx, v, admin.own, loginCondition{})
		check(t, err)
		cold := time.Since(start)
		admin.cancel(context.Canceled)
		admin.t.close()
		admin = l
		inspect := func() {
			t.Helper()
			d := l.auth.Load()
			db := v.snapshot()
			want := len(members)
			for _, m := range members {
				h := db.History[f.s.slot(m.Account)]
				peer, ok := d.peers[hx(m.ID)]
				if h.Revision == 0 || h.Banned != (m == banned) || h.Revoked[hx(m.ID)] != (m == revokedDevice) {
					t.Fatal("missing or wrong signed status")
				}
				if m == banned || m == revokedDevice {
					want--
					if ok {
						t.Fatal("denied device remains authorized")
					}
				} else if !ok || !bytes.Equal(peer.Root, m.Root) || !bytes.Equal(peer.bundle, m.bundle()) {
					t.Fatal("missing or mismatched full certificate chain")
				}
			}
			if len(d.peers) != want || len(d.friends) != 0 || d.remaining() <= 0 || d.remaining() > 60000 {
				t.Fatal("invalid published directory")
			}
		}
		inspect()
		coldLeft := l.auth.Load().remaining()
		start = time.Now()
		var rows []store.StatusAccount
		for range 10 {
			rows, err = conn.statusTargets(ctx, l.own)
			check(t, err)
		}
		stream := time.Since(start) / 10
		count := 0
		for _, row := range rows {
			count += len(row.Devices)
		}
		if count != n || len(rows) != min(n, 100) {
			t.Fatal("lost directory objects")
		}
		t.Logf("accounts=%d devices=%d cold=%v cold_left_ms=%d stream_mean_10=%v", len(rows), n, cold, coldLeft, stream)
		for range 3 {
			before := l.auth.Load()
			left := before.remaining()
			start = time.Now()
			check(t, l.refresh(ctx))
			elapsed := time.Since(start)
			if l.auth.Load() == before {
				t.Fatal("refresh did not publish")
			}
			inspect()
			t.Logf("devices=%d refresh=%v old_before_ms=%d old_after_ms=%d new_left_ms=%d", n, elapsed, left, before.remaining(), l.auth.Load().remaining())
		}
		// These are still single responses. Measure them outside the
		// refresh interval, including the desktop's actual JSON envelopes.
		var profiles []store.MemberProfile
		var devices []store.DeviceInfo
		check(t, conn.post(ctx, "/profiles", nil, &profiles))
		check(t, conn.post(ctx, "/admin/members", nil, &devices))
		start = time.Now()
		panel, err := l.admin(ctx)
		check(t, err)
		adminTime := time.Since(start)
		wantProfiles := len(rows)
		if banned != nil {
			wantProfiles--
		}
		friends := l.friendsView()
		if _, ok := friends["members"]; ok {
			t.Fatal("friends view includes the site member directory")
		}
		list := friends["blacklist"].([]obj)
		if banned == nil {
			if len(list) != 0 {
				t.Fatal("unexpected blocked devices")
			}
		} else {
			byID := make(map[string]obj)
			for _, row := range list {
				byID[row["id"].(string)] = row
			}
			if len(list) != 2 || byID[hx(banned.ID)]["banned"] != true || byID[hx(banned.ID)]["account"] != hx(banned.Account) ||
				byID[hx(revokedDevice.ID)]["revoked"] != true || byID[hx(revokedDevice.ID)]["fingerprint"] != hx(revokedDevice.fingerprint()) {
				t.Fatal("blacklist does not match the signed directory")
			}
		}
		cached := l.profiles.Load()
		if len(profiles) != wantProfiles || cached == nil || len(*cached) != wantProfiles ||
			len(devices) != n || len(panel["members"].([]obj)) != n {
			t.Fatal("incomplete profile or admin view")
		}
		frameSize := func(envelope obj) int {
			t.Helper()
			b, err := json.Marshal(envelope)
			check(t, err)
			if len(b) > maxControlFrame {
				t.Fatal("desktop frame exceeds IPC budget")
			}
			return len(b)
		}
		t.Logf("devices=%d profiles_cbor=%d members_cbor=%d admin=%v admin_ipc=%d friends_ipc=%d", n,
			len(pack(profiles)), len(pack(devices)), adminTime, frameSize(obj{"id": 1, "data": panel}),
			frameSize(obj{"event": "friends", "data": friends}))
	}
	admin.cancel(context.Canceled)
}

// Use ten separate tunnels, cores and vaults on the same station. Keep this
// burst separate from the single-client latency and memory measurements.
func TestDirectoryConcurrentRefresh(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	admin, _ := f.register(t, "Ocean", nil)
	clients := []*login{admin}
	for _, name := range []string{"Harbor", "Reef", "Cove", "Lake", "Moss", "Forest", "Spring", "Dawn", "Pine"} {
		l, _ := f.register(t, name, admin)
		clients = append(clients, l)
	}
	issuer, _ := f.connect(t)
	var banned, child *device
	for i := len(clients); i < 100; i++ {
		banned = enrollDirectoryMember(t, f, admin, issuer, i)
	}
	for range 32 {
		child = enrollDirectoryChild(t, admin)
	}
	check(t, admin.revoke(ctx, hx(child.ID), hx(child.fingerprint())))
	for _, action := range []string{"ban-account", "ban-device"} {
		if _, err := clients[1].prepare(ctx, action, obj{"account": banned.Account, "device": banned.ID}); err != denied {
			t.Fatal("ordinary user can modify the blacklist", action, err)
		}
	}
	intent, err := admin.prepare(ctx, "ban-account", obj{"account": banned.Account})
	check(t, err)
	check(t, admin.commit(ctx, intent))
	for trial := range 3 {
		start := make(chan struct{})
		var wg sync.WaitGroup
		type sample struct {
			elapsed time.Duration
			err     error
			before  *directory
		}
		results := make([]sample, len(clients))
		for i, l := range clients {
			wg.Go(func() {
				s := &results[i]
				s.before = l.auth.Load()
				<-start
				begin := time.Now()
				s.err = l.refresh(ctx)
				s.elapsed = time.Since(begin)
			})
		}
		close(start)
		wg.Wait()
		var fastest, slowest time.Duration
		old, fresh := int64(60000), int64(60000)
		for i, l := range clients {
			s := results[i]
			check(t, s.err)
			d := l.auth.Load()
			h := l.v.snapshot().History
			view := l.friendsView()
			profiles := l.profiles.Load()
			if d == s.before || len(d.peers) != 130 || !h[f.s.slot(banned.Account)].Banned ||
				!h[f.s.slot(child.Account)].Revoked[hx(child.ID)] || profiles == nil || len(*profiles) != 99 || len(view["blacklist"].([]obj)) != 2 {
				t.Fatal("incomplete concurrent refresh", i)
			}
			old, fresh = min(old, s.before.remaining()), min(fresh, d.remaining())
			if i == 0 || s.elapsed < fastest {
				fastest = s.elapsed
			}
			slowest = max(slowest, s.elapsed)
		}
		if old <= 0 || fresh <= 0 {
			t.Fatal("expired grant during local refresh")
		}
		t.Logf("10 simultaneous 100/132 refreshes #%d: %s..%s old_left_ms=%d new_left_ms=%d", trial+1, fastest, slowest, old, fresh)
	}
}

// Relay through the real logged-in tunnel. Inject faults only in the test
// HTTP/2 response, leaving TLS, device proofs and both signers untouched.
func directoryRelay(t *testing.T, live *tunnel, edit func(string, []byte, []byte) (int, []byte)) *tunnel {
	t.Helper()
	h2 := directoryHTTP2(t, func(w http.ResponseWriter, r *http.Request) {
		path := r.URL.Path
		stream := path == "/status/targets"
		form, err := io.ReadAll(r.Body)
		if err != nil {
			t.Error(err)
			return
		}
		body, err := live.request(r.Context(), path, form, "", stream)
		if err != nil {
			var service *serviceError
			if path == "/sync/put" && errors.As(err, &service) && service.status == 409 {
				w.Header().Set("Content-Type", cborType)
				w.WriteHeader(service.status)
				_, _ = w.Write(service.wire)
				return
			}
			t.Error(err)
			return
		}
		defer body.Close()
		data, err := io.ReadAll(body)
		if err != nil {
			t.Error(err)
			return
		}
		code, reply := edit(path, form, data)
		w.Header().Set("Content-Type", cborType)
		if stream && code == 200 {
			w.Header().Set("Content-Type", seqType)
		}
		w.WriteHeader(code)
		_, _ = w.Write(reply)
	})
	return &tunnel{site: live.site, core: live.core, outer: live.outer, clock: live.clock, gen: live.gen, expiry: live.expiry, h2: h2}
}

func TestDirectoryColdTruncation(t *testing.T) {
	f := gateway(t)
	admin, _ := f.register(t, "Robin", nil)
	conn, v := f.connect(t)
	check(t, v.stage(f.s, admin.own, identityReplacement{}))
	relay := directoryRelay(t, conn, func(path string, _, data []byte) (int, []byte) {
		switch path {
		case "/status/targets":
			data = data[:len(data)-1]
		case "/status", "/sync/get", "/profiles", "/state":
			t.Error("incomplete snapshot reached authorization or publication")
		}
		return 200, data
	})
	l, err := relay.signIn(t.Context(), v, admin.own, loginCondition{})
	db := v.snapshot()
	if err != directoryInvalid || l != nil || len(db.History) != 0 || db.Accounts[f.s.slot(admin.own.Account)].Active != nil {
		t.Fatal("truncated login promoted a device or advanced history", err)
	}
}

func TestDirectoryRefreshAtomic(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	admin, _ := f.register(t, "Robin", nil)
	viewer, _ := f.register(t, "Casey", admin)
	issuer, _ := f.connect(t)
	member := enrollDirectoryMember(t, f, admin, issuer, 3)
	live := viewer.t
	old := viewer.auth.Load()
	until, wall := old.until, old.wall
	var nonces sync.Map
	// A signed reply for a previous nonce and a damaged signature must
	// both fail even at the same account revision.
	for _, tc := range []struct {
		name string
		want failure
	}{
		{"trailing byte", directoryInvalid}, {"root substitution", invalid},
		{"failed sync", busy}, {"replay", invalid}, {"bad signature", invalid},
		{"omitted peer", directoryInvalid},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var requests atomic.Int32
			viewer.t = directoryRelay(t, live, func(path string, form, data []byte) (int, []byte) {
				switch path {
				case "/status/targets":
					switch tc.name {
					case "trailing byte":
						return 200, append(data, 0)
					case "root substitution":
						if bytes.Count(data, member.Root) != 1 {
							t.Error("unexpected root count")
						}
						return 200, bytes.Replace(data, member.Root, admin.own.Root, 1)
					case "omitted peer":
						snap := id()
						own := viewer.own
						first := pack(obj{"kind": "account", "snapshot": snap, "index": 0, "account": own.Account, "root": own.Root, "offset": 0, "devices": [][]byte{own.ID}})
						return 200, append(first, pack(obj{"kind": "end", "snapshot": snap, "index": 1, "accounts": 1, "devices": 1})...)
					}
				case "/status":
					var q map[string][]byte
					if unpack(form, &q) != nil || len(q["nonce"]) != 32 {
						t.Error("invalid challenge")
					}
					if _, used := nonces.LoadOrStore(hx(q["nonce"]), true); used {
						t.Error("reused nonce")
					}
					n := requests.Add(1)
					switch tc.name {
					case "replay":
						q["nonce"] = id()
						var other []byte
						if err := live.post(ctx, "/status", q, &other); err != nil {
							t.Error(err)
						}
						return 200, pack(other)
					case "bad signature":
						if n == 3 {
							data[len(data)-1] ^= 1
						}
					}
				case "/sync/get":
					if tc.name != "failed sync" {
						t.Error("unverified directory reached sync")
					}
					return 503, pack("BUSY")
				}
				return 200, data
			})
			defer func() { viewer.t = live }()
			err := viewer.refreshTrust(ctx)
			if !errors.Is(err, tc.want) || viewer.auth.Load() != old || old.until != until || old.wall != wall || len(old.peers) != 2 {
				t.Fatalf("failed refresh changed live directory or lifetime: %v", err)
			}
			if (tc.name == "trailing byte" && requests.Load() != 0) || (tc.name == "failed sync" || tc.name == "bad signature") && requests.Load() != 3 {
				t.Fatalf("wrong status count: %d", requests.Load())
			}
			if tc.name == "root substitution" || tc.name == "trailing byte" {
				if viewer.v.snapshot().History[f.s.slot(member.Account)].Revision != 0 {
					t.Fatal("advanced history on invalid input")
				}
			}
		})
	}
	check(t, viewer.refreshTrust(ctx))
	old = viewer.auth.Load()
	if len(old.peers) != 3 {
		t.Fatal("good retry failed")
	}
	intent, err := admin.prepare(ctx, "ban-account", obj{"account": member.Account})
	check(t, err)
	check(t, admin.commit(ctx, intent))
	enrollDirectoryMember(t, f, admin, issuer, 4)
	viewer.t = directoryRelay(t, live, func(path string, _, data []byte) (int, []byte) {
		if path == "/sync/get" {
			if _, ok := viewer.auth.Load().peers[hx(member.ID)]; ok {
				t.Error("signed denial waited for sync")
			}
			return 503, pack("BUSY")
		}
		return 200, data
	})
	defer func() { viewer.t = live }()
	if err = viewer.refreshTrust(ctx); !errors.Is(err, busy) {
		t.Fatal(err)
	}
	got := viewer.auth.Load()
	if len(got.peers) != 2 || got.until != old.until || got.wall != old.wall || !viewer.v.snapshot().History[f.s.slot(member.Account)].Banned {
		t.Fatal("sync failure lost denial, published new device or renewed old authorization")
	}
	// Cross the old monotonic deadline while the last network operation
	// is in flight. Even fresh signatures must not revive this login.
	expired := *got
	expired.until = ticks() - 1
	viewer.t = directoryRelay(t, live, func(path string, _, data []byte) (int, []byte) {
		if path == "/sync/get" {
			viewer.auth.Store(&expired)
		}
		return 200, data
	})
	if err = viewer.refreshTrust(ctx); !errors.Is(err, stale) || viewer.auth.Load() != &expired ||
		!errors.Is(context.Cause(viewer.ctx), stale) {
		t.Fatal("renewed after old authorization expired", err)
	}
}
