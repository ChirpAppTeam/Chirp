package testv6

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/sha512"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"encoding/json/jsontext"
	"os"
	"slices"
	"testing"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
)

const vectorDir = "testdata/room-security-v1/"
const reportProfile = "chirp-room-security-v1"

type reportCase struct {
	Name        string   `json:"name"`
	Round       string   `json:"round"`
	Roster      string   `json:"roster_cbor"`
	Target      string   `json:"target_cbor"`
	RH          string   `json:"roster_hash"`
	B           string   `json:"context_hash"`
	Masks       []uint16 `json:"masks"`
	ActiveMasks []uint16 `json:"active_masks"`
	Pairs       int      `json:"pairs"`
	Candidate   []string `json:"candidate_rows_cbor"`
	Active      []string `json:"active_rows_cbor"`
	Inbound     []string `json:"inbound_at_last_cbor"`
}
type badReport struct {
	Reject string `json:"reject"`
	Input  string `json:"input_cbor"`
}
type reportVectors struct {
	S          string       `json:"site_cbor"`
	F          string       `json:"confirmation"`
	E          string       `json:"synthetic_export"`
	Directions string       `json:"synthetic_directions"`
	Cases      []reportCase `json:"cases"`
	Negative   []badReport  `json:"negative"`
}

func pattern(x int, n int) []byte { return bytes.Repeat([]byte{byte(x)}, n) }

// Independent Go reference codec. The inputs are synthetic and public. No
// report key, exporter or unverified plaintext is obtained from the DLL.
func reportPacket(x []any, d, e []byte, seq, rev uint64, mask uint16, echo uint64) []byte {
	key := must(hkdf.Key(sha512.New384, d, e, string(pack("trust-key", x)), 32))
	gcm := must(cipher.NewGCM(must(aes.NewCipher(key))))
	nonce := binary.BigEndian.AppendUint64(make([]byte, 4), seq)
	aad := pack("trust-aad", x, seq)
	plain := binary.BigEndian.AppendUint16(scalar(rev), mask)
	var prefix []byte
	if seq != 0 {
		prefix = scalar(seq)
		plain = binary.BigEndian.AppendUint64(plain, echo)
	}
	return gcm.Seal(prefix, nonce, plain, aad)
}

