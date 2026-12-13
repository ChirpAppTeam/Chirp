// Package identity implements the Chirp v6 certificate, recovery and login
// formats independently of the native client. All signed objects are tagged
// COSE_Sign1 with embedded deterministic CBOR, empty external AAD and context.
package identity

import (
	"bytes"
	"crypto/hmac"
	"crypto/mldsa"
	"crypto/mlkem"
	"crypto/sha512"
	"errors"
	"net/netip"
	"strconv"
	"strings"

	"github.com/fxamacker/cbor/v2"
)

const MaxChain = 8
const maxObject = 256 << 10
const ExporterLabel = "EXPORTER-Chirp-v6-binding"

var ErrInvalid = errors.New("invalid Chirp v6 identity, encoding or authentication")
var enc, dec = modes()

func modes() (cbor.EncMode, cbor.DecMode) {
	e, err := cbor.CoreDetEncOptions().EncMode()
	if err != nil {
		panic(err)
	}
	d, err := (cbor.DecOptions{
		DupMapKey:        cbor.DupMapKeyEnforcedAPF,
		IndefLength:      cbor.IndefLengthForbidden,
		MaxNestedLevels:  16,
		MaxArrayElements: 32,
		MaxMapPairs:      16,
	}).DecMode()
	if err != nil {
		panic(err)
	}
	return e, d
}

// Only used on the fixed arrays, byte strings, integers, strings and COSE
// header maps below. Decoding checks the shape and exact original bytes.
func encode(x any) []byte {
	b, err := enc.Marshal(x)
	if err != nil {
		panic(err)
	}
	return b
}

func unpack(raw []byte, n int) ([]any, error) {
	var a []any
	if len(raw) > maxObject || dec.Unmarshal(raw, &a) != nil || len(a) != n {
		return nil, ErrInvalid
	}
	canonical, err := enc.Marshal(a)
	if err != nil || !bytes.Equal(raw, canonical) {
		return nil, ErrInvalid
	}
	return a, nil
}

func blob(v any) []byte    { b, _ := v.([]byte); return b }
func Hash(b []byte) []byte { h := sha512.Sum384(b); return h[:] }
func Public(seed []byte) ([]byte, error) {
	k, err := mldsa.NewPrivateKey(mldsa.MLDSA87(), seed)
	if err != nil {
		return nil, err
	}
	return k.PublicKey().Bytes(), nil
}

func validSigningKey(key []byte) bool {
	_, err := mldsa.NewPublicKey(mldsa.MLDSA87(), key)
	return err == nil
}

type Site struct {
	SID    [32]byte
	Origin string
}

func (s Site) valid() bool {
	host, ok := strings.CutPrefix(s.Origin, "https://")
	if !ok {
		return false
	}
	port := ""
	if strings.HasPrefix(host, "[") {
		ip, suffix, ok := strings.Cut(host[1:], "]")
		addr, err := netip.ParseAddr(ip)
		if !ok || err != nil || !addr.Is6() || addr.Zone() != "" {
			return false
		}
		port = suffix
	} else {
		if i := strings.IndexByte(host, ':'); i >= 0 {
			host, port = host[:i], host[i:]
		}
		if len(host) > 253 {
			return false
		}
		for label := range strings.SplitSeq(host, ".") {
			if len(label) == 0 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
				return false
			}
			for _, c := range label {
				if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-') {
					return false
				}
			}
		}
	}
	if port == "" {
		return true
	}
	n, err := strconv.ParseUint(strings.TrimPrefix(port, ":"), 10, 16)
	return port[0] == ':' && err == nil && n > 0
}

func (s Site) ExporterContext() ([]byte, error) {
	if !s.valid() {
		return nil, ErrInvalid
	}
	return encode([]any{s.SID[:], s.Origin}), nil
}

var protected = encode(map[int]int{1: -50})

func signatureInput(payload []byte) []byte {
	return encode([]any{"Signature1", protected, []byte{}, payload})
}

