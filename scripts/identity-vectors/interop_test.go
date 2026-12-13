package main

import (
	"bytes"
	"crypto/mlkem"
	"encoding/binary"
	"os"
	"testing"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/testv6"
)

func scalar(n uint64) []byte                         { return binary.BigEndian.AppendUint64(nil, n) }
func launch(t *testing.T, exe string) *testv6.Bridge { return testv6.Launch(t, exe, site) }
func equal(t *testing.T, a, b []byte) {
	t.Helper()
	if !bytes.Equal(a, b) {
		t.Fatalf("byte mismatch (lengths %d, %d)", len(a), len(b))
	}
}

func corrupt(b []byte) []byte       { c := bytes.Clone(b); c[len(c)-1] ^= 1; return c }
func bundle(certs ...[]byte) []byte { return pack(seed(4), signing(3), append([][]byte{}, certs...)) }

func TestNativeInterop(t *testing.T) {
	exe := testv6.BuildBridge(t)
	raw := must(os.ReadFile("../../internal/identity/testdata/v6.cbor"))
	equal(t, raw, vectors())
	var v [][]byte
	if err := cbor.Unmarshal(raw, &v); err != nil || len(v) != 15 {
		t.Fatalf("fixture: %v", err)
	}
	t.Run("COSEBothDirections", func(t *testing.T) {
		c := launch(t, exe)
		equal(t, c.OK(3, seed(3)), signing(3))
		equal(t, c.OK(4, repeat(11, 64)), keys(10).Login)
		d := c.OK(9, seed(1), scalar(generation), scalar(start), scalar(end), signing(2))
		m := c.OK(10, seed(2), scalar(generation), d)
		equal(t, d, v[0])
		equal(t, m, v[1])
		if _, _, err := site.VerifyServer(identity.Hash(signing(1)), signing(1), d, m, generation, start); err != nil {
			t.Fatal(err)
		}
		x, y := keys(10), keys(20)
		a := c.OK(5, bundle(), seed(3), seed(5), x.Sig, x.Login, x.Peer)
		z := c.OK(5, bundle(v[2]), seed(10), seed(6), y.Sig, y.Login, y.Peer)
		equal(t, a, v[2])
		equal(t, z, v[3])
		equal(t, c.OK(6, bundle(v[2], v[3])), pack(seed(4), seed(6), y.Sig, y.Login, y.Peer, identity.Hash(z)))
		rev := c.OK(7, bundle(a), seed(10), bundle(a, z))
		equal(t, rev, v[4])
		c.OK(8, bundle(a), bundle(a, z), v[4])
		first := must(site.VerifyChain(id(4), signing(3), [][]byte{a}))
		second := must(site.VerifyChain(id(4), signing(3), [][]byte{a, z}))
		if err := first.VerifyRevocation(second, rev); err != nil {
			t.Fatal(err)
		}
		c.Reject(6, bundle(a, corrupt(z)))
		c.Reject(6, bundle(z))
		c.Reject(8, bundle(a), bundle(a, z), corrupt(rev))
		c.Reject(5, bundle(), seed(3), seed(5), x.Sig, x.Login, x.Login)
		c.Reject(5, bundle(a), seed(3), seed(6), y.Sig, y.Login, y.Peer)
	})
	t.Run("RecoveryBothDirections", func(t *testing.T) {
		c := launch(t, exe)
		for _, tc := range []struct {
			kind        string
			plain, wire []byte
		}{
			{"chirpkey", bytes.Join([][]byte{seed(3), seed(32), seed(4)}, nil), v[9]},
			{"chirproot", seed(1), v[10]},
		} {
			kind := []byte(tc.kind)
			equal(t, c.OK(12, kind, password, tc.wire), tc.plain)
			equal(t, c.OK(12, kind, password, must(site.Backup(tc.kind, password, tc.plain))), tc.plain)
			equal(t, must(site.Restore(tc.kind, password, c.OK(11, kind, password, tc.plain))), tc.plain)
			c.Reject(12, kind, password, corrupt(tc.wire))
			c.Reject(12, kind, []byte("too short"), tc.wire)
		}
		// A correctly authenticated old file still lacks the account binding.
		legacy := append(seed(3), seed(32)...)
		file := backup("chirpkey", legacy, 44)
		if _, err := site.Restore("chirpkey", password, file); err == nil {
			t.Fatal("accepted account backup without account ID")
		}
		c.Reject(11, []byte("chirpkey"), password, legacy)
		c.Reject(12, []byte("chirpkey"), password, file)
	})
	t.Run("RustInitiatorGoResponderSAS", func(t *testing.T) {
		c := launch(t, exe)
		first := byteFields(t, c.OK(30, bundle(v[2]), bundle(v[2], v[3]), repeat(12, 64)), 6)
		tx, a, b := first[0], identity.Hash(v[2]), identity.Hash(v[3])
		equal(t, first[1], a)
		equal(t, first[2], b)
		ephemeral := must(mlkem.NewEncapsulationKey1024(first[4]))
		ks, cs := ephemeral.Encapsulate()
		ba, cb := kem(12).EncapsulationKey().Encapsulate()
		cts := pack(tx, cs, cb)
		rb := seed(99)
		reveal := byteFields(t, c.OK(32, pack(tx, rb, identity.Hash(cts))), 4)
		equal(t, reveal[0], tx)
		equal(t, reveal[1], first[4])
		ra := reveal[2]
		equal(t, first[3], identity.Hash(bytes.Join([][]byte{[]byte("sas-commit"), tx, a, b, first[4], ra}, nil)))
		equal(t, first[5], identity.Hash(reveal[3]))
		ab := must(kem(22).Decapsulate(reveal[3]))
		code, send, receive := sas(tx, a, b, ra, rb, ks, ab, ba)
		c.OK(32, cts)
		equal(t, c.OK(33), code)
		equal(t, c.OK(34, code), send)
		equal(t, c.OK(35, receive), b)
		c.Reject(35, receive)
	})
	testTLS(t, exe, v[2])
}

func byteFields(t *testing.T, raw []byte, n int) [][]byte {
	t.Helper()
	var fields [][]byte
	if err := cbor.Unmarshal(raw, &fields); err != nil || len(fields) != n {
		t.Fatalf("invalid CBOR fields: %v", err)
	}
	equal(t, must(enc.Marshal(fields)), raw)
	return fields
}
