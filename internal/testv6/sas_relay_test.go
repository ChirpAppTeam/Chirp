package testv6

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"database/sql"
	"maps"
	"testing"
	"time"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestThirdCallerGetsPeerBusyAndCanInviteAgain(t *testing.T) {
	people := enrollRoom(t, startGateway(t), 3)
	a, b, c := people[0], people[1], people[2]
	var id []byte
	unpackInto(t, a.post("/sas/open", fieldsMap{"target": b.d.account}, 200), &id)
	b.post("/sas/join", fieldsMap{"id": id}, 200)
	for _, peer := range []*occupant{a, b} {
		var code string
		unpackInto(t, c.post("/sas/open", fieldsMap{"target": peer.d.account}, 409), &code)
		if code != "SAS_PEER_BUSY" {
			t.Fatalf("unexpected invitation result %q", code)
		}
		var state httpapi.LobbyState
		unpackInto(t, peer.post("/state", fieldsMap{}, 200), &state)
		if len(state.Invitations) != 0 {
			t.Fatal("busy invitation appeared in the lobby")
		}
	}
	// Neither refusal consumes the original exchange or occupies C.
	var message struct {
		Kind string `cbor:"kind"`
	}
	unpackInto(t, a.post("/sas/next", fieldsMap{"id": id}, 200), &message)
	if message.Kind != "peer" {
		t.Fatal("original verification was interrupted")
	}
	b.post("/sas/cancel", fieldsMap{"id": id}, 200)
	unpackInto(t, c.post("/sas/open", fieldsMap{"target": a.d.account}, 200), &id)
	a.post("/sas/join", fieldsMap{"id": id}, 200)
}

func TestSASRelayInterop(t *testing.T) {
	f := startGateway(t)
	old, newcomer, other := f.connect(t), f.connect(t), f.open(t, true)
	sec := old.c.OK(1)
	admin := rootDevice(old, sec, seed(42))
	r := old.register(admin, "Robin")
	check(t, f.db.Bootstrap(t.Context(), f.instance.Site, r.ID, r.Fingerprint))
	old.activate(admin, sec)
	old.login(admin)
	u := other.c.OK(1)
	friend := rootDevice(other, u, seed(52))
	r = other.register(friend, "Member")
	old.admin("/admin/approve", fieldsMap{"request": r.ID, "fingerprint": r.Fingerprint})
	other.activate(friend, u)
	other.login(friend)
	checkInvitationEvents(t, old, other, admin, friend.account)
	watch := must(sql.Open("sqlite", f.db.Path()))
	defer watch.Close()
	connection := must(watch.Conn(t.Context()))
	defer connection.Close()
	dataVersion := func() int {
		var v int
		check(t, connection.QueryRowContext(t.Context(), "PRAGMA data_version").Scan(&v))
		return v
	}
	run := func(candidate bool) {
		before := dataVersion()
		i, z := old, other
		var opening fieldsMap
		var tuple, keys []byte
		if candidate {
			i, z = newcomer, old
			keys = i.c.OK(2)
			tuple = pack(6, "pair-candidate", f.instance.Site.SID[:], f.instance.Site.Origin, seed(61), i.c.OK(3, keys[:32]), i.c.OK(4, keys[32:96]), i.c.OK(4, keys[96:]))
			opening = fieldsMap{"candidate": tuple}
		} else {
			opening = fieldsMap{"target": friend.account}
		}
		for _, field := range []string{"room_id", "signature"} {
			withExtra := maps.Clone(opening)
			withExtra[field] = []byte{1}
			i.post("/sas/open", withExtra, 400)
		}
		var id []byte
		unpackInto(t, i.post("/sas/open", opening, 200), &id)
		args := fieldsMap{"id": id}
		if candidate {
			other.post("/sas/next", args, 403)
			z.post("/sas/join", fieldsMap{"id": id, "hash": seed(0)}, 403)
			args["hash"] = identity.Hash(tuple)
		} else {
			newcomer.post("/sas/join", args, 403)
		}
		var initial []byte
		unpackInto(t, z.post("/sas/join", args, 200), &initial)
		send := func(n *nativeTunnel, kind string, w []byte) {
			n.post("/sas/send", fieldsMap{"id": id, "kind": kind, "wire": w}, 200)
		}
		next := func(n *nativeTunnel, kind string) []byte {
			var m struct {
				Kind string `cbor:"kind"`
				Wire []byte `cbor:"wire"`
			}
			unpackInto(t, n.post("/sas/next", fieldsMap{"id": id}, 200), &m)
			if m.Kind != kind {
				t.Fatal("wrong event", m.Kind)
			}
			return m.Wire
		}
		peer := next(i, "peer")
		var first, reply []byte
		if candidate {
			equal(t, tuple, initial)
			equal(t, peer, admin.bundle())
			first = i.c.OK(37, tuple, peer, keys[96:], id)
			send(i, "flight", first)
			reply = z.c.OK(38, admin.bundle(), initial, admin.secret[96:], next(z, "flight"), id)
		} else {
			equal(t, initial, admin.bundle())
			equal(t, peer, friend.bundle())
			first = i.c.OK(30, admin.bundle(), peer, admin.secret[96:])
			send(i, "flight", first)
			reply = z.c.OK(31, friend.bundle(), initial, friend.secret[96:], next(z, "flight"))
		}
		send(z, "flight", reply)
		send(i, "flight", i.c.OK(32, next(i, "flight")))
		send(z, "flight", z.c.OK(32, next(z, "flight")))
		i.c.OK(32, next(i, "flight"))
		code := i.c.OK(33)
		equal(t, code, z.c.OK(33))
		send(i, "tag", i.c.OK(34, code))
		send(z, "tag", z.c.OK(34, code))
		pi := i.c.OK(35, next(i, "tag"))
		pz := z.c.OK(35, next(z, "tag"))
		if dataVersion() != before {
			t.Fatal("SAS relay committed a SQLite write before certificate issuance")
		}
		if !candidate {
			if len(pi) != 48 || len(pz) != 48 {
				t.Fatal("unexpected key export in friend mode")
			}
			return
		}
		equal(t, pi[48:], pz[48:])
		equal(t, pz[:48], identity.Hash(tuple))
		cert := z.c.OK(5, admin.bundle(), admin.secret[:32], seed(61), i.c.OK(3, keys[:32]), i.c.OK(4, keys[32:96]), i.c.OK(4, keys[96:]))
		box := sealForTest(pz[48:], sec[32:64], seed(61))
		var claim []byte
		unpackInto(t, z.post("/pair", fieldsMap{"cert": cert, "box": box}, 200), &claim)
		send(z, "claim", claim)
		var p store.Pairing
		unpackInto(t, i.post("/pair/pickup", fieldsMap{"claim": next(i, "claim")}, 200), &p)
		g := must(cipher.NewGCM(must(aes.NewCipher(pi[48:]))))
		if !bytes.Equal(must(g.Open(nil, p.Box[:12], p.Box[12:], seed(61))), sec[32:64]) {
			t.Fatal("sync key changed")
		}
		child := nativeDevice{account: p.Account, root: p.Root, id: seed(61), chain: p.Chain, secret: keys}
		i.login(child)
		z.post("/me", fieldsMap{}, 403)
	}
	t.Run("certified-friends", func(t *testing.T) { run(false) })
	t.Run("unsigned-candidate", func(t *testing.T) { run(true) })
}