func envelope(payload, sig []byte) []byte {
	return encode(cbor.Tag{Number: 18, Content: []any{protected, map[int]int{}, payload, sig}})
}

func (s Site) sign(seed []byte, kind string, fields ...any) ([]byte, error) {
	if !s.valid() {
		return nil, ErrInvalid
	}
	key, err := mldsa.NewPrivateKey(mldsa.MLDSA87(), seed)
	if err != nil {
		return nil, err
	}
	return s.signWithKey(key, kind, fields...)
}

func (s Site) signWithKey(key *mldsa.PrivateKey, kind string, fields ...any) ([]byte, error) {
	payload := encode(append([]any{6, kind, s.SID[:], s.Origin}, fields...))
	sig, err := key.SignDeterministic(signatureInput(payload), nil)
	if err != nil {
		return nil, err
	}
	return envelope(payload, sig), nil
}

func (s Site) verify(pk, wire []byte, kind string, n int) ([]any, error) {
	var tag cbor.RawTag
	if !s.valid() || len(wire) > maxObject || dec.Unmarshal(wire, &tag) != nil || tag.Number != 18 {
		return nil, ErrInvalid
	}
	a, err := unpack(tag.Content, 4)
	if err != nil {
		return nil, err
	}
	payload, sig := blob(a[2]), blob(a[3])
	// Rebuilding the envelope enforces the exact protected and unprotected
	// maps, tag encoding, embedded payload and absence of additional headers.
	if len(sig) != 4627 || !bytes.Equal(wire, envelope(payload, sig)) {
		return nil, ErrInvalid
	}
	key, err := mldsa.NewPublicKey(mldsa.MLDSA87(), pk)
	if err != nil || mldsa.Verify(key, signatureInput(payload), sig, nil) != nil {
		return nil, ErrInvalid
	}
	f, err := unpack(payload, 4+n)
	if err != nil || f[0] != uint64(6) || f[1] != kind || !bytes.Equal(blob(f[2]), s.SID[:]) || f[3] != s.Origin {
		return nil, ErrInvalid
	}
	return f[4:], nil
}

func (s Site) Delegate(root []byte, generation, start, end uint64, online []byte) ([]byte, error) {
	pub, err := Public(root)
	if err != nil || start >= end || !validSigningKey(online) || bytes.Equal(pub, online) {
		return nil, ErrInvalid
	}
	return s.sign(root, "delegation", generation, start, end, online)
}

func (s Site) Manifest(online []byte, generation uint64, delegation []byte) ([]byte, error) {
	return s.sign(online, "manifest", generation, Hash(delegation))
}

func (s Site) VerifyServer(pin, root, delegation, manifest []byte, floor, now uint64) (online []byte, generation uint64, err error) {
	if !bytes.Equal(pin, Hash(root)) {
		return nil, 0, ErrInvalid
	}
	d, err := s.verify(root, delegation, "delegation", 4)
	if err != nil {
		return nil, 0, err
	}
	g, okG := d[0].(uint64)
	start, okS := d[1].(uint64)
	end, okE := d[2].(uint64)
	online = blob(d[3])
	if !okG || !okS || !okE || g < floor || now < start || now >= end || bytes.Equal(root, online) {
		return nil, 0, ErrInvalid
	}
	m, err := s.verify(online, manifest, "manifest", 2)
	if err != nil || m[0] != g || !bytes.Equal(blob(m[1]), Hash(delegation)) {
		return nil, 0, ErrInvalid
	}
	return online, g, nil
}

type DeviceKeys struct{ Sig, Login, Peer []byte }
type Device struct {
	Account, ID [32]byte
	Keys        DeviceKeys
	Fingerprint []byte
	site        Site
	root        []byte
}

