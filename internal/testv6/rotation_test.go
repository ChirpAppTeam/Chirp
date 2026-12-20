package testv6

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/hmac"
	"crypto/sha512"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"maps"
	"slices"
	"testing"
)

// Independent of the relay structs and of the native ABI. The checked-in
// examples were encoded separately using Node's crypto and a small CBOR encoder.
// Only synthetic inputs are used here. Normal tests never write the fixtures.
const rotationProfile = "chirp-voice-tree-v2"

func rotationHash(wire []byte) []byte {
	sum := sha512.Sum384(wire)
	return sum[:]
}

func rotationKey(d, e []byte, purpose string, x []any) []byte {
	return must(hkdf.Key(sha512.New384, d, e, string(pack(purpose, x)), 32))
}

func rotationGCM(key []byte) cipher.AEAD {
	return must(cipher.NewGCM(must(aes.NewCipher(key))))
}

func rotationWire(v any) string {
	return hex.EncodeToString(must(enc.Marshal(v)))
}

func rotationDirection(i, j int) []byte { return pattern(0x45+10*i+j, 32) }

// Alter only the opening inputs. Never generate a second packet with the
// same directional key, even for an invalid example.
func checkRotationBinding(t *testing.T, x []any, e, box []byte) {
	t.Helper()
	d := rotationDirection(0, 1)
	try := func(t *testing.T, key []byte, aad []byte) {
		t.Helper()
		if _, err := rotationGCM(key).Open(nil, make([]byte, 12), box, aad); err == nil {
			t.Fatal("accepted a packet outside its direction or purpose")
		}
	}
	aad := pack("rotate-report", x)
	t.Run("reverse_secret", func(t *testing.T) {
		try(t, rotationKey(rotationDirection(1, 0), e, "rotate-key", x), aad)
	})
	t.Run("swapped_salt_ikm", func(t *testing.T) {
		try(t, rotationKey(e, d, "rotate-key", x), aad)
	})
	t.Run("wrong_key_label", func(t *testing.T) {
		try(t, rotationKey(d, e, "trust-key", x), aad)
	})
	t.Run("wrong_aad", func(t *testing.T) {
		try(t, rotationKey(d, e, "rotate-key", x), pack("trust-aad", x))
	})
	for i, name := range []string{"site", "binding", "confirmation", "base", "round", "roster", "direction", "recipient", "challenge_set", "recipient_Q"} {
		t.Run(name, func(t *testing.T) {
			wrong := slices.Clone(x)
			switch i {
			case 0:
				site := slices.Clone(x[0].([]any))
				site[3] = "room_Lab"
				wrong[i] = site
			case 6:
				wrong[6], wrong[7] = x[7], x[6]
			default:
				raw := bytes.Clone(x[i].([]byte))
				raw[0] ^= 1
				wrong[i] = raw
			}
			try(t, rotationKey(d, e, "rotate-key", wrong), pack("rotate-report", wrong))
		})
	}
}

func TestRotationVectors(t *testing.T) {
	site := []any{reportProfile, pattern(0x41, 32), "https://fixture.test:443", "room_lab", pattern(0x42, 32)}
	var cases []fieldsMap
	for _, n := range []int{1, 2, 10} {
		cases = append(cases, rotationExample(t, site, n))
	}
	checkReportJSON(t, "rotation.json", fieldsMap{
		"voice_profile": rotationProfile, "site_cbor": rotationWire(site), "export_label": rotationProfile + "/rotate",
		"directions": "D[i,j] = (0x45 + 10*i + j) repeated 32 times, zero-based", "cases": cases,
	})
}

