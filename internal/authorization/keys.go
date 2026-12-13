// Package authorization holds the server's public trust chain and its one
// online signing key. Only initialization and rotation read an offline seed.
package authorization

import (
	"bytes"
	"context"
	"crypto/mldsa"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"database/sql"
	"encoding/base64"
	"errors"
	"fmt"
	"math/big"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/privatefile"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type Discovery struct {
	Root       []byte `cbor:"root"`
	RootDER    []byte `cbor:"root_der"`
	OnlineDER  []byte `cbor:"online_der"`
	Delegation []byte `cbor:"delegation"`
	Manifest   []byte `cbor:"manifest"`
}

type Server struct {
	Instance    store.Instance
	Public      Discovery
	Certificate tls.Certificate
	online      *mldsa.PrivateKey
}

func (s *Server) Snapshot(nonce []byte, issued time.Time, d identity.DeviceStatus) ([]byte, error) {
	if !issued.Add(identity.SnapshotLifetime * time.Second).Before(s.Certificate.Leaf.NotAfter) {
		return nil, identity.ErrInvalid
	}
	return s.Instance.Site.SignStatus(s.online, uint64(s.Instance.Generation), nonce, uint64(issued.Unix()), d)
}

func random(n int) []byte { b := make([]byte, n); rand.Read(b); return b }

func Invite(i store.Instance) string {
	enc := base64.RawURLEncoding.EncodeToString
	return "chirp://connect?v=6&origin=" + url.QueryEscape(i.Site.Origin) + "&sid=" + enc(i.Site.SID[:]) + "&root=" + enc(identity.Hash(i.Root))
}

func keys(db *store.Store) string { return filepath.Join(filepath.Dir(db.Path()), "keys") }
func generation(db *store.Store, g int64) string {
	return filepath.Join(keys(db), strconv.FormatInt(g, 10))
}

// Maintenance is exclusive. Leftovers can also mean a restored database,
// so never infer a generation from them or clean them up on the next run.
// A clean directory alone cannot establish the site's publication history.
func checkKeyDirs(db *store.Store, current int64) error {
	base := keys(db)
	st, err := os.Lstat(base)
	if err != nil {
		return err
	}
	if !st.IsDir() {
		return fmt.Errorf("expected key directory %s", base)
	}
	entries, err := os.ReadDir(base)
	if err != nil {
		return err
	}
	for _, entry := range entries {
		name := entry.Name()
		dir := filepath.Join(base, name)
		if strings.HasPrefix(name, ".issuing-") {
			return fmt.Errorf("unfinished key issuance in %s, check rotation history before proceeding", dir)
		}
		if strings.Trim(name, "0123456789") != "" {
			continue
		}
		g, err := strconv.ParseInt(name, 10, 64)
		if err != nil || g < 1 || g > current || name != strconv.FormatInt(g, 10) || !entry.IsDir() {
			return fmt.Errorf("unexpected key directory %s for database generation %d, check rotation history", dir, current)
		}
		path := filepath.Join(dir, "online.key")
		info, err := os.Lstat(path)
		if errors.Is(err, os.ErrNotExist) {
			continue // Rotation does not require the previous private key.
		}
		if err != nil {
			return err
		}
		if g != current || !info.Mode().IsRegular() {
			return fmt.Errorf("unexpected private key %s for database generation %d, check rotation history", path, current)
		}
	}
	return nil
}

func writeNew(path string, data []byte) (err error) {
	f, err := privatefile.Create(path)
	if err != nil {
		return err
	}
	defer func() {
		err = errors.Join(err, f.Close())
		if err != nil {
			_ = os.Remove(path)
		}
	}()
	if _, err = f.Write(data); err != nil {
		return err
	}
	return f.Sync()
}