// VerifyChain takes the expected account and pinned root from the caller.
// Certificate revocation is a separate authorization check by the host.
func (s Site) VerifyChain(account [32]byte, root []byte, certs [][]byte) (Device, error) {
	if len(certs) == 0 || len(certs) > MaxChain {
		return Device{}, ErrInvalid
	}
	issuer, parent := root, Hash(root)
	seen := map[string]bool{string(root): true}
	var leaf Device
	for _, cert := range certs {
		f, err := s.verify(issuer, cert, "device", 6)
		if err != nil || !bytes.Equal(blob(f[0]), account[:]) || !bytes.Equal(blob(f[2]), parent) {
			return Device{}, ErrInvalid
		}
		id, sig, login, peer := blob(f[1]), blob(f[3]), blob(f[4]), blob(f[5])
		if len(id) != 32 || !validSigningKey(sig) {
			return Device{}, ErrInvalid
		}
		for _, key := range [][]byte{login, peer} {
			if _, err := mlkem.NewEncapsulationKey1024(key); err != nil {
				return Device{}, ErrInvalid
			}
		}
		for _, v := range [][]byte{id, sig, login, peer} {
			if seen[string(v)] {
				return Device{}, ErrInvalid
			}
			seen[string(v)] = true
		}
		issuer, parent = sig, Hash(cert)
		leaf = Device{
			Account: account, ID: [32]byte(id),
			Keys:        DeviceKeys{Sig: sig, Login: login, Peer: peer},
			Fingerprint: parent, site: s, root: bytes.Clone(root),
		}
	}
	return leaf, nil
}

func (s Site) Issue(account [32]byte, root []byte, parents [][]byte, seed []byte, id [32]byte, keys DeviceKeys) ([]byte, error) {
	if len(parents) >= MaxChain {
		return nil, ErrInvalid
	}
	issuer, parent := root, Hash(root)
	if len(parents) > 0 {
		p, err := s.VerifyChain(account, root, parents)
		if err != nil {
			return nil, err
		}
		issuer, parent = p.Keys.Sig, p.Fingerprint
	}
	pk, err := Public(seed)
	if err != nil || !bytes.Equal(pk, issuer) {
		return nil, ErrInvalid
	}
	cert, err := s.sign(seed, "device", account[:], id[:], parent, keys.Sig, keys.Login, keys.Peer)
	if err != nil {
		return nil, err
	}
	if _, err = s.VerifyChain(account, root, append(parents[:len(parents):len(parents)], cert)); err != nil {
		return nil, err
	}
	return cert, nil
}

func (d Device) sameAccount(target Device) bool {
	return d.site == target.site && d.Account == target.Account && len(d.root) > 0 && bytes.Equal(d.root, target.root)
}

func (d Device) Revoke(seed []byte, target Device) ([]byte, error) {
	pk, err := Public(seed)
	if err != nil || !d.sameAccount(target) || !bytes.Equal(pk, d.Keys.Sig) {
		return nil, ErrInvalid
	}
	return d.site.sign(seed, "revoke", d.Account[:], d.Fingerprint, target.ID[:], target.Fingerprint)
}

func (d Device) VerifyRevocation(target Device, wire []byte) error {
	if !d.sameAccount(target) {
		return ErrInvalid
	}
	f, err := d.site.verify(d.Keys.Sig, wire, "revoke", 4)
	if err != nil || !bytes.Equal(blob(f[0]), d.Account[:]) || !bytes.Equal(blob(f[1]), d.Fingerprint) ||
		!bytes.Equal(blob(f[2]), target.ID[:]) || !bytes.Equal(blob(f[3]), target.Fingerprint) {
		return ErrInvalid
	}
	return nil
}

// RevocationSigner selects the certificate to include with an already
// verified stored statement. The fingerprint alone confers no authority.
func RevocationSigner(wire []byte) ([]byte, error) {
	var tag cbor.RawTag
	if len(wire) > maxObject || dec.Unmarshal(wire, &tag) != nil || tag.Number != 18 {
		return nil, ErrInvalid
	}
	env, err := unpack(tag.Content, 4)
	if err != nil {
		return nil, err
	}
	f, err := unpack(blob(env[2]), 8)
	if err != nil || f[0] != uint64(6) || f[1] != "revoke" || len(blob(f[5])) != sha512.Size384 {
		return nil, ErrInvalid
	}
	return blob(f[5]), nil
}

