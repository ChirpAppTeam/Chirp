//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"sync/atomic"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestTrustColdBaseline(t *testing.T) {
	for _, mode := range []string{"changed root", "bad sync", "newer sync", "valid"} {
		t.Run(mode, func(t *testing.T) {
			f := gateway(t)
			ctx := t.Context()
			a, _ := f.register(t, "Spring", nil)
			b, _ := f.register(t, "Autumn", a)
			check(t, a.refresh(ctx))
			p := a.auth.Load().peers[hx(b.own.ID)]
			writeTrust(t, a, trustRecords(pinOf(p.friend, seenDevice)))
			bad := pinOf(p.friend, seenDevice)
			bad.RootHash = digest(a.own.Root)
			fork := trustRequest(t, a, 1, trustRecords(bad))
			fork.Version = 2

			conn, v := f.connect(t)
			check(t, v.stage(f.s, a.own, identityReplacement{}))
			var reads, proofs atomic.Int32
			relay := directoryRelay(t, conn, func(path string, form, data []byte) (int, []byte) {
				switch path {
				case "/status/targets":
					if mode == "changed root" {
						data = bytes.Replace(data, p.Root, a.own.Root, 1)
					}
				case "/sync/get":
					n := reads.Add(1)
					if mode == "bad sync" {
						data[len(data)-1] ^= 1
					}
					if n == 2 && mode == "newer sync" {
						return 200, pack(fork)
					}
				case "/status":
					if reads.Load() == 0 {
						t.Error("challenge without sync baseline")
					}
					var q map[string][]byte
					if unpack(form, &q) != nil {
						t.Error("challenge format")
					}
					if bytes.Equal(q["account"], p.Account) {
						proofs.Add(1)
					}
				case "/profiles", "/state":
					if mode != "valid" {
						t.Error("published a conflicting baseline")
					}
				}
				return 200, data
			})
			l, err := relay.signIn(ctx, v, a.own, loginCondition{})
			if mode == "valid" {
				check(t, err)
				defer l.cancel(context.Canceled)
				if proofs.Load() != 1 || reads.Load() != 2 || !bytes.Equal(l.auth.Load().peers[hx(p.ID)].Root, p.Root) {
					t.Fatal("full key proof missing")
				}
				return
			}
			if l != nil || err == nil || len(v.snapshot().History) != 0 || v.snapshot().Accounts[f.s.slot(a.own.Account)].Active != nil {
				t.Fatal("promoted invalid baseline", err)
			}
			if mode != "newer sync" && proofs.Load() != 0 {
				t.Fatal("challenge sent for substituted root")
			}
			if mode == "newer sync" && proofs.Load() != 1 {
				t.Fatal("did not test post-signature comparison")
			}
		})
	}
}

func TestTrustRefreshAndSAS(t *testing.T) {
	for _, mode := range []string{"directory", "SAS before", "SAS during", "SAS bundle", "SAS corrupt chain", "permanent denial"} {
		t.Run(mode, func(t *testing.T) {
			f := gateway(t)
			ctx := t.Context()
			a, _ := f.register(t, "Star", nil)
			b, _ := f.register(t, "Wind", a)
			check(t, a.refresh(ctx))
			old := a.auth.Load()
			p := old.peers[hx(b.own.ID)]
			slot := f.s.slot(p.Account)
			before := a.v.snapshot().History[slot].Revision
			if mode == "permanent denial" {
				intent, err := a.prepare(ctx, "ban-account", obj{"account": b.own.Account})
				check(t, err)
				check(t, a.commit(ctx, intent))
				if _, s := a.auth.Load().eligibility(hx(p.Account), p.ID); s != "blocked" {
					t.Fatal("ban not immediate")
				}
				if err = a.require(ctx, p.friend); err != revoked {
					t.Fatal("ban recovered by proof", err)
				}
				return
			}
			enrollDirectoryChild(t, b) // a newer revision makes accidental history changes observable
			row := pinOf(p.friend, seenDevice)
			if mode == "SAS bundle" || mode == "SAS corrupt chain" {
				writeTrust(t, a, trustRecords(row))
				check(t, a.refreshTrust(ctx))
				old = a.auth.Load()
				before = a.v.snapshot().History[slot].Revision
			}
			row.RootHash = digest(a.own.Root)
			next := trustRequest(t, a, 0, trustRecords(row))
			next.Version = 1
			live := a.t
			var proofs atomic.Int32
			a.t = directoryRelay(t, live, func(path string, _, data []byte) (int, []byte) {
				if path == "/status" {
					proofs.Add(1)
				}
				if path == "/sync/get" && (mode == "SAS before" || mode == "directory" || mode == "SAS during" && proofs.Load() > 0) {
					return 200, pack(next)
				}
				return 200, data
			})
			defer func() { a.t = live }()
			var err error
			if mode == "directory" {
				err = a.refreshTrust(ctx)
			} else {
				bundle := bytes.Clone(p.bundle)
				switch mode {
				case "SAS bundle":
					bundle = bytes.Replace(bundle, p.Root, a.own.Root, 1)
				case "SAS corrupt chain":
					bundle[len(bundle)-1] ^= 1
				}
				// Exercise the identity checks against the bundle from the pinned room.
				p.bundle = bundle
				v := verification{purpose: "friend", t: a.t, login: a, room: &roomVerification{other: p}, invited: old}
				err = v.checkPeer(ctx, bundle)
			}
			got := a.auth.Load()
			if err == nil || got.until != old.until || got.wall != old.wall || len(got.peers) != len(old.peers) ||
				a.v.snapshot().History[slot].Revision != before || !bytes.Equal(got.peers[hx(p.ID)].Root, b.own.Root) {
				t.Fatal("advanced on conflict or corrupt signature", err)
			}
			if mode != "SAS corrupt chain" {
				if !errors.Is(err, changed) {
					t.Fatal("wrong conflict error", err)
				}
				if _, s := got.eligibility(hx(p.Account), p.ID); s != "blocked" {
					t.Fatal("conflict failed open")
				}
				app := &application{l: a}
				if len(app.forgettable()) != 0 {
					t.Fatal("offered a conflicting device")
				}
			}
			if mode == "SAS during" && proofs.Load() != 1 || mode == "directory" && proofs.Load() != 3 ||
				mode != "directory" && mode != "SAS during" && proofs.Load() != 0 {
				t.Fatal("wrong challenge order", proofs.Load())
			}
		})
	}
}