func Init(ctx context.Context, db *store.Store, origin, backup string, password []byte) (store.Instance, error) {
	var i store.Instance
	if _, err := db.Instance(ctx); !errors.Is(err, sql.ErrNoRows) {
		if err == nil {
			err = errors.New("instance already initialized")
		}
		return i, err
	}
	i.Site.Origin = origin
	rand.Read(i.Site.SID[:])
	i.Generation = 1
	seed := random(32)
	defer clear(seed)
	var err error
	i.Root, err = identity.Public(seed)
	if err != nil {
		return i, err
	}
	sealed, err := i.Site.Backup("chirproot", password, seed)
	if err != nil {
		return i, err
	}
	if err = os.MkdirAll(keys(db), 0700); err != nil {
		return i, err
	}
	if err = checkKeyDirs(db, 0); err != nil {
		return i, err
	}
	if err = syncDir(filepath.Dir(keys(db))); err != nil {
		return i, err
	}
	if err = writeNew(backup, sealed); err != nil {
		return i, err
	}
	if err = syncDir(filepath.Dir(backup)); err != nil {
		return i, err
	}
	// LiveKit key_file accepts a YAML mapping of API keys to secrets.
	enc := base64.RawURLEncoding.EncodeToString
	lk := filepath.Join(keys(db), "livekit.keys")
	if err = writeNew(lk, []byte(fmt.Sprintf("%q: %q\n", enc(random(24)), enc(random(48))))); err != nil {
		_ = os.Remove(backup)
		return i, err
	}
	if err = issue(ctx, db, i, seed); err != nil {
		if _, readErr := db.Instance(context.WithoutCancel(ctx)); errors.Is(readErr, sql.ErrNoRows) {
			err = errors.Join(err, os.Remove(lk), os.Remove(backup))
		}
		return i, fmt.Errorf("publishing initial keys: %w", err)
	}
	return i, nil
}

func Rotate(ctx context.Context, db *store.Store, backup string, password []byte) error {
	i, err := db.Instance(ctx)
	if err != nil {
		return err
	}
	if err = checkKeyDirs(db, i.Generation); err != nil {
		return err
	}
	wire, err := os.ReadFile(backup)
	if err != nil {
		return err
	}
	seed, err := i.Site.Restore("chirproot", password, wire)
	if err != nil {
		return err
	}
	defer clear(seed)
	pk, err := identity.Public(seed)
	if err != nil || !bytes.Equal(pk, i.Root) {
		return identity.ErrInvalid
	}
	i.Generation++
	if i.Generation <= 1 {
		return identity.ErrInvalid
	}
	if err = issue(ctx, db, i, seed); err != nil {
		return err
	}
	previous := generation(db, i.Generation-1)
	err = os.Remove(filepath.Join(previous, "online.key"))
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err == nil {
		err = syncDir(previous)
	}
	if err != nil {
		return fmt.Errorf("rotation committed at generation %d, check removal of previous online.key: %w", i.Generation, err)
	}
	return nil
}

func issue(ctx context.Context, db *store.Store, i store.Instance, seed []byte) (err error) {
	root, err := mldsa.NewPrivateKey(mldsa.MLDSA87(), seed)
	if err != nil {
		return err
	}
	online := random(32)
	defer clear(online)
	key, err := mldsa.NewPrivateKey(mldsa.MLDSA87(), online)
	if err != nil {
		return err
	}
	now := time.Now().UTC().Truncate(time.Second)
	end := now.AddDate(1, 0, 0)
	serial := func() *big.Int { return new(big.Int).Add(new(big.Int).SetBytes(random(19)), big.NewInt(1)) }
	ca := &x509.Certificate{SerialNumber: serial(), Subject: pkix.Name{CommonName: "Chirp v6 root"}, NotBefore: now, NotAfter: end,
		IsCA: true, BasicConstraintsValid: true, MaxPathLenZero: true, KeyUsage: x509.KeyUsageCertSign, SignatureAlgorithm: x509.MLDSA87}
	leaf := &x509.Certificate{SerialNumber: serial(), NotBefore: now, NotAfter: end, BasicConstraintsValid: true,
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}, SignatureAlgorithm: x509.MLDSA87}
	u, err := url.Parse(i.Site.Origin)
	if err != nil {
		return err
	}
	if ip := net.ParseIP(u.Hostname()); ip != nil {
		leaf.IPAddresses = []net.IP{ip}
	} else {
		leaf.DNSNames = []string{u.Hostname()}
	}
	rd, err := x509.CreateCertificate(rand.Reader, ca, ca, root.Public(), root)
	if err != nil {
		return err
	}
	od, err := x509.CreateCertificate(rand.Reader, leaf, ca, key.Public(), root)
	if err != nil {
		return err
	}
	g := uint64(i.Generation)
	delegation, err := i.Site.Delegate(seed, g, uint64(now.Unix()), uint64(end.Unix()), key.PublicKey().Bytes())
	if err != nil {
		return err
	}
	manifest, err := i.Site.Manifest(online, g, delegation)
	if err != nil {
		return err
	}
	tmp, err := os.MkdirTemp(keys(db), ".issuing-")
	if err != nil {
		return err
	}
	defer func() {
		if tmp != "" {
			err = errors.Join(err, os.RemoveAll(tmp))
		}
	}()
	for name, data := range map[string][]byte{"root.der": rd, "online.der": od, "online.key": online, "delegation.cose": delegation, "manifest.cose": manifest} {
		if err = writeNew(filepath.Join(tmp, name), data); err != nil {
			return err
		}
	}
	if _, err = load(i, tmp); err != nil {
		return err
	}
	if err = syncDir(tmp); err != nil {
		return err
	}
	dir := generation(db, i.Generation)
	if err = os.Rename(tmp, dir); err != nil {
		return err
	}
	tmp = ""
	// Persist the directory entry before committing SQLite's pointer. On an
	// ambiguous commit error never remove a generation that might be live.
	if err = syncDir(keys(db)); err == nil {
		err = db.Publish(ctx, i)
	}
	if err != nil {
		current, readErr := db.Instance(context.WithoutCancel(ctx))
		uninitialized := i.Generation == 1 && errors.Is(readErr, sql.ErrNoRows)
		unchanged := readErr == nil && current.Generation == i.Generation-1 && current.Site == i.Site && bytes.Equal(current.Root, i.Root)
		if uninitialized || unchanged {
			// Only this invocation's directory, with the exact pre-commit state.
			return errors.Join(err, os.RemoveAll(dir), syncDir(keys(db)))
		}
		return fmt.Errorf("generation %d may be committed, check database and keys before retrying: %w", i.Generation, errors.Join(err, readErr))
	}
	return nil
}

