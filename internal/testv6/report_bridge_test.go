package testv6

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"testing"
	"time"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
)

// Cross the HTTP/ABI boundary using the same ordered decoder, init builder
// and return type as the live fixture. Only the independent vectors have
// fixed Qs. Never add a deterministic key or random source to the C bridge.
func TestRotationBridgeVectors(t *testing.T) {
	var corpus struct {
		Cases []struct {
			N, Me int
			HTTP  map[string]string
			ABI   struct {
				Op74, Op75, Op76    []string
				Out74, Out75, Out76 string
				Null                string `json:"init_null"`
				Empty               string `json:"out76_null"`
			}
		}
	}
	check(t, json.Unmarshal(must(os.ReadFile(vectorDir+"rotation.json")), &corpus))
	for _, tc := range corpus.Cases {
		t.Run(fmt.Sprint(tc.N), func(t *testing.T) {
			abi := tc.ABI
			http := func(name string) []byte { return must(hex.DecodeString(tc.HTTP[name])) }
			match := func(want []string, args ...[]byte) {
				t.Helper()
				if len(want) != len(args) {
					t.Fatal("wrong rotation arity")
				}
				for i, v := range args {
					equal(t, v, must(hex.DecodeString(want[i])))
				}
			}
			var req, accept group.Request
			var snapshot group.Event
			var m confirmationMember
			check(t, httprequest.Decode(http("readies"), &req))
			check(t, httprequest.Decode(http("state"), &snapshot))
			check(t, httprequest.Decode(http("reply"), &m.readies))
			check(t, httprequest.Decode(http("accept"), &accept))
			raw := must(hex.DecodeString(req.Round))
			match(abi.Op74, raw)
			equal(t, req.Challenge, must(hex.DecodeString(abi.Out74)))
			equal(t, req.Challenge, snapshot.State.RotateChallenges[tc.Me])
			match(abi.Op75, raw, must(enc.Marshal(snapshot.State.RotateChallenges)), []byte{byte(4 - tc.Me%5)})
			equal(t, must(enc.Marshal(accept.RotateBoxes)), must(hex.DecodeString(abi.Out75)))
			h := time.Now()
			m.q, m.a = h.Add(-600*time.Millisecond), h.Add(-300*time.Millisecond)
			for _, name := range []string{"switch", "switch_null"} {
				if name == "switch_null" && tc.N == 10 {
					continue
				}
				ev := receivedEvent{at: h.Add(-10 * time.Millisecond)}
				check(t, httprequest.Decode(http(name), &ev.Event))
				args := m.rotationArgs(ev, h, 990, 3000)
				out := abi.Out76
				if name == "switch" {
					match(abi.Op76, args...)
				} else {
					equal(t, args[4], must(hex.DecodeString(abi.Null)))
					out = abi.Empty
				}
				var result rotationResult
				check(t, httprequest.Decode(must(hex.DecodeString(out)), &result))
				if len(result.Audio) != tc.N-1 || (result.Grant > 0) != (name == "switch") ||
					(result.Proof > 0) != (tc.N > 1 && name == "switch") {
					t.Fatal("wrong 76 output")
				}
			}
		})
	}
}