func reportCorpus() reportVectors {
	hexstr := hex.EncodeToString
	session := pattern(0x42, 32)
	sid := pattern(0x41, 32)
	const origin, room = "https://fixture.test:443", "room_lab"
	s := []any{reportProfile, sid, origin, room, session}
	f, e := pattern(0x44, 48), pattern(0x45, 32)
	v := reportVectors{S: hexstr(pack(s...)), F: hexstr(f), E: hexstr(e),
		Directions: "For zero-based i to j repeat byte (0x45 + 10*i + j) 32 times. Candidate rev=1. Active seq=7 echo=5 with rev=2 only when the mask changes."}
	bad := func(reason string, wire []byte) { v.Negative = append(v.Negative, badReport{reason, hexstr(wire)}) }
	for index, tc := range []struct {
		name  string
		masks []uint16
		pairs int
	}{
		{"ab", []uint16{2, 1, 0}, 1}, {"solo", []uint16{0}, 0}, {"zero", []uint16{0, 0}, 0},
		{"one_way", []uint16{2, 0}, 0}, {"both", []uint16{2, 1}, 1}, {"ab_ac", []uint16{6, 1, 1}, 2},
		{"all_three", []uint16{6, 5, 3}, 3}, {"all_ten", []uint16{1022, 1021, 1019, 1015, 1007, 991, 959, 895, 767, 511}, 45},
	} {
		n := len(tc.masks)
		round := pattern(0x43+index, 32)
		roster := make([][][]byte, n)
		voice := make([][][]byte, n)
		for i := range n {
			a, d, h := pattern(i+1, 32), pattern(0x21+i, 32), pattern(0x31+i, 48)
			roster[i] = [][]byte{a, pattern(0x11+i, 32), d, h}
			voice[i] = [][]byte{a, d, h}
		}
		kind := "add"
		if n == 1 {
			kind = "first"
		}
		target := []any{kind, nil, n + 1}
		j := identity.Hash(pack("chirp-voice-tree-v1", sid, origin, room, session, round, voice))
		rh := identity.Hash(pack("roster", s, n+1, roster))
		binding := identity.Hash(pack("round", s, round, target, roster, j))
		c := reportCase{Name: tc.name, Round: hexstr(round), Roster: hexstr(must(enc.Marshal(roster))), Target: hexstr(pack(target...)),
			RH: hexstr(rh), B: hexstr(binding), Masks: tc.masks, ActiveMasks: tc.masks, Pairs: tc.pairs}
		switch tc.name {
		case "ab":
			c.ActiveMasks = []uint16{6, 1, 1}
		case "ab_ac":
			c.ActiveMasks = []uint16{6, 5, 3}
		}
		for _, phase := range []string{"candidate", "active"} {
			last := make([][]byte, 0, n-1)
			for i, src := range roster {
				row := make([][]byte, 0, n-1)
				for k, to := range roster {
					if i == k {
						continue
					}
					x := []any{s, binding, f, round, phase, src[0], to[0]}
					d := pattern(0x45+10*i+k, 32)
					var box []byte
					if phase == "active" {
						rev := uint64(1)
						if c.ActiveMasks[i] != tc.masks[i] {
							rev++
						}
						box = reportPacket(x, d, e, 7, rev, c.ActiveMasks[i], 5)
					} else {
						box = reportPacket(x, d, e, 0, 1, tc.masks[i], 0)
					}
					row = append(row, box)
					if k == n-1 {
						last = append(last, box)
					}
					if index == 0 && i == 0 && k == 1 {
						if phase == "candidate" {
							broken := bytes.Clone(box)
							broken[0] ^= 1
							bad("ciphertext", pack(broken))
							broken = bytes.Clone(box)
							broken[len(broken)-1] ^= 1
							bad("tag", pack(broken))
						} else {
							for j, a := range []struct {
								why  string
								rev  uint64
								mask uint16
							}{
								{"zero_revision", 0, 2}, {"self_bit", 1, 1}, {"outside", 2, 8},
							} {
								bad(a.why, pack(reportPacket(x, d, e, uint64(8+j), a.rev, a.mask, 5)))
							}
							bad("zero_seq", pack(append(make([]byte, 8), box[8:]...)))
						}
					}
				}
				wire := hexstr(must(enc.Marshal(row)))
				if phase == "candidate" {
					c.Candidate = append(c.Candidate, wire)
				} else {
					c.Active = append(c.Active, wire)
				}
			}
			c.Inbound = append(c.Inbound, hexstr(must(enc.Marshal(last))))
		}
		if index == 0 {
			reversed := slices.Clone(roster)
			slices.Reverse(reversed)
			bad("unordered", must(enc.Marshal(reversed)))
			bad("short_target", pack(kind, nil))
			bad("long_target", pack(kind, nil, n+1, 42))
			bad("unknown_kind", pack("other", nil, n+1))
			bad("add_base", pack(kind, round, n+1))
			bad("zero_target_revision", pack(kind, nil, 0))
			bad("missing", pack([]byte{}))
			bad("missing_candidate_slot", pack(nil, nil))
		}
		v.Cases = append(v.Cases, c)
	}
	return v
}

func TestReportSoloEnvelopes(t *testing.T) {
	// Both arrays must still be present when their size is zero.
	empty := make([][]byte, 0)
	ready := group.ReportRequest{Request: group.Request{Room: "friends", Entry: "a", Round: "r", Hash: pattern(1, 48)}, TrustBoxes: empty}
	equal(t, must(enc.Marshal(ready)), must(enc.Marshal(fieldsMap{"room": "friends", "entry_id": "a", "round": "r", "hash": pattern(1, 48), "trust_boxes": empty})))
	lease := group.ReportRequest{Request: group.Request{Room: "friends", Entry: "a", Round: "r", Session: pattern(2, 32), AudioBoxes: &empty}, TrustBoxes: empty}
	equal(t, must(enc.Marshal(lease)), must(enc.Marshal(fieldsMap{"room": "friends", "entry_id": "a", "round": "r", "session": pattern(2, 32), "audio_boxes": empty, "trust_boxes": empty})))
	equal(t, must(enc.Marshal(group.Readies{Data: []byte{}, TrustBoxes: empty})), must(enc.Marshal(fieldsMap{"data": []byte{}, "trust_boxes": empty})))
}

