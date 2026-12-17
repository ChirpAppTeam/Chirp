//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"maps"
	"os"
	"slices"
	"testing"
	"testing/iotest"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
)

func directoryBytes(value byte) []byte { return bytes.Repeat([]byte{value}, 32) }

func directorySample() (*device, obj, obj, obj) {
	own := &device{Account: directoryBytes(0xa1), Root: bytes.Repeat([]byte{0x72}, 2592), ID: directoryBytes(33)}
	var ids [][]byte
	for i := 1; i <= 33; i++ {
		ids = append(ids, directoryBytes(byte(i)))
	}
	snapshot := directoryBytes(0x5a)
	a := obj{"kind": "account", "snapshot": snapshot, "index": 0, "account": own.Account, "root": own.Root, "offset": 0, "devices": ids[:32:32]}
	b := maps.Clone(a)
	b["index"], b["offset"], b["devices"] = 1, 32, ids[32:]
	end := obj{"kind": "end", "snapshot": snapshot, "index": 2, "accounts": 1, "devices": 33}
	return own, a, b, end
}

func TestDirectoryVector(t *testing.T) {
	own, a, b, end := directorySample()
	data, err := os.ReadFile("../../../internal/testv6/testdata/room-security-v1/directory.json")
	check(t, err)
	var v struct {
		Items    []string          `json:"items_hex"`
		Sizes    []int             `json:"item_bytes"`
		Total    int               `json:"total_bytes"`
		Negative map[string]string `json:"negative"`
	}
	check(t, json.Unmarshal(data, &v))
	if len(v.Items) != 3 || !slices.Equal(v.Sizes, []int{3812, 2758, 80}) || v.Total != 6650 {
		t.Fatal("wrong directory fixture")
	}
	var wire []byte
	for i, item := range []obj{a, b, end} {
		raw, err := hex.DecodeString(v.Items[i])
		check(t, err)
		var dst any = new(httpapi.DirectoryPart)
		if i == 2 {
			dst = new(httpapi.DirectoryEnd)
		}
		check(t, httprequest.Decode(raw, dst))
		if !bytes.Equal(raw, pack(item)) || len(raw) != v.Sizes[i] {
			t.Fatalf("item %d drift", i)
		}
		wire = append(wire, raw...)
	}
	for name, r := range map[string]io.Reader{
		"bytewise":               iotest.OneByteReader(bytes.NewReader(wire)),
		"last read includes EOF": iotest.DataErrReader(bytes.NewReader(wire)),
	} {
		t.Run(name, func(t *testing.T) {
			rows, err := readDirectory(t.Context(), r, own)
			check(t, err)
			if len(rows) != 1 || !bytes.Equal(rows[0].Root, own.Root) || !bytes.Equal(rows[0].Account, own.Account) ||
				len(rows[0].Devices) != 33 {
				t.Fatal("lost account or incorrect grouping")
			}
			for i, id := range rows[0].Devices {
				if !bytes.Equal(id, directoryBytes(byte(i+1))) {
					t.Fatal("device order changed")
				}
			}
		})
	}
	bad := map[string][]byte{
		"append_00":    append(bytes.Clone(wire), 0),
		"drop_end":     wire[:v.Total-80],
		"truncate_end": wire[:v.Total-1],
		"swap_parts":   bytes.Join([][]byte{pack(b), pack(a), pack(end)}, nil),
	}
	a["devices"] = append(a["devices"].([][]byte), own.ID)
	bad["part_33_devices"] = pack(a)
	for name, raw := range bad {
		t.Run(name, func(t *testing.T) {
			rows, err := readDirectory(t.Context(), bytes.NewReader(raw), own)
			if rows != nil || err == nil || errorCode(err) != v.Negative[name] {
				t.Fatal("wrong vector rejection", err)
			}
		})
	}
}