// Challenge returns the ciphertext and the expected response for this tunnel.
// Keep the expectation private and single-use.
func (d Device) Challenge(binding []byte) (ct, expected []byte, err error) {
	pk, err := mlkem.NewEncapsulationKey1024(d.Keys.Login)
	if err != nil {
		return nil, nil, err
	}
	k, ct := pk.Encapsulate()
	defer clear(k)
	tag, err := d.LoginMAC(k, binding)
	if err != nil {
		return nil, nil, err
	}
	return ct, tag, nil
}

func (d Device) LoginMAC(secret, binding []byte) ([]byte, error) {
	if !d.site.valid() || len(secret) != 32 || len(binding) != 48 {
		return nil, ErrInvalid
	}
	h := hmac.New(sha512.New384, secret)
	h.Write([]byte("chirp-v6-login"))
	h.Write(d.site.SID[:])
	h.Write(d.Account[:])
	h.Write(d.ID[:])
	h.Write(binding)
	return h.Sum(nil), nil
}

// VerifyLogin compares a single-use expectation from Challenge with the
// response on that same connection. Reject truncation even if both are short.
func VerifyLogin(expected, response []byte) error {
	if len(expected) != sha512.Size384 || !hmac.Equal(expected, response) {
		return ErrInvalid
	}
	return nil
}

// LoginChallenge uses the key validated at enrollment. Normal login neither
// requests a signature nor parses or verifies any device certificate.
func (s Site) LoginChallenge(account, id [32]byte, login, binding []byte) ([]byte, []byte, error) {
	d := Device{site: s, Account: account, ID: id, Keys: DeviceKeys{Login: login}}
	return d.Challenge(binding)
}

// A snapshot covers one requested device, including its public chain. The
// account revision advances on every enrollment or ban, even of other devices.
type DeviceStatus struct {
	Account, Device              [32]byte
	Root                         []byte
	Chain                        [][]byte
	Revision                     uint64
	AccountBanned, DeviceRevoked bool
	Revocation                   []byte
	SignerChain                  [][]byte
}

const SnapshotRefresh = 20
const SnapshotLifetime = 60

func (s Site) SignStatus(online *mldsa.PrivateKey, generation uint64, nonce []byte, now uint64, d DeviceStatus) ([]byte, error) {
	if !s.valid() || online == nil || len(nonce) != 32 || generation == 0 || d.Revision == 0 || len(d.Chain) == 0 || len(d.Chain) > MaxChain || now+SnapshotLifetime < now {
		return nil, ErrInvalid
	}
	var evidence any
	if d.Revocation != nil || d.SignerChain != nil {
		if !d.DeviceRevoked || len(d.Revocation) == 0 || len(d.SignerChain) == 0 || len(d.SignerChain) > MaxChain {
			return nil, ErrInvalid
		}
		evidence = []any{d.Revocation, d.SignerChain}
	}
	return s.signWithKey(online, "device-status", generation, nonce, now, now+SnapshotRefresh, now+SnapshotLifetime, d.Revision, d.Account[:], d.Root, d.Device[:], d.Chain, d.AccountBanned, d.DeviceRevoked, evidence)
}

// VerifyPairCandidate checks the unsigned public tuple. It confers no device
// authority. Only a subsequently issued certificate is accepted for enrollment.
func (s Site) VerifyPairCandidate(wire []byte) error {
	f, err := unpack(wire, 8)
	if err != nil || f[0] != uint64(6) || f[1] != "pair-candidate" || !bytes.Equal(blob(f[2]), s.SID[:]) ||
		f[3] != s.Origin || len(blob(f[4])) != 32 || !validSigningKey(blob(f[5])) || bytes.Equal(blob(f[6]), blob(f[7])) {
		return ErrInvalid
	}
	for _, v := range f[6:] {
		if _, err := mlkem.NewEncapsulationKey1024(blob(v)); err != nil {
			return ErrInvalid
		}
	}
	return nil
}
