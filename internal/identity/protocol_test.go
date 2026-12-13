package identity

import (
	"bytes"
	"crypto/mldsa"
	"crypto/mlkem"
	"crypto/mlkem/mlkemtest"
	"os"
	"testing"

	"github.com/fxamacker/cbor/v2"
)

const v6FixtureItems = 15

func fixture(t *testing.T, name string, n int) [][]byte {
	t.Helper()
	raw, err := os.ReadFile("testdata/" + name + ".cbor")
	if err != nil {
		t.Fatal(err)
	}
	var v [][]byte
	if err := dec.Unmarshal(raw, &v); err != nil || len(v) != n || !bytes.Equal(encode(v), raw) {
		t.Fatalf("invalid %s corpus: %v", name, err)
	}
	return v
}

func fill(x byte, n int) []byte { return bytes.Repeat([]byte{x}, n) }
func ident(x byte) [32]byte     { return [32]byte(fill(x, 32)) }
func pub(t *testing.T, x byte) []byte {
	t.Helper()
	k, err := Public(fill(x, 32))
	if err != nil {
		t.Fatal(err)
	}
	return k
}

func kem(t *testing.T, x byte) *mlkem.DecapsulationKey1024 {
	t.Helper()
	k, err := mlkem.NewDecapsulationKey1024(fill(x, 64))
	if err != nil {
		t.Fatal(err)
	}
	return k
}

func testSite() Site { return Site{SID: ident(9), Origin: "https://fixture.test:443"} }

// NIST ACVP-Server c719d09ba78c58c8a2083f0967c23fafb2e088bc,
// gen-val/json-files/<algorithm>/internalProjection.json. The binary fixture
// contains these fields in order, hex decoded, without private expanded keys:
// ML-KEM-keyGen-FIPS203 group 3 case 51 (d || z, ek),
// ML-KEM-encapDecap-FIPS203 group 3 case 51 (ek, m, c, k),
// ML-DSA-keyGen-FIPS204 group 3 case 51 (seed, pk),
// ML-DSA-sigGen-FIPS204 group 5 case 66 (pk, message, signature, empty context).
func TestNISTKnownAnswers(t *testing.T) {
	v := fixture(t, "nist", 11)
	dk, err := mlkem.NewDecapsulationKey1024(v[0])
	if err != nil || !bytes.Equal(dk.EncapsulationKey().Bytes(), v[1]) {
		t.Fatal("ML-KEM key generation")
	}
	ek, err := mlkem.NewEncapsulationKey1024(v[2])
	if err != nil {
		t.Fatal(err)
	}
	k, c, err := mlkemtest.Encapsulate1024(ek, v[3])
	if err != nil || !bytes.Equal(c, v[4]) || !bytes.Equal(k, v[5]) {
		t.Fatal("ML-KEM encapsulation")
	}
	pk, err := Public(v[6])
	if err != nil || !bytes.Equal(pk, v[7]) {
		t.Fatal("ML-DSA key generation")
	}
	key, err := mldsa.NewPublicKey(mldsa.MLDSA87(), v[8])
	if err != nil {
		t.Fatal(err)
	}
	if err := mldsa.Verify(key, v[9], v[10], nil); err != nil {
		t.Fatal(err)
	}
	v[10][0] ^= 1
	if mldsa.Verify(key, v[9], v[10], nil) == nil {
		t.Fatal("changed signature accepted")
	}
}

func TestPinnedDelegationAndCanonicalCOSE(t *testing.T) {
	v := fixture(t, "v6", v6FixtureItems)
	s := testSite()
	root := pub(t, 1)
	verify := func(site Site, wire []byte, floor, now uint64) bool {
		online, g, err := site.VerifyServer(Hash(root), root, wire, v[1], floor, now)
		return err == nil && g == 7 && bytes.Equal(online, pub(t, 2))
	}
	if !verify(s, v[0], 7, 1700000000) || verify(s, v[0], 8, 1700000000) || verify(s, v[0], 7, 1699999999) || verify(s, v[0], 7, 1731536000) {
		t.Fatal("generation or time boundary")
	}
	other := s
	other.Origin = "https://other.test"
	if verify(other, v[0], 7, 1700000000) {
		t.Fatal("origin substitution")
	}
	if !bytes.HasPrefix(v[0], []byte{0xd2, 0x84, 0x44, 0xa1, 1, 0x38, 0x31, 0xa0}) {
		t.Fatal("COSE header")
	}
	var tag cbor.RawTag
	if err := dec.Unmarshal(v[0], &tag); err != nil {
		t.Fatal(err)
	}
	a, err := unpack(tag.Content, 4)
	if err != nil {
		t.Fatal(err)
	}
	wrap := func(p, h any) []byte { return encode(cbor.Tag{Number: 18, Content: []any{p, h, a[2], a[3]}}) }
	for _, bad := range [][]byte{
		v[0][1:], append([]byte{0xd8, 18}, v[0][1:]...), append(bytes.Clone(v[0]), 0),
		wrap([]byte{0xa1, 1, 0x38, 0x30}, a[1]), wrap(protected, map[int]int{1: -50}),
		wrap([]byte{0xa2, 1, 0x38, 0x31, 1, 0x38, 0x31}, a[1]),
	} {
		if _, err := s.verify(root, bad, "delegation", 4); err == nil {
			t.Fatal("invalid Sign1 accepted")
		}
	}
}