func TestTrustPersistentPairing(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Frost", nil)
	b, _ := f.register(t, "Dawn", a)
	z, _ := f.register(t, "Rain", a)
	check(t, b.refresh(t.Context()))
	old := b.auth.Load()
	seen := pinOf(old.peers[hx(z.own.ID)].friend, seenDevice)
	verified := pinOf(old.peers[hx(a.own.ID)].friend, verifiedDevice)
	verified.Label = "Frost"
	writeTrust(t, b, trustRecords(seen, verified))
	check(t, b.refreshTrust(t.Context()))
	check(t, b.editFriend(t.Context(), "remove", b.auth.Load().friends[0], ""))
	check(t, b.refreshTrust(t.Context()))
	conn, v := f.connect(t)
	x, err := conn.startDevice(t.Context(), v)
	check(t, err)
	y, err := b.joinDevice(t.Context(), x.qr)
	check(t, err)
	exchange(t, x, y)
	pending := v.snapshot().Accounts[f.s.slot(b.own.Account)].Pending
	l, err := conn.signIn(t.Context(), v, pending, loginCondition{})
	check(t, err)
	defer l.cancel(context.Canceled)
	d := l.auth.Load()
	if len(d.friends) != 1 || !sameRecord(d.book.devices[hx(seen.ID)], seen) || !sameRecord(d.book.devices[hx(verified.ID)], verified) {
		t.Fatal("paired device lost shared pins or inherited a local removal")
	}
	if !d.verified(d.peers[hx(a.own.ID)]) || b.auth.Load().verified(b.auth.Load().peers[hx(a.own.ID)]) {
		t.Fatal("local trust decision crossed devices")
	}
}

func TestTrustActiveConflict(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Port", nil)
	b, _ := f.register(t, "Shore", a)
	verifyFriends(t, a, b)
	p := a.auth.Load().peers[hx(b.own.ID)]
	r, c := pinFixture(t, a, b.own)
	r.live = &activeRound{members: c.roster, peers: c.peers}
	entry := c.roster[1].Entry
	before := a.auth.Load()
	if !r.trustsRoster(c.roster, c.peers) {
		t.Fatal("bad fixture")
	}
	bad := p.friend
	bad.Hash = digest(id())
	if err := a.compareIdentity(before.book, bad); err != changed || r.trustsRoster(c.roster, c.peers) || !r.withdrawn(entry) || r.deniedAt == 0 {
		t.Fatal("live roster survived a changed certificate")
	}
	if !sameRecord(a.auth.Load().book.devices[hx(p.ID)], before.book.devices[hx(p.ID)]) {
		t.Fatal("lost original evidence")
	}
}

func TestTrustZeroResetOnRefresh(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Peak", nil)
	b, _ := f.register(t, "Lake", a)
	verifyFriends(t, a, b)
	old := a.auth.Load()
	before := a.v.snapshot().Accounts[f.s.slot(a.own.Account)]
	if before.Version != old.book.version || before.Version == 0 {
		t.Fatal("missing original floor")
	}
	live := a.t
	a.t = directoryRelay(t, live, func(path string, _, data []byte) (int, []byte) {
		if path == "/sync/get" {
			return 200, pack(store.Sync{})
		}
		return 200, data
	})
	defer func() { a.t = live }()
	if err := a.refreshTrust(t.Context()); err != stale || a.auth.Load() != old || context.Cause(a.ctx) != stale {
		t.Fatal("reset to zero or extended grant", err)
	}
}

func TestTrustConcurrentRenameDuringSAS(t *testing.T) {
	f := gateway(t)
	ctx := t.Context()
	a, _ := f.register(t, "Delta", nil)
	b, _ := f.register(t, "Cloud", a)
	verifyFriends(t, a, b)
	// Even if our label would make the save a no-op, a rename that
	// arrives during the final proof must stop this exchange.
	k := hx(b.own.ID)
	renamed := a.auth.Load().book.devices[k]
	renamed.Label = "Cloud"
	row := trustRequest(t, a, a.auth.Load().book.version, trustRecords(renamed))
	live := a.t
	var confirming, injected atomic.Bool
	relayRoom(t, a, nil, func(_ context.Context, path string, _ []byte) (int, []byte) {
		if path == "/status" && confirming.Load() && injected.CompareAndSwap(false, true) {
			var receipt store.Sync
			if err := live.post(ctx, "/sync/put", row, &receipt); err != nil {
				t.Error(err)
			}
		}
		return 0, nil
	})
	x, y := sasPair(t, a, b)
	left, right := beginRoomSAS(t, x, y)
	confirming.Store(true)
	invoke(t, x.app, "confirmSAS", left)
	invoke(t, y.app, "confirmSAS", right)
	advanceSAS(t, x.app, "confirming", false)
	advanceSAS(t, y.app, "confirming", true)
	if !injected.Load() || x.event["error"] != string(trustChanged) || len(a.auth.Load().friends) != 1 || !sameRecord(a.auth.Load().book.devices[k], renamed) {
		t.Fatal("SAS overwrote concurrent rename", x.event["error"])
	}
}
