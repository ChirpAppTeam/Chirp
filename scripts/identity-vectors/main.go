// Command identity-vectors regenerates the public test-only v6 corpus.
// Run from the repository root with go run ./scripts/identity-vectors.
package main

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/hmac"
	"crypto/mlkem"
	"crypto/mlkem/mlkemtest"
	"crypto/sha512"
	"fmt"
	"os"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"golang.org/x/crypto/argon2"
)

func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}

var enc = must(cbor.CoreDetEncOptions().EncMode())

func pack(v ...any) []byte        { return must(enc.Marshal(v)) }
func repeat(x byte, n int) []byte { return bytes.Repeat([]byte{x}, n) }
func seed(x byte) []byte          { return repeat(x, 32) }
func id(x byte) [32]byte          { return [32]byte(seed(x)) }
func signing(x byte) []byte       { return must(identity.Public(seed(x))) }
func kem(x byte) *mlkem.DecapsulationKey1024 {
	return must(mlkem.NewDecapsulationKey1024(repeat(x, 64)))
}

func keys(x byte) identity.DeviceKeys {
	return identity.DeviceKeys{Sig: signing(x), Login: kem(x + 1).EncapsulationKey().Bytes(), Peer: kem(x + 2).EncapsulationKey().Bytes()}
}

var site = identity.Site{SID: id(9), Origin: "https://fixture.test:443"}
var password = []byte("fixture password")

const generation = 7
const start = 1700000000
const end = 1731536000

// Fixed salt, nonce and encapsulation coins exist only in this vector generator.
func backup(kind string, secret []byte, n byte) []byte {
	salt, nonce := repeat(n, 16), repeat(n+1, 12)
	k := argon2.IDKey(password, salt, 3, 65536, 4, 32)
	aead := must(cipher.NewGCM(must(aes.NewCipher(k))))
	h := []any{2, kind, site.SID[:], site.Origin, salt, nonce}
	ct := aead.Seal(nil, nonce, secret, pack(h...))
	return pack(append(h, ct)...)
}

// Independently derive the 39-bit comparison and the two confirmation tags.
func sas(tx, a, b, ra, rb, ephemeral, ab, ba []byte) (code, initiator, responder []byte) {
	context := bytes.Join([][]byte{tx, a, b}, nil)
	salt := bytes.Join([][]byte{ra, rb}, nil)
	ikm := bytes.Join([][]byte{ephemeral, ab, ba}, nil)
	derive := func(label string, n int) []byte {
		return must(hkdf.Key(sha512.New384, ikm, salt, label+string(context), n))
	}
	raw := derive("chirp-v6-sas-code", 5)
	first := uint16(raw[0])<<5 | uint16(raw[1]>>3)
	middle := uint16(raw[1]&7)<<10 | uint16(raw[2])<<2 | uint16(raw[3]>>6)
	last := uint16(raw[3]&63)<<7 | uint16(raw[4]>>1)
	code = fmt.Appendf(nil, "%04d-%04d-%04d", first, middle, last)
	confirm := func(label string) []byte {
		h := hmac.New(sha512.New384, derive(label, 32))
		h.Write(context)
		h.Write(salt)
		h.Write(code)
		return h.Sum(nil)
	}
	return code, confirm("chirp-v6-sas-I"), confirm("chirp-v6-sas-R")
}

// A single creator with fixed public inputs. Only the locally selected room
// changes between the two intent vectors.
func roomIntent(room string, cert []byte) []byte {
	creator := seed(2)
	offer := []any{creator, seed(3), signing(53), []byte{}}
	join := pack("chirp-voice-tree-v2", site.SID[:], site.Origin, room, seed(1), seed(7), []any{[]any{creator, seed(5), identity.Hash(cert)}})
	s := []any{"chirp-room-security-v1", site.SID[:], site.Origin, room, seed(1)}
	r := []any{[]any{creator, seed(4), seed(5), identity.Hash(cert)}}
	t := []any{"first", nil, 2}
	binding := identity.Hash(pack("round", s, seed(7), t, r, identity.Hash(join)))
	return identity.Hash(bytes.Join([][]byte{
		[]byte("chirp-room-security-v1/intent"), binding, creator, pack(identity.Hash(cert)), pack(offer),
	}, nil))
}

func vectors() []byte {
	d := must(site.Delegate(seed(1), generation, start, end, signing(2)))
	m := must(site.Manifest(seed(2), generation, d))
	root := signing(3)
	a := must(site.Issue(id(4), root, nil, seed(3), id(5), keys(10)))
	z := must(site.Issue(id(4), root, [][]byte{a}, seed(10), id(6), keys(20)))
	first := must(site.VerifyChain(id(4), root, [][]byte{a}))
	second := must(site.VerifyChain(id(4), root, [][]byte{a, z}))
	rev := must(first.Revoke(seed(10), second))
	k, ct, err := mlkemtest.Encapsulate1024(kem(11).EncapsulationKey(), seed(30))
	if err != nil {
		panic(err)
	}
	binding := repeat(31, 48)
	tag := must(first.LoginMAC(k, binding))
	account := backup("chirpkey", bytes.Join([][]byte{seed(3), seed(32), seed(4)}, nil), 40)
	server := backup("chirproot", seed(1), 42)
	code, i, r := sas(seed(1), repeat(2, 48), repeat(3, 48), seed(4), seed(5), seed(6), seed(7), seed(8))
	return pack(d, m, a, z, rev, ct, k, binding, tag, account, server, must(site.ExporterContext()), pack(code, i, r),
		roomIntent("room_A-1", a), roomIntent("room_a-1", a))
}

func main() {
	if err := os.WriteFile("internal/identity/testdata/v6.cbor", vectors(), 0644); err != nil {
		panic(err)
	}
}