// Drive the public C entry point directly, with no gateway and no way for
// the harness to install a key, choose a nonce, or inject a decoded row.
func TestReportBridge(t *testing.T) {
	exe := BuildBridge(t)
	site := identity.Site{SID: [32]byte(pattern(0x41, 32)), Origin: "https://fixture.test:443"}
	session, round := pattern(0x42, 32), pattern(0x43, 32)
	target := pack("add", nil, 3)
	var clients [2]*Bridge
	var devices [2]nativeDevice
	var roster [2][][]byte
	for i := range clients {
		c := Launch(t, exe, site)
		clients[i] = c
		d := rootDevice(&nativeTunnel{t: t, c: c}, c.OK(1), pattern(i+11, 32))
		devices[i] = d
		roster[i] = [][]byte{pattern(i+1, 32), d.account, d.id, identity.Hash(d.chain[0])}
		c.OK(40, []byte("friends"), session, roster[i][0], d.bundle())
		c.OK(66)
		c.OK(67, scalar(60000))
	}
	a, z := clients[0], clients[1]
	for _, op := range []uint32{74, 75, 76} {
		a.Reject(op)
		a.Reject(op, round)
	}
	wire := must(enc.Marshal(roster))
	a.Reject(63, round, wire)
	a.Reject(63, round, pack(roster[1], roster[0]), target)
	a.Reject(63, round, wire, target, nil)
	for _, tc := range []struct {
		name string
		data []byte
	}{
		{"missing_base", pack("add", 3)},
		{"missing_revision", pack("add", nil)},
		{"extra_item", pack("add", nil, 3, 42)},
		{"trailing", append(bytes.Clone(target), 0)},
		{"noncanonical", append(bytes.Clone(target[:len(target)-1]), 0x18, 3)},
		{"wrong_type", pack("add", nil, "3")},
		{"unknown_kind", pack("other", nil, 3)},
		{"unexpected_base", pack("add", round, 3)},
		{"no_active_round", pack("rotate", round, 3)},
		{"zero_revision", pack("add", nil, 0)},
		{"revision_too_low", pack("add", nil, 2)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if _, ok, err := a.exchange(63, round, wire, tc.data); err != nil || ok {
				t.Fatalf("invalid target: accepted=%v error=%v", ok, err)
			}
			if _, ok, err := a.exchange(70, round, []byte{0, 0}); err != nil || ok {
				t.Fatalf("unexpected candidate: accepted=%v error=%v", ok, err)
			}
		})
	}
	fake := bytes.Clone(wire)
	fake[bytes.Index(fake, roster[0][1])] ^= 1
	a.Reject(63, round, fake, target)
	// A legitimate bundle with the wrong account for the frozen slot must
	// not complete a link even when the device and fingerprint are exact.
	wrongPeer := bytes.Clone(wire)
	wrongPeer[bytes.Index(wrongPeer, roster[1][1])] ^= 1
	attempt := pattern(0x39, 32)
	a.OK(63, attempt, wrongPeer, target)
	a.Reject(41, attempt, roster[1][0], devices[1].bundle(), devices[0].secret[96:])
	a.Reject(50, attempt, roster[0][0])
	attempt = pattern(0x3a, 32)
	a.OK(63, attempt, wire, target)
	// Either revision would be valid for a newcomer, but the first call
	// already froze this candidate's target. A conflict discards it.
	a.Reject(63, attempt, wire, pack("add", nil, 4))
	a.Reject(70, attempt, []byte{0, 0})
	a.Reject(63, attempt, wire, target)
	attempt = pattern(0x3b, 32)
	a.OK(63, attempt, wire, target)
	a.Reject(63, attempt, wrongPeer, target)
	a.Reject(70, attempt, []byte{0, 0})
	for _, c := range clients {
		c.OK(63, round, wire, target)
		c.OK(63, round, wire, target)
		c.Reject(73, round)
	}
	m1 := a.OK(41, round, roster[1][0], devices[1].bundle(), devices[0].secret[96:])
	m2 := z.OK(42, round, roster[0][0], devices[0].bundle(), devices[1].secret[96:], m1)
	m3 := a.OK(43, round, roster[1][0], m2)
	z.OK(43, round, roster[0][0], m3)

	buildRound := func(r []byte) ([2][3][]byte, [2][]byte) {
		var prep [2][2]cbor.RawMessage
		var result [2][3][]byte
		var out [2][]byte
		for i, c := range clients {
			unpackInto(t, c.OK(50, r, roster[0][0]), &prep[i])
		}
		offers := pack(prep[0][0], prep[1][0])
		tagsA, tagsZ := a.OK(51, r, offers), z.OK(51, r, offers)
		unpackInto(t, a.OK(52, r, tagsZ, pack(prep[1][1])), &result[0])
		unpackInto(t, z.OK(52, r, tagsA, result[0][0]), &result[1])
		equal(t, result[0][1], result[1][1])
		for i, c := range clients {
			c.Reject(70, r, []byte{0, 1 << i})
			c.Reject(70, r, []byte{0, 4})
			c.Reject(70, r, scalar(1))
			rev := c.OK(70, r, []byte{0, 1 << (1 - i)})
			equal(t, rev, c.OK(70, r, []byte{0, 1 << (1 - i)}))
			if bytes.Equal(r, round) {
				equal(t, rev, scalar(1))
			}
			out[i] = c.OK(71, r)
			equal(t, out[i], c.OK(71, r))
			if len(out[i]) != 29 {
				t.Fatal("candidate envelope")
			}
			c.Reject(73, r)
			c.Reject(64, r, []byte{0})
		}
		return result, out
	}
	result, out := buildRound(round)
	rh := identity.Hash(pack("roster", []any{reportProfile, site.SID[:], site.Origin, "friends", session}, 3, roster))
	for i, c := range clients {
		other := result[1-i]
		c.OK(60, round, other[1], other[2], out[1-i])
		c.OK(60, round, other[1], other[2], out[1-i])
		c.OK(72, round)
		c.OK(68, round)
		c.OK(53, round, other[1], other[2], scalar(0))
		var view [3]cbor.RawMessage
		unpackInto(t, c.OK(73, round), &view)
		equal(t, view[0], []byte{3})
		equal(t, view[1], must(enc.Marshal(rh)))
		var rows [2][4]any
		unpackInto(t, view[2], &rows)
		if rows[i][3] != "local" || rows[1-i][3] != "fresh" || rows[1-i][1] != uint64(1<<i) {
			t.Fatal("unverified row")
		}
	}

	type request struct {
		ticket       []byte
		audio, trust [][]byte
	}
	begin := func(c *Bridge) request {
		var wire [3]cbor.RawMessage
		unpackInto(t, c.OK(64, round, []byte{2}), &wire)
		var v request
		unpackInto(t, wire[0], &v.ticket)
		unpackInto(t, wire[1], &v.audio)
		unpackInto(t, wire[2], &v.trust)
		if len(v.ticket) != 32 || len(v.audio) != 1 || len(v.trust) != 1 || len(v.trust[0]) != 42 {
			t.Fatal("active envelope")
		}
		return v
	}
	null := pack(nil)
	finish := func(c *Bridge, q request, audio, trust []byte) []byte {
		return c.OK(65, round, q.ticket, scalar(3000), scalar(1000), audio, trust)
	}
	x, y := begin(a), begin(z)
	if x.audio[0] != nil || binary.BigEndian.Uint64(x.trust[0]) != 1 {
		t.Fatal("first renewal")
	}
	equal(t, finish(a, x, null, pack(y.trust[0])), pack([]any{nil}, false, []any{}))
	finish(z, y, null, pack(x.trust[0]))
	frame := a.OK(101, roster[0][0], []byte{248, 1, 2})
	x, y = begin(a), begin(z)
	if len(x.audio[0]) != 37 || len(y.audio[0]) != 37 {
		t.Fatal("changed audio envelope")
	}
	finish(a, x, pack(y.audio[0]), pack(y.trust[0]))
	equal(t, z.OK(70, round, []byte{0, 0}), scalar(2))
	broken := bytes.Clone(x.trust[0])
	broken[12] ^= 1
	finish(z, y, pack(x.audio[0]), pack(broken))
	equal(t, z.OK(102, roster[0][0], frame), []byte{248, 1, 2})
	z.Reject(102, roster[0][0], frame)
	for _, bad := range [][]byte{nil, []byte{0x80}, pack([]byte{}), pack(make([]byte, 42)), append(pack(nil), 0)} {
		q := begin(a)
		args := [][]byte{round, q.ticket, scalar(3000), scalar(1000), null}
		if bad != nil {
			args = append(args, bad)
		}
		a.Reject(65, args...)
		a.Reject(65, round, q.ticket, scalar(3000), scalar(1000), null, null)
	}
	rotate := pack("rotate", round, 3)
	for _, bad := range [][]byte{
		pack("rotate", nil, 3), pack("rotate", pattern(0x49, 32), 3),
		pack("rotate", round, 2), pack("rotate", round, 4), pack("rebuild", nil, 3),
	} {
		a.Reject(63, pattern(0x4a, 32), wire, bad)
		a.OK(73, round)
	}
	for j, wrong := range []string{"old_args", "null", "tamper", "direction", "old_round", "changed_retry"} {
		next := pattern(0x50+j, 32)
		for _, c := range clients {
			c.OK(63, next, wire, rotate)
		}
		staged, trust := buildRound(next)
		args := [][]byte{next, staged[1][1], staged[1][2]}
		switch wrong {
		case "old_args":
		case "null":
			args = append(args, null)
		case "tamper":
			trust[1][10] ^= 1
			args = append(args, trust[1])
		case "direction":
			args = append(args, trust[0])
		case "old_round":
			args = append(args, out[1])
		case "changed_retry":
			a.OK(60, next, staged[1][1], staged[1][2], trust[1])
			args = append(args, out[1])
		}
		a.Reject(60, args...)
		a.Reject(72, next)
		a.Reject(71, next)
		a.Reject(70, next, []byte{0, 0})
		a.Reject(53, next, staged[1][1], staged[1][2], scalar(0))
		z.OK(54, next)
		a.OK(73, round)
		finish(a, begin(a), null, null)
		finish(z, begin(z), null, null)
	}
	// Exercise the same public arities as the vector buffers with real
	// random challenges. A failed seal consumes only this candidate.
	prepare := func(next []byte) ([2][3][]byte, [][]byte) {
		for _, c := range clients {
			c.OK(63, next, wire, pack("rotate", round, 3))
		}
		staged, trust := buildRound(next)
		qs := make([][]byte, 2)
		for i, c := range clients {
			qs[i] = c.OK(74, next)
			equal(t, qs[i], c.OK(74, next))
			c.OK(60, next, staged[1-i][1], staged[1-i][2], trust[1-i])
			c.OK(72, next)
			c.Reject(68, next) // No frozen row yet.
		}
		return staged, qs
	}
	for j, invalid := range []string{"arity74", "arity75", "duplicate", "swapped", "changed"} {
		next := pattern(0x60+j, 32)
		_, qs := prepare(next)
		state := []byte{2}
		switch invalid {
		case "arity74":
			a.Reject(74, next, nil)
		case "arity75":
			a.Reject(75, next, pack(qs[0], qs[1]))
		case "duplicate":
			a.Reject(75, next, pack(qs[0], qs[0]), state)
		case "swapped":
			a.Reject(75, next, pack(qs[1], qs[0]), state)
		case "changed":
			a.OK(75, next, pack(qs[0], qs[1]), state)
			a.Reject(75, next, pack(qs[0], corrupt(qs[1])), state)
		}
		a.Reject(74, next)
		z.OK(54, next)
		z.Reject(74, next)
		for _, c := range clients {
			finish(c, begin(c), null, null)
		}
	}
	for i, c := range clients {
		other := result[1-i]
		c.Reject(53, round, other[1], other[2], scalar(0))
		c.OK(73, round)
	}
	freeze := func(next []byte) ([2][3][]byte, [2][]byte) {
		staged, qs := prepare(next)
		all := must(enc.Marshal(qs))
		var rows, init [2][]byte
		for i, c := range clients {
			rows[i] = c.OK(75, next, all, []byte{2})
			equal(t, rows[i], c.OK(75, next, all, []byte{3}))
			if len(rows[i]) != 38 {
				t.Fatal("wrong 75 envelope")
			}
		}
		for i := range clients {
			init[i] = pack(roster[i][0], qs[i], cbor.RawMessage(rows[1-i]), nil, 0, 0, 0, 3000, 1)
		}
		return staged, init
	}
	next := pattern(0x67, 32)
	staged, init := freeze(next)
	for i, c := range clients {
		c.OK(68, next)
		out := c.OK(76, next, staged[1-i][1], staged[1-i][2], scalar(0), init[i])
		equal(t, out, pack(0, 0, []any{nil}))
		c.Reject(101, roster[i][0], []byte{248, 1})
		c.Reject(73, round)
	}
	round = next
	for _, c := range clients {
		r := begin(c)
		if r.audio[0] != nil {
			t.Fatal("null grant authorized audio")
		}
		finish(c, r, null, null)
	}
	frame = a.OK(101, roster[0][0], []byte{248, 1, 2})
	equal(t, z.openVoice(roster[0][0], frame, round, 3000), []byte{248, 1, 2})
	// After an ordered decision a bad confirmation must stop the sender.
	// Withdrawal separately erases both the verified row and the old ticket.
	next = pattern(0x69, 32)
	staged, init = freeze(next)
	z.OK(68, next)
	z.Reject(76, next, result[0][1], staged[0][2], scalar(0), init[1])
	z.Reject(101, roster[1][0], []byte{248, 1})
	z.Reject(73, round)
	z.Reject(64, round, []byte{0})
	z.Reject(73, next)
	z.Reject(57, []byte("retired"))
	q := begin(a)
	a.OK(44, roster[1][0])
	a.Reject(72, next)
	a.Reject(68, next)
	a.Reject(76, next, staged[1][1], staged[1][2], scalar(0), init[0])
	a.Reject(65, round, q.ticket, scalar(3000), scalar(1000), null, null)
	a.Reject(73, round)
	a.Reject(101, roster[0][0], []byte{248, 1})
	a.Reject(63, pattern(0x70, 32), wire, pack("rebuild", nil, 3))
	for _, c := range clients {
		c.OK(45)
		c.Reject(70, round, []byte{0, 0})
		c.Reject(73, round)
		c.Reject(64, round, []byte{0})
	}
}