func Load(ctx context.Context, db *store.Store) (*Server, error) {
	i, err := db.Instance(ctx)
	if err != nil {
		return nil, fmt.Errorf("load initialized instance: %w", err)
	}
	if err = checkKeyDirs(db, i.Generation); err != nil {
		return nil, err
	}
	return load(i, generation(db, i.Generation))
}

func load(i store.Instance, dir string) (*Server, error) {
	s := &Server{Instance: i, Public: Discovery{Root: i.Root}}
	var seed []byte
	defer func() { clear(seed) }()
	p := &s.Public
	for name, dst := range map[string]*[]byte{"root.der": &p.RootDER, "online.der": &p.OnlineDER, "online.key": &seed, "delegation.cose": &p.Delegation, "manifest.cose": &p.Manifest} {
		path := filepath.Join(dir, name)
		st, err := os.Lstat(path)
		if err != nil {
			return nil, err
		}
		if !st.Mode().IsRegular() || name == "online.key" && !privatefile.IsPrivate(path, st) {
			return nil, fmt.Errorf("unsafe key file %s", path)
		}
		*dst, err = os.ReadFile(path)
		if err != nil {
			return nil, err
		}
	}
	now := time.Now()
	online, g, err := i.Site.VerifyServer(identity.Hash(i.Root), i.Root, p.Delegation, p.Manifest, uint64(i.Generation), uint64(now.Unix()))
	if err != nil || g != uint64(i.Generation) {
		return nil, identity.ErrInvalid
	}
	key, err := mldsa.NewPrivateKey(mldsa.MLDSA87(), seed)
	if err != nil || !bytes.Equal(key.PublicKey().Bytes(), online) {
		return nil, identity.ErrInvalid
	}
	root, err := x509.ParseCertificate(p.RootDER)
	if err != nil {
		return nil, err
	}
	leaf, err := x509.ParseCertificate(p.OnlineDER)
	if err != nil {
		return nil, err
	}
	r, ok := root.PublicKey.(*mldsa.PublicKey)
	if !ok || !bytes.Equal(r.Bytes(), i.Root) || root.SignatureAlgorithm != x509.MLDSA87 || root.CheckSignatureFrom(root) != nil ||
		leaf.IsCA || leaf.SignatureAlgorithm != x509.MLDSA87 || !key.PublicKey().Equal(leaf.PublicKey) || leaf.CheckSignatureFrom(root) != nil {
		return nil, identity.ErrInvalid
	}
	u, err := url.Parse(i.Site.Origin)
	if err != nil {
		return nil, err
	}
	roots := x509.NewCertPool()
	roots.AddCert(root)
	if _, err = leaf.Verify(x509.VerifyOptions{Roots: roots, DNSName: u.Hostname(), CurrentTime: now}); err != nil {
		return nil, err
	}
	s.online = key
	s.Certificate = tls.Certificate{Certificate: [][]byte{p.OnlineDER}, Leaf: leaf, PrivateKey: key, SupportedSignatureAlgorithms: []tls.SignatureScheme{tls.MLDSA87}}
	return s, nil
}
