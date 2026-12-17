//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"errors"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"

	"github.com/fxamacker/cbor/v2"
)

type device struct {
	Account, Root, ID      []byte
	Chain                  [][]byte
	Secret, Sync           []byte
	Request, Kind, Name    string
	Confirmed, Correctable bool
}

func (d *device) bundle() []byte { return array(d.Account, d.Root, d.Chain) }
func (d *device) leaf() []byte {
	if len(d.Chain) == 0 {
		return nil
	}
	return d.Chain[len(d.Chain)-1]
}
func (d *device) fingerprint() []byte { return digest(d.leaf()) }
func (d *device) summary() obj {
	return obj{"account": hx(d.Account), "id": hx(d.ID), "fingerprint": hx(d.fingerprint()), "name": d.Name, "request": d.Request, "kind": d.Kind, "correctable": d.Correctable}
}
func (d *device) wipe() {
	if d != nil {
		clear(d.Secret)
		clear(d.Sync)
	}
}

const vaultName = "identities.room-security-v1"

type account struct {
	LocalUnverified map[string]string // Active device only. Peer device ID to certificate fingerprint.
	Active, Pending *device
	Version         int64
	SyncDigest      []byte
	Review          []string
}
type pinRecord struct {
	SID, Pin   []byte
	Generation uint64
}
type history struct {
	Revision uint64
	Banned   bool
	Revoked  map[string]bool
}
type database struct {
	Sites    map[string]site
	Last     *site
	Launch   *launchChoice
	Pins     map[string]pinRecord
	Accounts map[string]*account
	History  map[string]history
	Pickup   map[string]*pickup
	Attempts map[string]pairingAttempt
}