func TestDeviceChainDepthSeparationAndPermanentRevocation(t *testing.T) {
	s := testSite()
	root := pub(t, 1)
	account := ident(4)
	var certs [][]byte
	for i := byte(1); i <= 9; i++ {
		keys := DeviceKeys{Sig: pub(t, i+1), Login: kem(t, 2*i).EncapsulationKey().Bytes(), Peer: kem(t, 2*i+1).EncapsulationKey().Bytes()}
		cert, err := s.Issue(account, root, certs, fill(i, 32), ident(i), keys)
		if i == 9 {
			if err == nil {
				t.Fatal("ninth level accepted")
			}
			break
		}
		if err != nil {
			t.Fatal(err)
		}
		certs = append(certs, cert)
	}
	if _, err := s.VerifyChain(account, root, append(certs, certs[0])); err == nil {
		t.Fatal("oversized chain")
	}
	if _, err := s.VerifyChain(account, root, certs[1:]); err == nil {
		t.Fatal("missing parent")
	}
	if _, err := s.VerifyChain(ident(5), root, certs); err == nil {
		t.Fatal("wrong account")
	}
	a, err := s.VerifyChain(account, root, certs[:1])
	if err != nil {
		t.Fatal(err)
	}
	z, err := s.VerifyChain(account, root, certs)
	if err != nil {
		t.Fatal(err)
	}
	rev, err := a.Revoke(fill(2, 32), z)
	if err != nil {
		t.Fatal(err)
	}
	if a.VerifyRevocation(z, rev) != nil || a.VerifyRevocation(a, rev) == nil || z.VerifyRevocation(a, rev) == nil {
		t.Fatal("wrong revocation scope")
	}
	keys := a.Keys
	keys.Login = keys.Peer
	if _, err := s.Issue(account, root, nil, fill(1, 32), ident(1), keys); err == nil {
		t.Fatal("shared login and peer key")
	}
	keys.Login = fill(255, 1568)
	if _, err := s.Issue(account, root, nil, fill(1, 32), ident(1), keys); err == nil {
		t.Fatal("noncanonical ML-KEM key")
	}
}

func TestLoginChallengeVector(t *testing.T) {
	v := fixture(t, "v6", v6FixtureItems)
	d, err := testSite().VerifyChain(ident(4), pub(t, 3), v[2:3])
	if err != nil {
		t.Fatal(err)
	}
	k, err := kem(t, 11).Decapsulate(v[5])
	if err != nil || !bytes.Equal(k, v[6]) {
		t.Fatal("decapsulation mismatch")
	}
	tag, err := d.LoginMAC(k, v[7])
	if err != nil || !bytes.Equal(tag, v[8]) {
		t.Fatal("login MAC mismatch")
	}
	if VerifyLogin(tag[:47], tag[:47]) == nil || VerifyLogin(tag, tag[:47]) == nil {
		t.Fatal("truncated MAC")
	}
	if _, err := d.LoginMAC(k, v[7][:47]); err == nil {
		t.Fatal("short exporter")
	}
}

func TestRecoveryV2BoundsAndBinding(t *testing.T) {
	v := fixture(t, "v6", v6FixtureItems)
	s := testSite()
	pw := []byte("fixture password")
	for _, tc := range []struct {
		kind         string
		wire, secret []byte
	}{
		{"chirpkey", v[9], bytes.Join([][]byte{fill(3, 32), fill(32, 32), fill(4, 32)}, nil)},
		{"chirproot", v[10], fill(1, 32)},
	} {
		plain, err := s.Restore(tc.kind, pw, tc.wire)
		if err != nil || !bytes.Equal(plain, tc.secret) {
			t.Fatal("backup mismatch")
		}
		bad := bytes.Clone(tc.wire)
		bad[len(bad)-1] ^= 1
		old := bytes.Clone(tc.wire)
		old[1] = 1
		for _, wire := range [][]byte{bad, old, []byte("CHIRPKEY\x00\x01"), tc.wire[:10], append(bytes.Clone(tc.wire), 0)} {
			if _, err := s.Restore(tc.kind, pw, wire); err == nil {
				t.Fatal("invalid backup accepted")
			}
		}
		for _, wrong := range [][]byte{pw[:15], fill(0, 1025), fill(1, 16)} {
			if _, err := s.Restore(tc.kind, wrong, tc.wire); err == nil {
				t.Fatal("invalid password accepted")
			}
		}
		other := s
		other.SID[0] ^= 1
		if _, err := other.Restore(tc.kind, pw, tc.wire); err == nil {
			t.Fatal("wrong site")
		}
	}
	if _, err := s.Backup("chirpkey", pw, fill(2, 64)); err == nil {
		t.Fatal("created account backup without account ID")
	}
	if _, err := s.Backup("chirproot", fill(1, 1024), fill(2, 32)); err != nil {
		t.Fatal(err)
	}
}