func rotationExample(t *testing.T, site []any, n int) fieldsMap {
	t.Helper()
	hx := hex.EncodeToString
	me, revision := n/2, n+1
	base, round := pattern(0x50+n, 32), pattern(0x60+n, 32)
	f, e := pattern(0x70+n, 48), pattern(0x80+n, 32)
	target := []any{"rotate", base, revision}
	var roster, voice [][][]byte
	var members []fieldsMap
	var entries []string
	var qs [][]byte
	for i := range n {
		entry, account, device, cert := pattern(1+i, 32), pattern(0x11+i, 32), pattern(0x21+i, 32), pattern(0x31+i, 48)
		roster = append(roster, [][]byte{entry, account, device, cert})
		voice = append(voice, [][]byte{entry, device, cert})
		entries = append(entries, hx(entry))
		members = append(members, fieldsMap{"entry_id": hx(entry), "account": hx(account),
			"device": device, "admitted": true, "alias": hx(pattern(0xb0+i, 32))})
		qs = append(qs, pattern(0xa0+i, 32))
	}
	j := rotationHash(pack(rotationProfile, site[1], site[2], site[3], site[4], round, voice))
	b := rotationHash(pack("round", site, round, target, roster, j))
	rh := rotationHash(pack("roster", site, revision, roster))
	qh := rotationHash(must(enc.Marshal(qs)))
	result := fieldsMap{
		"n": n, "me": me, "roster_cbor": rotationWire(roster), "target_cbor": rotationWire(target),
		"j": hx(j), "rh": hx(rh), "binding": hx(b), "confirmation": hx(f), "synthetic_export": hx(e),
		"challenges_cbor": rotationWire(qs),
	}
	state := func(i int) byte { return byte(4 - i%5) }
	context := func(from, to int) []any {
		return []any{site, b, f, base, round, rh, roster[from][0], roster[to][0], qh, qs[to]}
	}
	plaintext := func(from, to int) []byte {
		row := binary.BigEndian.AppendUint16(scalar(uint64(2+from)), (1<<n)-1-(1<<from))
		return binary.BigEndian.AppendUint64(append(row, state(from)), uint64(10*from+to+1))
	}
	// Generate once per sender, then route the saved bytes by recipient.
	var nonce [12]byte
	sent := make([][][]byte, n)
	var outbound, inbound []string
	for i := range n {
		sent[i] = make([][]byte, 0, n-1)
		for k := range n {
			if i == k {
				continue
			}
			x := context(i, k)
			key := rotationKey(rotationDirection(i, k), e, "rotate-key", x)
			aad, plain := pack("rotate-report", x), plaintext(i, k)
			box := rotationGCM(key).Seal(nil, nonce[:], plain, aad)
			if len(box) != 35 {
				t.Fatal("rotate box length")
			}
			sent[i] = append(sent[i], box)
			if i == 0 && k == 1 {
				result["a_to_b"] = fieldsMap{"x_cbor": rotationWire(x), "key": hx(key),
					"aad_sha384": hx(rotationHash(aad)), "plain": hx(plain), "box": hx(box)}
				t.Run(fmt.Sprintf("members_%d", n), func(t *testing.T) {
					checkRotationBinding(t, x, e, box)
				})
			}
		}
		outbound = append(outbound, rotationWire(sent[i]))
	}
	tags, ready := []byte{}, [][]byte{}
	var received [][]byte
	audio := []any{}
	for to := range n {
		row := make([][]byte, 0, n-1)
		for from := range n {
			if from == to {
				continue
			}
			slot := to
			if from < to {
				slot--
			}
			box := sent[from][slot]
			row = append(row, box)
			d := rotationDirection(from, to)
			x := context(from, to)
			key := rotationKey(d, e, "rotate-key", x)
			plain, err := rotationGCM(key).Open(nil, nonce[:], box, pack("rotate-report", x))
			check(t, err)
			equal(t, plain, plaintext(from, to))
			if to == me {
				a, z := roster[from][0], roster[to][0]
				mac := hmac.New(sha512.New384, d)
				mac.Write(bytes.Join([][]byte{[]byte("round_ready"), f, a, z}, nil))
				tags = append(tags, mac.Sum(nil)[:32]...)
				y := []any{site, b, f, round, "candidate", a, z}
				ready = append(ready, reportPacket(y, d, pattern(0x45, 32), 0, 1, 0, 0))
				var value any
				if plain[10] != 0 {
					value = int(plain[10])
				}
				audio = append(audio, value)
			}
		}
		inbound = append(inbound, rotationWire(row))
		if to == me {
			received = row
		}
	}
	result["outbound"], result["inbound"] = outbound, inbound

	common := fieldsMap{"session": site[4], "roster_revision": revision, "base": hx(base),
		"candidate_kind": "rotate", "target": entries, "members": members}
	snapshot := maps.Clone(common)
	maps.Copy(snapshot, fieldsMap{"voice_profile": rotationProfile, "active": hx(base), "hash": pattern(64, 48),
		"waiting": []any{}, "candidate": hx(round), "creator": entries[0], "verify_ready": true, "rotate_challenges": qs})
	request := func(extra fieldsMap) string {
		maps.Copy(extra, fieldsMap{"room": site[3], "entry_id": entries[me], "round": hx(round)})
		wire := rotationWire(extra)
		if len(wire)/2 > 4096 {
			t.Fatal("request exceeds 4 KiB")
		}
		return wire
	}
	initFields := fieldsMap{"entry_id": entries[me], "challenge": qs[me], "rotate_boxes": received}
	decision := func(init fieldsMap) string {
		event := maps.Clone(common)
		maps.Copy(event, fieldsMap{"kind": "switch", "round": hx(round), "hash": f, "old_receive_ms": 1000,
			"rotate_init": init})
		return rotationWire(event)
	}
	if n == 1 {
		result["reject_http"] = fieldsMap{
			"accept_missing_boxes": request(fieldsMap{"hash": f}),
			"accept_null_boxes":    request(fieldsMap{"hash": f, "rotate_boxes": nil}),
			"switch_missing_grant": decision(initFields),
		}
	}
	const now = 1800000060000
	rotation := fieldsMap{"number": 2, "reason": "scheduled_rotation", "established_at_ms": now - 60000,
		"switched_at_ms": now, "server_time_ms": now, "interval_ms": 60000, "next_in_ms": 60000, "members": n}
	initFields["grant"] = fieldsMap{"ttl_ms": 3000, "refresh_ms": 1000, "rotation": rotation}
	http := fieldsMap{
		"readies": request(fieldsMap{"challenge": qs[me]}),
		"reply":   rotationWire(fieldsMap{"data": tags, "trust_boxes": ready}),
		"state":   rotationWire(fieldsMap{"kind": "state", "state": snapshot}),
		"accept":  request(fieldsMap{"hash": f, "rotate_boxes": sent[me]}),
		"switch":  decision(initFields),
	}
	// Local times in ms: Q=0, A=300, S=590, SWITCH_BEGIN=600, commit=620.
	input := func(q []byte, boxes [][]byte, grant any) string {
		return hx(pack(roster[me][0], q, boxes, grant, 600, 300, 10, 3000, 1))
	}
	grant := []int{3000, 1000}
	proof := 970
	if n == 1 {
		proof = 0
	}
	abi := fieldsMap{
		"op74": []string{hx(round)}, "out74": hx(qs[me]),
		"op75": []string{hx(round), rotationWire(qs), hx([]byte{state(me)})}, "out75": outbound[me],
		"op76":  []string{hx(round), hx(f), hx(tags), hx(scalar(990)), input(qs[me], received, grant)},
		"out76": hx(pack(2680, proof, audio)),
	}
	if n <= 2 {
		initFields["grant"] = nil
		http["switch_null"] = decision(initFields)
		abi["init_null"] = input(qs[me], received, nil)
		abi["out76_null"] = hx(pack(0, 0, make([]any, n-1)))
	}
	if n == 2 {
		result["reject_75"] = fieldsMap{"duplicate": hx(pack(qs[1], qs[1])), "reordered": hx(pack(qs[1], qs[0]))}
		result["reject_76"] = fieldsMap{
			"other_q": input(qs[0], received, grant), "zero_ttl": input(qs[me], received, []int{0, 1000}),
			"short_box": input(qs[me], [][]byte{received[0][:34]}, grant),
		}
		// A valid-size box reflected from the opposite direction authenticates
		// neither field. It cannot invalidate the independently issued grant.
		x := context(0, 1)
		key := rotationKey(rotationDirection(0, 1), e, "rotate-key", x)
		if _, err := rotationGCM(key).Open(nil, nonce[:], sent[me][0], pack("rotate-report", x)); err == nil {
			t.Fatal("accepted reflected rotate box")
		}
		abi["init_reflected"] = input(qs[me], sent[me], grant)
		abi["out76_reflected"] = hx(pack(2680, 0, []any{nil}))
	}
	result["http"], result["abi"] = http, abi
	return result
}