func emptyDB() *database {
	return &database{Sites: map[string]site{}, Pins: map[string]pinRecord{}, Accounts: map[string]*account{},
		History: map[string]history{}, Pickup: map[string]*pickup{}, Attempts: map[string]pairingAttempt{}}
}
func (d *database) floor(s site) (uint64, error) {
	p, exists := d.Pins[s.Authority]
	if !exists {
		return 0, nil
	}
	if !bytes.Equal(p.SID, s.SID) || !bytes.Equal(p.Pin, s.Pin) || p.Generation == 0 {
		return 0, changed
	}
	return p.Generation, nil
}
func (s site) slot(account []byte) string { return s.scope() + "/" + hx(account) }
func (d *database) slot(s site, a []byte) *account {
	k := s.slot(a)
	if d.Accounts[k] == nil {
		d.Accounts[k] = &account{}
	}
	return d.Accounts[k]
}
func (d *database) choices(s site, showAvatar bool) []obj {
	var keys []string
	for k := range d.Accounts {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	rows := []obj{}
	for _, k := range keys {
		a := d.Accounts[k]
		for _, item := range []*device{a.Pending, a.Active} {
			if item == nil || s.slot(item.Account) != k {
				continue
			}
			row := item.summary()
			row["pending"] = item == a.Pending
			selected := item == a.Active && d.Launch.matches(k, hx(item.ID))
			row["selected"] = selected
			row["restore"] = selected && d.Launch.Enabled
			if showAvatar && selected {
				d.Launch.showAvatar(row)
			}
			rows = append(rows, row)
		}
	}
	return rows
}

type protection func([]byte, bool) ([]byte, error)
type vault struct {
	mu                      sync.Mutex
	path                    string
	protect                 protection
	db                      *database
	wrapped, secret, locked []byte
	trialKey, trialBox      []byte
}
type envelope struct{ Wrapped, Data []byte }

var vaultDecoder = mustMode(cbor.DecOptions{DupMapKey: cbor.DupMapKeyEnforcedAPF, IndefLength: cbor.IndefLengthForbidden,
	TagsMd: cbor.TagsForbidden, MaxNestedLevels: 20, MaxArrayElements: 65536, MaxMapPairs: 65536, ExtraReturnErrors: cbor.ExtraDecErrorUnknownField}.DecMode())

func readDB(b []byte) (*database, error) {
	var d database
	if vaultDecoder.Unmarshal(b, &d) != nil || d.Pins == nil || d.Accounts == nil || d.History == nil || d.Pickup == nil {
		return nil, storeError
	}
	if d.Attempts == nil {
		d.Attempts = map[string]pairingAttempt{}
	}
	for scope, attempt := range d.Attempts {
		if len(attempt.Account) != 32 || len(attempt.Device) != 32 || d.Sites[scope].scope() != scope {
			return nil, storeError
		}
	}
	for scope, p := range d.Pickup {
		if p == nil || !bytes.Equal(d.Attempts[scope].Device, p.ID) || len(p.Claim) != 32 || len(p.Key) != 32 || len(p.Secret) != 160 || len(p.ID) != 32 ||
			len(p.Issuer) == 0 || d.Sites[scope].scope() != scope {
			return nil, storeError
		}
	}
	for slot, a := range d.Accounts {
		scope, owner, ok := strings.Cut(slot, "/")
		s, known := d.Sites[scope]
		if !ok || !known || key(owner) == nil || s.scope() != scope || a == nil || a.Version < 0 || a.Version == 0 && a.SyncDigest != nil || a.Version > 0 && len(a.SyncDigest) != 48 ||
			a.Active != nil && a.Pending != nil && bytes.Equal(a.Active.ID, a.Pending.ID) {
			return nil, storeError
		}
		for id, fingerprint := range a.LocalUnverified {
			if a.Active == nil || key(id) == nil || unhex(fingerprint, 48) == nil {
				return nil, storeError
			}
		}
		for _, dev := range []*device{a.Active, a.Pending} {
			if dev != nil && dev.Correctable && (dev != a.Pending || dev.Kind != "register" || !dev.Confirmed || key(dev.Request) == nil) {
				return nil, storeError
			}
			if dev != nil && (len(dev.Account) != 32 || len(dev.Root) != 2592 || len(dev.Secret) != 160 || len(dev.ID) != 32 || len(dev.Sync) != 32 || len(dev.Chain) < 1 || len(dev.Chain) > 8) {
				return nil, storeError
			}
			if dev != nil && (s.slot(dev.Account) != slot || !dev.Confirmed) {
				return nil, storeError
			}
		}
	}
	return &d, nil
}
func loadVault(dir string, protect protection) (*vault, error) {
	if os.MkdirAll(dir, 0700) != nil {
		return nil, storeError
	}
	v := &vault{path: filepath.Join(dir, vaultName), protect: protect}
	f, e := os.Open(v.path)
	if os.IsNotExist(e) {
		v.db = emptyDB()
		return v, nil
	}
	if e != nil {
		return nil, storeError
	}
	defer f.Close()
	b, e := limited(f, 32<<20)
	if e != nil {
		return nil, storeError
	}
	plain, e := protect(b, false)
	if e != nil {
		return nil, storeError
	}
	defer clear(plain)
	var env envelope
	if vaultDecoder.Unmarshal(plain, &env) != nil || len(env.Data) == 0 {
		return nil, storeError
	}
	if len(env.Wrapped) == 0 {
		defer clear(env.Data)
		v.db, e = readDB(env.Data)
		if e != nil {
			return nil, e
		}
	} else {
		if len(env.Wrapped) != 256 {
			return nil, storeError
		}
		v.wrapped = env.Wrapped
		v.locked = env.Data
	}
	return v, nil
}
func (v *vault) unlock(secret []byte) error {
	v.mu.Lock()
	defer v.mu.Unlock()
	if v.db != nil || len(v.wrapped) != 256 || len(secret) != 32 {
		return invalid
	}
	raw, e := cryptBox(secret, v.locked, v.wrapped, false)
	if e != nil {
		return failure("HELLO_KEY_UNAVAILABLE")
	}
	defer clear(raw)
	d, e := readDB(raw)
	if e != nil {
		return e
	}
	v.secret = bytes.Clone(secret)
	v.db = d
	v.locked = nil
	return nil
}
func (v *vault) prepareHello(der []byte) ([]byte, error) {
	pub, e := x509.ParsePKIXPublicKey(der)
	if e != nil {
		return nil, invalid
	}
	k, ok := pub.(*rsa.PublicKey)
	if !ok || k.N.BitLen() != 2048 || k.E != 65537 {
		return nil, invalid
	}
	v.mu.Lock()
	defer v.mu.Unlock()
	if v.db == nil || len(v.wrapped) != 0 {
		return nil, invalid
	}
	clear(v.trialKey)
	v.trialKey = id()
	v.trialBox, e = rsa.EncryptPKCS1v15(rand.Reader, k, v.trialKey)
	if e != nil {
		return nil, invalid
	}
	return v.trialBox, nil
}
func (v *vault) setHello(secret []byte, enable bool) error {
	v.mu.Lock()
	defer v.mu.Unlock()
	if v.db == nil {
		return storeError
	}
	var k, w []byte
	if enable {
		if len(v.trialKey) != 32 || !bytes.Equal(v.trialKey, secret) {
			return invalid
		}
		k, w = v.trialKey, v.trialBox
	} else if len(v.secret) != 32 || !bytes.Equal(v.secret, secret) {
		return denied
	}
	if e := v.commit(v.db, k, w); e != nil {
		return e
	}
	clear(v.secret)
	v.secret = k
	v.wrapped = w
	v.trialKey = nil
	v.trialBox = nil
	return nil
}
func (v *vault) commit(db *database, secret, wrapped []byte) error {
	b, err := enc.Marshal(db)
	if err != nil || len(b) > 30<<20 {
		return storeError
	}
	defer clear(b)
	if len(wrapped) > 0 {
		b, err = cryptBox(secret, b, wrapped, true)
		if err != nil {
			return storeError
		}
	}
	plain := pack(envelope{wrapped, b})
	defer clear(plain)
	sealed, err := v.protect(plain, true)
	if err != nil {
		return storeError
	}
	if writePrivateFile(v.path, sealed) != nil {
		return storeError
	}
	return nil
}
func writePrivateFile(path string, data []byte) error {
	f, e := os.CreateTemp(filepath.Dir(path), ".write-*")
	if e != nil {
		return e
	}
	defer os.Remove(f.Name())
	if _, e = f.Write(data); e == nil {
		e = f.Sync()
	}
	if err := f.Close(); e == nil {
		e = err
	}
	if e != nil {
		return e
	}
	return os.Rename(f.Name(), path)
}

// Snapshots are immutable. A failed write must never publish a partially
// edited identity, forget a denial or advance a pending application.
func (v *vault) snapshot() *database { v.mu.Lock(); defer v.mu.Unlock(); return v.db }

var unchanged = errors.New("unchanged")

func (v *vault) update(change func(*database) error) error {
	v.mu.Lock()
	defer v.mu.Unlock()
	if v.db == nil {
		return storeError
	}
	b := pack(v.db)
	defer clear(b)
	next, e := readDB(b)
	if e != nil {
		return e
	}
	if e = change(next); e == unchanged {
		return nil
	} else if e != nil {
		return e
	}
	if e = v.commit(next, v.secret, v.wrapped); e != nil {
		return e
	}
	v.db = next
	return nil
}
func (v *vault) remember(s site, g uint64) error {
	return v.update(func(d *database) error {
		floor, e := d.floor(s)
		if e != nil {
			return e
		}
		if g < floor || g == 0 {
			return stale
		}
		if floor == g && d.Last != nil && s.same(*d.Last) && d.Sites[s.scope()].same(s) {
			return unchanged
		}
		d.Pins[s.Authority] = pinRecord{s.SID, s.Pin, g}
		if d.Sites == nil {
			d.Sites = map[string]site{}
		}
		d.Sites[s.scope()] = s
		d.Last = &s
		return nil
	})
}
func (v *vault) wipe() {
	v.mu.Lock()
	defer v.mu.Unlock()
	if v.db != nil {
		if c := v.db.Launch; c != nil && c.Avatar != nil {
			clear(c.Avatar.PNG)
		}
		for _, a := range v.db.Accounts {
			a.Active.wipe()
			a.Pending.wipe()
		}
		for _, p := range v.db.Pickup {
			p.wipe()
		}
	}
	clear(v.secret)
	clear(v.trialKey)
	v.secret = nil
	v.trialKey = nil
	v.db = nil
}
func (v *vault) erase() error {
	v.wipe()
	if e := os.Remove(v.path); e != nil && !os.IsNotExist(e) {
		return storeError
	}
	v.mu.Lock()
	defer v.mu.Unlock()
	v.wrapped = nil
	v.locked = nil
	v.db = emptyDB()
	return nil
}