func checkInvitationEvents(t *testing.T, sender, recipient *nativeTunnel, from nativeDevice, target []byte) {
	t.Helper()
	// Stay below the periodic lobby recheck. Every transition must wake the stream.
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	body, err := recipient.roundTrip(ctx, "/events", "", must(enc.Marshal(fieldsMap{})), 200)
	check(t, err)
	defer body.Close()
	events := cbor.NewDecoder(body)
	expect := func(id []byte) {
		t.Helper()
		for {
			var state httpapi.LobbyState
			check(t, events.Decode(&state))
			if state.Invitations == nil {
				t.Fatal("missing invitation list")
			}
			if id == nil && len(state.Invitations) == 0 {
				return
			}
			if len(state.Invitations) == 1 && bytes.Equal(state.Invitations[0].ID, id) {
				row := state.Invitations[0]
				equal(t, row.Account, from.account)
				equal(t, row.Device, from.id)
				equal(t, row.Fingerprint, identity.Hash(from.chain[len(from.chain)-1]))
				return
			}
		}
	}
	expect(nil)
	var id []byte
	unpackInto(t, sender.post("/sas/open", fieldsMap{"target": target}, 200), &id)
	expect(id)
	var theirs, ours httpapi.LobbyState
	unpackInto(t, recipient.post("/state", fieldsMap{}, 200), &theirs)
	unpackInto(t, sender.post("/state", fieldsMap{}, 200), &ours)
	if len(theirs.Invitations) != 1 || len(ours.Invitations) != 0 {
		t.Fatal("invitation must only appear in the recipient's snapshot")
	}
	sender.post("/sas/cancel", fieldsMap{"id": id}, 200)
	expect(nil)
	unpackInto(t, sender.post("/sas/open", fieldsMap{"target": target}, 200), &id)
	expect(id)
	sender.post("/sas/decline", fieldsMap{"id": id}, 403)
	recipient.post("/sas/decline", fieldsMap{"id": id, "watch": true}, 400)
	recipient.post("/sas/decline", fieldsMap{"id": id}, 200)
	expect(nil)
	sender.post("/sas/next", fieldsMap{"id": id}, 403)
	unpackInto(t, sender.post("/sas/open", fieldsMap{"target": target}, 200), &id)
	expect(id)
	recipient.post("/sas/join", fieldsMap{"id": id}, 200)
	expect(nil)
	recipient.post("/sas/decline", fieldsMap{"id": id}, 403)
	recipient.post("/sas/cancel", fieldsMap{"id": id}, 200)
}
