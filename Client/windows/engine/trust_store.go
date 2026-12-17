//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"cmp"
	"maps"
	"math"
	"slices"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

const (
	trustRequestLimit         = 256 << 10
	trustLimit                = trustRequestLimit - 64
	trustFull         failure = "TRUST_STORE_FULL"
	trustChanged      failure = "TRUST_CHANGED"
)

type trustState uint8

const (
	seenDevice trustState = 1 + iota
	verifiedDevice
)

func (s trustState) valid() bool { return s == seenDevice || s == verifiedDevice }

// Only these arrays go on the wire. A nil label is CBOR null, never "".
type trustWire struct {
	_        struct{} `cbor:",toarray"`
	Profile  string
	Accounts []trustAccount
}
type trustAccount struct {
	_                 struct{} `cbor:",toarray"`
	Account, RootHash []byte
	Label             *string
	Devices           []trustDevice
}
type trustDevice struct {
	_        struct{} `cbor:",toarray"`
	ID, Hash []byte
	State    trustState
	Platform string
}

// Indexed by device across the whole site, not just within one account.
// Only verified devices project the shared account label into this index.
type trustRecord struct {
	Account, RootHash, ID, Hash []byte
	State                       trustState
	Label, Platform             string
}

func (r trustRecord) matches(p friend) bool {
	return len(p.Root) == 2592 && bytes.Equal(r.RootHash, digest(p.Root)) &&
		bytes.Equal(r.Account, p.Account) && bytes.Equal(r.ID, p.ID) && bytes.Equal(r.Hash, p.Hash)
}
func (r trustRecord) valid(owner []byte) bool {
	return len(r.Account) == 32 && !bytes.Equal(owner, r.Account) && len(r.RootHash) == 48 &&
		len(r.ID) == 32 && len(r.Hash) == 48 && r.State.valid() &&
		(r.State == verifiedDevice && validLabel(r.Label) || r.State == seenDevice && r.Label == "" && r.Platform == "")
}
func pinOf(p friend, state trustState) trustRecord {
	return trustRecord{Account: p.Account, RootHash: digest(p.Root), ID: p.ID, Hash: p.Hash, State: state}
}

type trustBook struct {
	devices map[string]trustRecord
	roots   map[string][]byte
	version int64
	used    int
}

func (b trustBook) check(account, root, device, hash []byte) error {
	if len(account) != 32 || len(root) != 2592 || len(device) != 32 {
		return invalid
	}
	if h := b.roots[hx(account)]; h != nil && !bytes.Equal(h, digest(root)) {
		return changed
	}
	if r, ok := b.devices[hx(device)]; ok && (!bytes.Equal(r.Account, account) || hash != nil && !bytes.Equal(r.Hash, hash)) {
		return changed
	}
	return nil
}
func (b trustBook) compatible(r trustRecord) bool {
	if h := b.roots[hx(r.Account)]; h != nil && !bytes.Equal(h, r.RootHash) {
		return false
	}
	old, ok := b.devices[hx(r.ID)]
	return !ok || bytes.Equal(old.Account, r.Account) && bytes.Equal(old.Hash, r.Hash)
}
func orderedRecords(records map[string]trustRecord) []trustRecord {
	return slices.SortedFunc(maps.Values(records), func(a, b trustRecord) int {
		return cmp.Or(bytes.Compare(a.Account, b.Account), bytes.Compare(a.ID, b.ID))
	})
}
func encodeTrust(owner []byte, records map[string]trustRecord) ([]byte, error) {
	w := trustWire{Profile: httpapi.ApplicationProfile, Accounts: []trustAccount{}}
	var account *trustAccount
	for key, r := range records {
		if !r.valid(owner) || hx(r.ID) != key {
			return nil, invalid
		}
	}
	for _, r := range orderedRecords(records) {
		if account == nil || !bytes.Equal(account.Account, r.Account) {
			w.Accounts = append(w.Accounts, trustAccount{Account: r.Account, RootHash: r.RootHash})
			account = &w.Accounts[len(w.Accounts)-1]
		}
		if !bytes.Equal(account.RootHash, r.RootHash) {
			return nil, changed
		}
		dev := trustDevice{ID: r.ID, Hash: r.Hash, State: r.State}
		if r.State == verifiedDevice {
			if account.Label != nil && *account.Label != r.Label {
				return nil, invalid
			}
			account.Label = &r.Label
			dev.Platform = group.DevicePlatform(r.Platform)
		}
		account.Devices = append(account.Devices, dev)
	}
	return pack(w), nil
}
func decodeTrust(d *device, plain []byte, version int64) (trustBook, error) {
	var w trustWire
	if len(plain) > trustLimit || unpack(plain, &w) != nil || w.Profile != httpapi.ApplicationProfile || w.Accounts == nil {
		return trustBook{}, invalid
	}
	b := trustBook{devices: make(map[string]trustRecord), roots: make(map[string][]byte), version: version, used: len(plain)}
	var lastAccount []byte
	for _, a := range w.Accounts {
		if bytes.Compare(a.Account, lastAccount) <= 0 || len(a.Devices) == 0 {
			return trustBook{}, invalid
		}
		lastAccount = a.Account
		b.roots[hx(a.Account)] = a.RootHash
		var lastDevice []byte
		hasVerified := false
		for _, dev := range a.Devices {
			r := trustRecord{
				Account: a.Account, RootHash: a.RootHash, ID: dev.ID, Hash: dev.Hash,
				State: dev.State, Platform: group.DevicePlatform(dev.Platform),
			}
			if dev.State == verifiedDevice && a.Label != nil {
				hasVerified = true
				r.Label = *a.Label
			}
			k := hx(r.ID)
			_, duplicate := b.devices[k]
			badID := duplicate || bytes.Compare(r.ID, lastDevice) <= 0 || bytes.Equal(r.ID, d.ID)
			if badID || !r.valid(d.Account) {
				return trustBook{}, invalid
			}
			b.devices[k] = r
			lastDevice = r.ID
		}
		if !hasVerified && a.Label != nil {
			return trustBook{}, invalid
		}
	}
	return b, nil
}

