//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"math"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func trustID(n int) []byte {
	b := make([]byte, 32)
	binary.BigEndian.PutUint64(b[24:], uint64(n))
	return b
}
func trustSample() (site, *device) {
	return site{SID: id(), Pin: digest(id()), Origin: "https://example.org", Authority: "example.org:443"}, &device{Account: id(), ID: id(), Sync: id()}
}
func TestTrustCapacity(t *testing.T) {
	for _, tc := range []struct {
		name                         string
		devices, label, full, hashed int
	}{
		{"single", 1, 0, 96, 1506}, {"single labeled", 1, 64, 93, 1065},
		{"double", 2, 0, 93, 1004}, {"double labeled", 2, 64, 90, 770},
	} {
		t.Run(tc.name, func(t *testing.T) {
			for _, rootLen := range []int{2592, 48} {
				fit := tc.full
				if rootLen == 48 {
					fit = tc.hashed
				}
				w := trustWire{Profile: httpapi.ApplicationProfile}
				for i := 1; i <= fit+1; i++ {
					a := trustAccount{Account: trustID(i), RootHash: make([]byte, rootLen)}
					for j := range tc.devices {
						d := trustDevice{ID: trustID(i*2 + j), Hash: digest(trustID(i)), State: seenDevice}
						if tc.label > 0 {
							label := strings.Repeat("x", tc.label)
							a.Label = &label
							d.State = verifiedDevice
							d.Platform = "windows"
						}
						a.Devices = append(a.Devices, d)
					}
					w.Accounts = append(w.Accounts, a)
				}
				over, err := httprequest.Encode(w)
				check(t, err)
				w.Accounts = w.Accounts[:fit]
				plain, err := httprequest.Encode(w)
				check(t, err)
				if !bytes.Equal(plain, pack(w)) || len(plain) > trustLimit || len(over) <= trustLimit {
					t.Fatal("CBOR capacity drift")
				}
				s, d := trustSample()
				row, err := sealTrust(s, d, math.MaxInt64-1, plain)
				check(t, err)
				if rootLen == 48 {
					b, err := decodeTrust(d, plain, 1)
					check(t, err)
					again, err := encodeTrust(d.Account, b.devices)
					check(t, err)
					if !bytes.Equal(plain, again) {
						t.Fatal("production encoding drift")
					}
				}
				t.Logf("root=%d accounts=%d plain=%d next=%d sealed=%d request=%d", rootLen, fit, len(plain), len(over), len(row.Sealed), len(pack(row)))
			}
		})
	}
}

// Fill with synthetic records. Adjust valid labels to reach an exact encoded
// size, including CBOR length header transitions. No raw padding bytes.
func sizedTrust(t *testing.T, d *device, size int, extra ...trustRecord) map[string]trustRecord {
	t.Helper()
	m := make(map[string]trustRecord)
	for _, r := range extra {
		m[hx(r.ID)] = r
	}
	raw, err := encodeTrust(d.Account, m)
	check(t, err)
	n := (size - len(raw) - 2) / 174
	for i := 1; i <= n; i++ {
		k := trustID(i)
		m[hx(k)] = trustRecord{Account: k, ID: k, RootHash: digest(k), Hash: digest(k), State: seenDevice}
	}
	raw, err = encodeTrust(d.Account, m)
	check(t, err)
	left := size - len(raw)
	for i := 1; left > 0; i++ {
		width := min(65, left)
		if width == 24 {
			width--
		}
		left -= width
		if width >= 25 {
			width--
		}
		k := hx(trustID(i))
		r := m[k]
		r.State, r.Label = verifiedDevice, strings.Repeat("a", width)
		m[k] = r
	}
	raw, err = encodeTrust(d.Account, m)
	check(t, err)
	if len(raw) != size {
		t.Fatalf("sized store %d want %d", len(raw), size)
	}
	return m
}
func TestTrustBudget(t *testing.T) {
	s, d := trustSample()
	const limit = 262080
	for _, size := range []int{limit, limit + 1} {
		plain, err := encodeTrust(d.Account, sizedTrust(t, d, size))
		check(t, err)
		row, err := sealTrust(s, d, math.MaxInt64-1, plain)
		if size > limit {
			if !errors.Is(err, trustFull) {
				t.Fatal("over budget", err)
			}
			continue
		}
		check(t, err)
		request, err := httprequest.Encode(row)
		check(t, err)
		if len(row.Sealed) != limit+28 || len(request) != limit+58 || len(request) > 262144 {
			t.Fatal("incorrect wire accounting")
		}
		row.Version++
		_, err = openTrust(s, d, row, nil)
		check(t, err)
		if _, err = sealTrust(s, d, math.MaxInt64, plain); err != trustFull {
			t.Fatal("version wrapped")
		}
		t.Logf("plain=%d sealed=%d request=%d", size, len(row.Sealed), len(request))
	}
}