func TestDirectoryMalformed(t *testing.T) {
	own, a, b, end := directorySample()
	// Put the login on the first part, so other failures cannot be masked
	// by an unrelated missing-login error.
	own.ID = directoryBytes(1)
	set := func(src obj, k string, value any) obj {
		out := maps.Clone(src)
		if value == nil {
			delete(out, k)
		} else {
			out[k] = value
		}
		return out
	}
	seq := func(v ...any) []byte {
		var raw []byte
		for _, p := range v {
			raw = append(raw, pack(p)...)
		}
		return raw
	}
	other := set(set(set(b, "account", directoryBytes(0xb1)), "root", bytes.Repeat([]byte{7}, 2592)), "offset", 0)
	two := set(end, "accounts", 2)
	one := set(set(end, "index", 1), "devices", 32)
	small := a["devices"].([][]byte)[:1]
	for _, tc := range []struct {
		name string
		raw  []byte
		want failure
	}{
		{"empty", nil, directoryInvalid},
		{"no accounts", seq(set(set(set(end, "index", 0), "accounts", 0), "devices", 0)), directoryInvalid},
		{"legacy array", pack([]obj{{"account": own.Account, "root": own.Root, "devices": small}}), directoryInvalid},
		{"oversized wrapper", pack([]obj{a, b}), directoryLimit},
		{"missing item", seq(a, end), directoryInvalid},
		{"missing first index", seq(set(a, "index", nil), one), directoryInvalid},
		{"missing first offset", seq(set(a, "offset", nil), one), directoryInvalid},
		{"unknown field", seq(set(a, "extra", 1), one), directoryInvalid},
		{"invalid kind", seq(set(a, "kind", "accounts"), one), directoryInvalid},
		{"negative index", seq(set(a, "index", -1), one), directoryInvalid},
		{"wrong type", seq(set(a, "offset", "0"), one), directoryInvalid},
		{"noncanonical", append([]byte{0xb8, 7}, seq(a, one)[1:]...), directoryInvalid},
		{"tag", append([]byte{0xc1}, seq(a, one)...), directoryInvalid},
		{"duplicate index", seq(a, set(b, "index", 0), end), directoryInvalid},
		{"different snapshot", seq(a, set(b, "snapshot", id()), end), directoryInvalid},
		{"short snapshot", seq(set(a, "snapshot", []byte{1}), one), directoryInvalid},
		{"short account", seq(set(a, "account", own.Account[1:]), one), directoryInvalid},
		{"digest as root", seq(set(a, "root", digest(own.Root)), one), directoryInvalid},
		{"short device", seq(a, set(b, "devices", [][]byte{{1}}), end), directoryInvalid},
		{"missing self", seq(set(a, "devices", [][]byte{directoryBytes(2)}), set(one, "devices", 1)), directoryInvalid},
		{"empty devices", seq(a, set(b, "devices", [][]byte{}), set(end, "devices", 32)), directoryInvalid},
		{"wrong continuation root", seq(a, set(b, "root", other["root"]), end), directoryInvalid},
		{"wrong offset", seq(a, set(b, "offset", 31), end), directoryInvalid},
		{"split early", seq(set(a, "devices", small), set(b, "offset", 1), set(end, "devices", 2)), directoryInvalid},
		{"unsorted accounts", seq(a, set(other, "account", directoryBytes(0x91)), two), directoryInvalid},
		{"duplicate device", seq(a, set(b, "devices", small), end), directoryInvalid},
		{"cross-account duplicate", seq(a, set(other, "devices", small), two), directoryInvalid},
		{"unsorted devices", seq(set(a, "devices", [][]byte{directoryBytes(2), own.ID}), set(one, "devices", 2)), directoryInvalid},
		{"unsorted across parts", seq(a, set(b, "devices", [][]byte{directoryBytes(0)}), end), directoryInvalid},
		{"end snapshot", seq(a, b, set(end, "snapshot", id())), directoryInvalid},
		{"end index", seq(a, b, set(end, "index", 3)), directoryInvalid},
		{"end kind", seq(a, b, set(end, "kind", "done")), directoryInvalid},
		{"end accounts", seq(a, b, two), directoryInvalid},
		{"end devices", seq(a, b, set(end, "devices", 32)), directoryInvalid},
		{"end twice", seq(a, b, end, end), directoryInvalid},
		{"truncated header", append(seq(a), 0x5a, 0), directoryInvalid},
		{"trailing header", append(seq(a, b, end), 0x5a), directoryInvalid},
		{"partial huge item", append([]byte{0x5a, 0x7f, 0xff, 0xff, 0xff}, make([]byte, 4091)...), directoryLimit},
		{"large item", pack(make([]byte, 4096)), directoryLimit},
		{"too many parts", seq(a, b, set(end, "index", 2305)), directoryLimit},
		{"too many accounts", seq(a, b, set(end, "accounts", 2049)), directoryLimit},
		{"too many devices", seq(a, b, set(end, "devices", 8193)), directoryLimit},
	} {
		t.Run(tc.name, func(t *testing.T) {
			rows, err := readDirectory(t.Context(), bytes.NewReader(tc.raw), own)
			if rows != nil || err != tc.want {
				t.Fatalf("got %d rows and %v, want %v", len(rows), err, tc.want)
			}
		})
	}
	// Receiving end and then a transport error must not simulate EOF.
	reset := errors.New("stream reset")
	rows, err := readDirectory(t.Context(), io.MultiReader(bytes.NewReader(seq(a, b, end)), iotest.ErrReader(reset)), own)
	if err != reset || rows != nil {
		t.Fatal("accepted reset after end", err)
	}
}

func TestDirectoryCountLimits(t *testing.T) {
	idFor := func(n int) []byte { b := make([]byte, 32); binary.BigEndian.PutUint64(b[24:], uint64(n)); return b }
	for _, tc := range []struct {
		name              string
		accounts, devices int
	}{
		{"at both limits", 2048, 4}, {"accounts", 2049, 1}, {"devices", 1, 8193},
	} {
		t.Run(tc.name, func(t *testing.T) {
			own, a, _, _ := directorySample()
			own.Account, own.ID = idFor(0), idFor(0)
			var buf bytes.Buffer
			index := 0
			for i := range tc.accounts {
				a["account"] = idFor(i)
				for offset := 0; offset < tc.devices; offset += 32 {
					var ids [][]byte
					for j := offset; j < min(tc.devices, offset+32); j++ {
						ids = append(ids, idFor(i*tc.devices+j))
					}
					a["index"], a["offset"], a["devices"] = index, offset, ids
					buf.Write(pack(a))
					index++
				}
			}
			buf.Write(pack(obj{"kind": "end", "snapshot": a["snapshot"], "index": index, "accounts": tc.accounts, "devices": tc.accounts * tc.devices}))
			got, err := readDirectory(t.Context(), &buf, own)
			if tc.accounts == 2048 && tc.devices == 4 {
				check(t, err)
				if len(got) != 2048 || len(got[2047].Devices) != 4 {
					t.Fatal("truncated at a valid limit")
				}
			} else if got != nil || err != directoryLimit {
				t.Fatal("count limit", err)
			}
		})
	}
}