func trustAAD(s site, owner []byte, version int64) []byte {
	return array(httpapi.ApplicationProfile, "trust-store", s.SID, s.Origin, s.Pin, owner, version)
}
func sealTrust(s site, d *device, version int64, plain []byte) (store.Sync, error) {
	if version < 0 || version == math.MaxInt64 {
		return store.Sync{}, trustFull
	}
	if len(plain) > trustLimit {
		return store.Sync{}, trustFull
	}
	sealed, err := cryptBox(d.Sync, plain, trustAAD(s, d.Account, version+1), true)
	if err != nil {
		return store.Sync{}, err
	}
	row := store.Sync{Version: version, Sealed: sealed}
	if len(sealed) > trustRequestLimit || len(pack(row)) > trustRequestLimit {
		return store.Sync{}, trustFull
	}
	return row, nil
}
func openTrust(s site, d *device, row store.Sync, previous *account) (trustBook, error) {
	if row.Version < 0 || previous != nil && (row.Version < previous.Version || row.Version == previous.Version && row.Version > 0 && !bytes.Equal(digest(row.Sealed), previous.SyncDigest)) {
		return trustBook{}, stale
	}
	if row.Version == 0 {
		if row.Sealed != nil {
			return trustBook{}, invalid
		}
		plain, err := encodeTrust(d.Account, nil)
		if err != nil {
			return trustBook{}, err
		}
		return decodeTrust(d, plain, 0)
	}
	if len(row.Sealed) > trustRequestLimit {
		return trustBook{}, invalid
	}
	plain, err := cryptBox(d.Sync, row.Sealed, trustAAD(s, d.Account, row.Version), false)
	if err != nil {
		return trustBook{}, err
	}
	defer clear(plain)
	return decodeTrust(d, plain, row.Version)
}

// Recheck the floor inside the same protected write that advances it.
func (v *vault) acceptSync(s site, d *device, row store.Sync) (trustBook, error) {
	old := v.snapshot().Accounts[s.slot(d.Account)]
	b, err := openTrust(s, d, row, old)
	if err != nil {
		return trustBook{}, err
	}
	hash := digest(row.Sealed)
	err = v.update(func(db *database) error {
		a := db.slot(s, d.Account)
		if row.Version < a.Version || row.Version == a.Version && row.Version > 0 && !bytes.Equal(a.SyncDigest, hash) {
			return stale
		}
		if row.Version == a.Version {
			return unchanged
		}
		a.Version = row.Version
		a.SyncDigest = hash
		return nil
	})
	return b, err
}