func TestTrustCanonical(t *testing.T) {
	_, d := trustSample()
	a, b, c := trustID(1), trustID(2), trustID(3)
	root, h := digest(a), digest(b)
	dev := func(id []byte, state int, platform string) any { return []any{id, h, state, platform} }
	x, y := dev(a, 1, ""), dev(b, 2, "ios")
	row := func(a []byte, label any, devs ...any) any { return []any{a, root, label, devs} }
	good := row(a, "私", x, y)
	wire := func(rows ...any) []byte { return array(httpapi.ApplicationProfile, rows) }
	plain := wire(good, row(b, nil, dev(c, 1, "")))
	book, err := decodeTrust(d, plain, 12)
	check(t, err)
	again, err := encodeTrust(d.Account, book.devices)
	check(t, err)
	if !bytes.Equal(again, plain) {
		t.Fatal("ordered rows or CBOR null changed")
	}
	for _, tc := range []struct {
		name string
		data []byte
	}{
		{"wrong format", array("other", []any{good})}, {"null table", wire()}, {"legacy", pack([]friend{})},
		{"bad root", wire([]any{a, make([]byte, 2592), nil, []any{x}})}, {"wrong account size", wire(row(root, nil, x))},
		{"own account", wire(row(d.Account, nil, x))}, {"own device", wire(row(a, nil, dev(d.ID, 1, "")))},
		{"empty group", wire([]any{a, root, nil, []any{}})}, {"duplicate account", wire(row(a, nil, x), row(a, "私", y))},
		{"account order", wire(row(b, nil, x), row(a, "私", y))}, {"device order", wire(row(a, "私", y, x))},
		{"duplicate id", wire(row(a, nil, x, x))}, {"cross account", wire(row(a, nil, x), row(b, nil, x))},
		{"short id", wire(row(a, nil, dev(a[:31], 1, "")))}, {"wrong fingerprint", wire(row(a, nil, []any{a, b, 1, ""}))},
		{"unknown", wire(row(a, nil, dev(a, 5, "")))}, {"unverified label", wire(row(a, "", x))},
		{"unverified platform", wire(row(a, nil, dev(a, 1, "ios")))}, {"state 3", wire(row(a, nil, dev(a, 3, "")))},
		{"state 4", wire(row(a, nil, dev(a, 4, "")))}, {"null verified", wire(row(a, nil, y))},
		{"bad label", wire(row(a, "\u202e", y))}, {"long label", wire(row(a, strings.Repeat("字", 81), y))},
		{"trailing", append(bytes.Clone(plain), 0)}, {"nonminimal", append([]byte{0x98, 2}, plain[1:]...)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := decodeTrust(d, tc.data, 1); err == nil {
				t.Fatal("accepted invalid trust record")
			}
		})
	}
}

func TestTrustIsolationAndFloors(t *testing.T) {
	s, d := trustSample()
	v, err := loadVault(t.TempDir(), testProtection)
	check(t, err)
	check(t, v.remember(s, 1))
	plain := array(httpapi.ApplicationProfile, []any{})
	seal := func(n int64) store.Sync {
		r, err := sealTrust(s, d, n-1, plain)
		check(t, err)
		r.Version++
		return r
	}
	row := seal(2)
	aad := array("chirp-room-security-v1", "trust-store", s.SID, s.Origin, s.Pin, d.Account, 2)
	raw, err := cryptBox(d.Sync, row.Sealed, aad, false)
	check(t, err)
	if !bytes.Equal(raw, plain) {
		t.Fatal("wrong authenticated plaintext")
	}
	_, err = v.acceptSync(s, d, row)
	check(t, err)
	v, err = loadVault(filepath.Dir(v.path), testProtection)
	check(t, err)
	for _, other := range []store.Sync{{}, seal(1), seal(2), {Version: 3, Sealed: row.Sealed}, {Version: 3, Sealed: id()}} {
		if _, err = v.acceptSync(s, d, other); err == nil {
			t.Fatal("accepted rollback, fork or corrupt update")
		}
	}
	for _, mutate := range []func(*site, *device){
		func(s *site, _ *device) { s.SID = id() }, func(s *site, _ *device) { s.Pin = digest(id()) },
		func(s *site, _ *device) { s.Origin += ":443" }, func(_ *site, d *device) { d.Account = id() },
		func(_ *site, d *device) { d.Sync = id() },
	} {
		other, owner := s, *d
		mutate(&other, &owner)
		if _, err = v.acceptSync(other, &owner, row); err == nil {
			t.Fatal("scope substitution")
		}
	}
	_, err = v.acceptSync(s, d, row)
	check(t, err)
	v.protect = func([]byte, bool) ([]byte, error) { return nil, storeError }
	if _, err = v.acceptSync(s, d, seal(3)); err != storeError {
		t.Fatal("disk error", err)
	}
	if got := v.snapshot().Accounts[s.slot(d.Account)]; got.Version != 2 || !bytes.Equal(got.SyncDigest, digest(row.Sealed)) {
		t.Fatal("bad data changed floor")
	}
}