// Compare the full objects before any typed decoding can hide extra fields.
// Ignore formatting and key order, but reject duplicates at every depth.
func checkReportJSON(t *testing.T, file string, computed any) {
	t.Helper()
	frozen := jsontext.Value(must(os.ReadFile(vectorDir + file)))
	got := jsontext.Value(must(json.Marshal(computed)))
	check(t, frozen.Format(jsontext.ReorderRawObjects(true)))
	check(t, got.Format(jsontext.ReorderRawObjects(true)))
	if !bytes.Equal(frozen, got) {
		t.Fatalf("%s differs from the independent encoding", file)
	}
}

func TestReportVectors(t *testing.T) {
	v := reportCorpus()
	checkReportJSON(t, "reports.json", v)
	example := v.Cases[0]
	hexstr := hex.EncodeToString
	ab := func(phase string, seq uint64, plain, row string) map[string]string {
		var boxes [][]byte
		unpackInto(t, must(hex.DecodeString(row)), &boxes)
		x := []any{cbor.RawMessage(must(hex.DecodeString(v.S))), must(hex.DecodeString(example.B)),
			pattern(0x44, 48), pattern(0x43, 32), phase, pattern(1, 32), pattern(2, 32)}
		return map[string]string{
			"aad_sha384": hexstr(identity.Hash(pack("trust-aad", x, seq))),
			"box":        hexstr(boxes[0]), "nonce": hexstr(binary.BigEndian.AppendUint64(make([]byte, 4), seq)), "plain": plain,
		}
	}
	checkReportJSON(t, "three.json", map[string]any{
		"profile_cbor": hexstr(must(enc.Marshal(fieldsMap{"profile": reportProfile}))),
		"input_cbor":   map[string]string{"site": v.S, "roster": example.Roster, "add": example.Target},
		"roster_hash":  example.RH, "add_context_hash": example.B,
		"candidate_ab": ab("candidate", 0, "00000000000000010002", example.Candidate[0]),
		"active_ab":    ab("active", 7, "000000000000000200060000000000000005", example.Active[0]),
		"progress":     []any{[]any{[]int{2, 1, 0}, 1}, []any{[]int{6, 1, 1}, 2}, []any{[]int{6, 5, 3}, 3}},
	})
	for _, tc := range v.Cases {
		t.Run(tc.Name, func(t *testing.T) {
			n := len(tc.Masks)
			var roster [][4][]byte
			unpackInto(t, must(hex.DecodeString(tc.Roster)), &roster)
			if len(roster) != n {
				t.Fatal("count")
			}
			count := 0
			for i, mask := range tc.Masks {
				if mask>>n != 0 || mask&(1<<i) != 0 || (i > 0 && bytes.Compare(roster[i-1][0], roster[i][0]) >= 0) {
					t.Fatal("order or mask")
				}
				for j := 0; j < i; j++ {
					if mask&(1<<j) != 0 && tc.Masks[j]&(1<<i) != 0 {
						count++
					}
				}
			}
			if count != tc.Pairs {
				t.Fatal("pair count")
			}
			for p, rows := range [][]string{tc.Candidate, tc.Active} {
				var inbound [][]byte
				unpackInto(t, must(hex.DecodeString(tc.Inbound[p])), &inbound)
				if inbound == nil || len(inbound) != n-1 || len(rows) != n {
					t.Fatal("transpose")
				}
				for i, wire := range rows {
					var row [][]byte
					unpackInto(t, must(hex.DecodeString(wire)), &row)
					if row == nil || len(row) != n-1 {
						t.Fatal("outbound")
					}
					for _, box := range row {
						if len(box) != 26+16*p {
							t.Fatal("length")
						}
					}
					if i < n-1 {
						equal(t, inbound[i], row[n-2])
					}
				}
			}
		})
	}
}
