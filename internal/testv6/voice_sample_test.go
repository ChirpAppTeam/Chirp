package testv6

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/hmac"
	"crypto/sha512"
	"encoding/binary"
	"testing"

	"github.com/fxamacker/cbor/v2"
)

// Independently check one direction of the fresh synthetic ten-member
// transcript. Rust reconstructs the pair from the flights and joins the
// Welcome as a recipient. Never print or persist the pipe contents.
func verifyVoiceSample(t *testing.T, raw []byte) {
	var v [15][]byte
	unpackInto(t, raw, &v)
	defer func() {
		for _, b := range v {
			clear(b)
		}
	}()
	var ctx [7]cbor.RawMessage
	unpackInto(t, v[0], &ctx)
	var roster [10][3][]byte
	unpackInto(t, ctx[6], &roster)
	s, r := roster[0][0], roster[1][0]
	fingerprints := make([][]byte, 0, len(roster))
	for _, row := range roster {
		fingerprints = append(fingerprints, row[2])
	}
	join := func(parts ...[]byte) []byte { return bytes.Join(parts, nil) }
	hash := func(parts ...[]byte) []byte { h := sha512.Sum384(join(parts...)); return h[:] }
	var members [10][4][]byte
	unpackInto(t, v[10], &members)
	for i, row := range members {
		equal(t, row[0], roster[i][0])
		equal(t, row[2], roster[i][1])
		equal(t, row[3], roster[i][2])
	}
	site := []any{"chirp-room-security-v1", ctx[1], ctx[2], ctx[3], ctx[4]}
	target := []any{"rotate", v[11], 11}
	binding := hash(pack("round", site, ctx[5], target, members, hash(v[0])))
	intent := hash([]byte("chirp-room-security-v1/intent"), binding, s, must(enc.Marshal(fingerprints)), v[1])
	c := hash([]byte("chirp-v6-confirmation"), intent, v[2])
	tag := func(domain string, digest, want []byte) {
		h := hmac.New(sha512.New384, v[3])
		h.Write(join([]byte(domain), digest, s, r))
		if !hmac.Equal(h.Sum(nil)[:32], want) {
			t.Fatal("invalid synthetic tag", domain)
		}
	}
	tag("round_consent", intent, v[4])
	tag("round_ready", c, v[5])
	kdf := func(salt, secret, info []byte, n int) []byte {
		return must(hkdf.Key(sha512.New384, secret, salt, string(info), n))
	}
	open := func(key, iv, aad, ct []byte) []byte {
		g := must(cipher.NewGCM(must(aes.NewCipher(key))))
		return must(g.Open(nil, iv, ct, aad))
	}
	// Frame zero follows 16 left branches, all with base zero.
	k := kdf(c, v[6], join([]byte("chirp-voice-init-v1"), s), 32)
	for depth := byte(0); depth < 16; depth++ {
		k = kdf(c, k, join([]byte("chirp-voice-split-v1"), s, []byte{depth, 0, 0, 0, 0}), 64)[:32]
	}
	w, b := v[8], v[9]
	if len(w) != 33 || w[0] != 248 || binary.BigEndian.Uint16(w[19:]) != 0 || len(b) != 37 || binary.BigEndian.Uint64(b) != 1 {
		t.Fatal("invalid synthetic envelope")
	}
	body := open(k, w[21:], join([]byte("chirp-voice-frame-v1"), c, s, w[:1], w[19:]), w[1:19])
	key := kdf(v[7], v[3], join([]byte("chirp-v6-audio-direction-v2"), c, s, r), 32)
	progress := open(key, join(make([]byte, 4), b[:8]), join([]byte("chirp-voice-progress-v1"), c, s, r, b[:8]), b[8:])
	if !bytes.Equal(body, []byte{1, 2}) || len(progress) != 13 || progress[0] != 2 || binary.BigEndian.Uint64(progress[1:]) != 0 || binary.BigEndian.Uint32(progress[9:]) != 1 {
		t.Fatal("synthetic media or progress mismatch")
	}
	var challenges, row [][]byte
	unpackInto(t, v[12], &challenges)
	unpackInto(t, v[14], &row)
	if len(challenges) != 10 || len(row) != 9 {
		t.Fatal("incomplete synthetic rotation")
	}
	rh := hash(pack("roster", site, 11, members))
	x := []any{site, binding, c, v[11], ctx[5], rh, s, r, hash(v[12]), challenges[1]}
	plain := open(rotationKey(v[3], v[13], "rotate-key", x), make([]byte, 12), pack("rotate-report", x), row[0])
	equal(t, plain, join(scalar(1), []byte{0, 0, 2}, scalar(1)))
	t.Log("Go verified consent, ready, rotation, frame zero and progress from fresh pqKK and OpenMLS exports")
}