func TestTrustRequestBoundary(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Maple", nil)
	// The server treats the sealed bytes as opaque. Exercise HTTP framing
	// independently of the stricter local encryption budget.
	for _, size := range []int{262145, 262144} {
		row := store.Sync{Version: 0, Sealed: make([]byte, 1<<16)}
		row.Sealed = make([]byte, size-(len(pack(row))-len(row.Sealed)))
		if len(pack(row)) != size {
			t.Fatal("wrong request length")
		}
		var receipt store.Sync
		err := a.t.post(t.Context(), "/sync/put", row, &receipt)
		if size > trustRequestLimit {
			if !status(err, 400) {
				t.Fatal("oversized request", err)
			}
			continue
		}
		check(t, err)
		if receipt.Version != 1 || !bytes.Equal(row.Sealed, receipt.Sealed) {
			t.Fatal("request truncated or over-limit write committed")
		}
	}
}

func TestTrustVector(t *testing.T) {
	raw, err := os.ReadFile("../../../internal/testv6/testdata/room-security-v1/trust-store.json")
	check(t, err)
	var v struct {
		Origin   string
		SID      string `json:"sid_hex"`
		Pin      string `json:"pin_hex"`
		Owner    string `json:"owner_hex"`
		Sync     string `json:"sync_key_hex"`
		Version  int64  `json:"target_version"`
		Plain    string `json:"plain_hex"`
		AAD      string `json:"aad_hex"`
		Sealed   string `json:"sealed_hex"`
		Digest   string `json:"digest_hex"`
		Put      string `json:"put_hex"`
		Negative []struct {
			Reason string
			Plain  string `json:"plain_hex"`
		}
	}
	check(t, json.Unmarshal(raw, &v))
	s := site{Origin: v.Origin, SID: key(v.SID), Pin: unhex(v.Pin, 48)}
	d := &device{Account: key(v.Owner), Sync: key(v.Sync), ID: trustID(99)}
	rows := make(map[string]trustRecord)
	for i := range 4 {
		a, x := byte(0x12+i/2), byte(0x21+i)
		p := friend{Account: directoryBytes(a), Root: bytes.Repeat([]byte{a + 0x40}, 2592), ID: directoryBytes(x), Hash: digest(bytes.Repeat([]byte{x + 0x10}, 193))}
		r := pinOf(p, seenDevice)
		if i == 1 {
			r.State, r.Label, r.Platform = verifiedDevice, "小林", "windows"
		}
		rows[hx(r.ID)] = r
	}
	plain, err := encodeTrust(d.Account, rows)
	check(t, err)
	if len(plain) != 560 || hx(plain) != v.Plain || hx(trustAAD(s, d.Account, v.Version)) != v.AAD {
		t.Fatal("plain or AAD drift")
	}
	sealed, err := hex.DecodeString(v.Sealed)
	check(t, err)
	row := store.Sync{Version: v.Version - 1, Sealed: sealed}
	if v.Version != 8 || hx(pack(row)) != v.Put || hx(digest(sealed)) != v.Digest {
		t.Fatal("ciphertext or request drift")
	}
	row.Version++
	b, err := openTrust(s, d, row, nil)
	check(t, err)
	if len(b.devices) != 4 || len(v.Negative) != 9 {
		t.Fatal("incomplete vector")
	}
	for _, negative := range v.Negative {
		t.Run(negative.Reason, func(t *testing.T) {
			data, err := hex.DecodeString(negative.Plain)
			check(t, err)
			if _, err = decodeTrust(d, data, 8); err != invalid {
				t.Fatal("invalid vector accepted")
			}
		})
	}
}
