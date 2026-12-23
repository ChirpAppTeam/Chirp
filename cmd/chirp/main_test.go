package main

import (
	"bytes"
	"crypto/mlkem"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/privatefile"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func ok(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func read(t *testing.T, path string) []byte {
	t.Helper()
	b, err := os.ReadFile(path)
	ok(t, err)
	return b
}

func command(t *testing.T, success bool, input string, args ...string) string {
	t.Helper()
	var out bytes.Buffer
	err := run(args, strings.NewReader(input), &out)
	if (err == nil) != success {
		t.Fatalf("%v success=%v, error=%v", args, success, err)
	}
	return out.String()
}

func TestVersionProfile(t *testing.T) {
	var v struct {
		Protocol int    `json:"protocol"`
		Profile  string `json:"profile"`
	}
	ok(t, json.Unmarshal([]byte(command(t, true, "", "version")), &v))
	if v.Protocol != 6 || v.Profile != "chirp-room-security-v1" {
		t.Fatalf("unexpected protocol diagnostics: %+v", v)
	}
}

func TestOfflineRootCLI(t *testing.T) {
	t.Chdir(t.TempDir())
	t.Setenv("CHIRP_DATABASE_PATH", "data/chirp.db")
	const origin = "https://chat.example.org:443"
	const pw = "a strong offline password"
	const backup = "server-root.chirproot"
	command(t, false, "too short", "init", "--origin", origin)
	command(t, false, pw, "init", "--origin", "http://insecure.example")
	command(t, true, pw+"\n", "init", "--origin", origin)
	db, err := store.Open(t.Context(), "data/chirp.db")
	ok(t, err)
	defer db.Close()
	i, err := db.Instance(t.Context())
	ok(t, err)
	if i.Generation != 1 || i.Site.Origin != origin || i.Site.SID == [32]byte{} {
		t.Fatal("instance metadata")
	}
	sealed := read(t, backup)
	root, err := i.Site.Restore("chirproot", []byte(pw), sealed)
	ok(t, err)
	defer clear(root)
	pk, err := identity.Public(root)
	ok(t, err)
	if !bytes.Equal(pk, i.Root) {
		t.Fatal("root mismatch")
	}
	cmd := command(t, true, "", "invite")
	link, qr, found := strings.Cut(cmd, "\n")
	if !found || !strings.Contains(qr, "█") {
		t.Fatal("missing terminal QR")
	}
	u, err := url.Parse(link)
	ok(t, err)
	encode := base64.RawURLEncoding.EncodeToString
	if u.Scheme != "chirp" || u.Host != "connect" || u.Query().Get("v") != "6" || u.Query().Get("origin") != origin || u.Query().Get("sid") != encode(i.Site.SID[:]) || u.Query().Get("root") != encode(identity.Hash(pk)) {
		t.Fatal("wrong invite")
	}
	lk := read(t, "data/keys/livekit.keys")
	if len(lk) < 96 || !bytes.Contains(lk, []byte(": ")) {
		t.Fatal("missing LiveKit credentials")
	}
	for _, path := range []string{backup, "data/keys/livekit.keys", "data/keys/1/online.key"} {
		info, err := os.Stat(path)
		ok(t, err)
		if !privatefile.IsPrivate(path, info) {
			t.Fatal("exposed secret file", path)
		}
	}
	command(t, false, pw, "init", "--origin", origin)
	command(t, false, "incorrect root password", "rotate-online-key")
	if !bytes.Equal(read(t, backup), sealed) {
		t.Fatal("overwrote backup")
	}
	ok(t, os.Rename(backup, "offline"))
	first, err := authorization.Load(t.Context(), db)
	ok(t, err)
	if first.Instance.Generation != 1 || bytes.Equal(read(t, "data/keys/1/online.key"), root) {
		t.Fatal("root used online or wrong generation")
	}
	// Renewal also works if the previous online private key is unavailable.
	ok(t, os.Remove("data/keys/1/online.key"))
	command(t, true, pw, "rotate-online-key", "--root", "offline")
	ok(t, os.Remove("offline"))
	second, err := authorization.Load(t.Context(), db)
	ok(t, err)
	if second.Instance.Generation != 2 || bytes.Equal(first.Certificate.Leaf.RawSubjectPublicKeyInfo, second.Certificate.Leaf.RawSubjectPublicKeyInfo) || command(t, true, "", "invite") != cmd || !bytes.Equal(lk, read(t, "data/keys/livekit.keys")) {
		t.Fatal("rotation identity or key failure")
	}
	for _, dir := range []string{"data/keys/1", "data/keys/2"} {
		ca, err := x509.ParseCertificate(read(t, dir+"/root.der"))
		ok(t, err)
		leaf, err := x509.ParseCertificate(read(t, dir+"/online.der"))
		ok(t, err)
		ok(t, ca.CheckSignatureFrom(ca))
		ok(t, leaf.CheckSignatureFrom(ca))
		ok(t, leaf.VerifyHostname("chat.example.org"))
		if ca.SignatureAlgorithm != x509.MLDSA87 || leaf.SignatureAlgorithm != x509.MLDSA87 || !leaf.NotAfter.Equal(leaf.NotBefore.AddDate(1, 0, 0)) {
			t.Fatal("wrong certificate suite or validity")
		}
	}
	for _, name := range []string{"root.der", "online.der", "delegation.cose", "manifest.cose", "online.key"} {
		path := "data/keys/2/" + name
		good := read(t, path)
		bad := bytes.Clone(good)
		bad[len(bad)-1] ^= 1
		ok(t, os.WriteFile(path, bad, 0600))
		if _, err := authorization.Load(t.Context(), db); err == nil {
			t.Fatal("loaded corrupt " + name)
		}
		ok(t, os.WriteFile(path, good, 0600))
	}
}

func TestConsecutiveOnlineKeyRotations(t *testing.T) {
	t.Chdir(t.TempDir())
	const path = "data/chirp.db"
	const password = "temporary offline password"
	t.Setenv("CHIRP_DATABASE_PATH", path)
	command(t, true, password, "init", "--origin", "https://fixture.test")
	invite := command(t, true, "", "invite")
	backup := read(t, "server-root.chirproot")
	livekit := read(t, "data/keys/livekit.keys")
	var previousKey, previousDelegation []byte
	for g := int64(1); g <= 3; g++ {
		if g > 1 {
			command(t, true, password, "rotate-online-key")
			old := filepath.Join("data/keys", strconv.FormatInt(g-1, 10), "delegation.cose")
			if !bytes.Equal(read(t, old), previousDelegation) {
				t.Fatalf("previous public delegation changed at generation %d", g)
			}
		}
		db, err := store.Open(t.Context(), path)
		ok(t, err)
		server, err := authorization.Load(t.Context(), db)
		ok(t, db.Close())
		ok(t, err)
		public := server.Certificate.Leaf.RawSubjectPublicKeyInfo
		if server.Instance.Generation != g || bytes.Equal(public, previousKey) {
			t.Fatalf("expected a fresh online key at generation %d", g)
		}
		previousKey, previousDelegation = public, server.Public.Delegation
		if command(t, true, "", "invite") != invite || !bytes.Equal(read(t, "server-root.chirproot"), backup) ||
			!bytes.Equal(read(t, "data/keys/livekit.keys"), livekit) {
			t.Fatalf("site, backup or LiveKit credentials changed at generation %d", g)
		}
		files, err := filepath.Glob("data/keys/*/online.key")
		ok(t, err)
		if len(files) != 1 || files[0] != filepath.Join("data/keys", strconv.FormatInt(g, 10), "online.key") {
			t.Fatalf("unexpected private key paths at generation %d: %v", g, files)
		}
	}
}

func TestBootstrapRequiresLocalFingerprint(t *testing.T) {
	t.Chdir(t.TempDir())
	t.Setenv("CHIRP_DATABASE_PATH", "data/chirp.db")
	command(t, true, "offline test password", "init", "--origin", "https://fixture.test")
	db, err := store.Open(t.Context(), "data/chirp.db")
	ok(t, err)
	defer db.Close()
	i, err := db.Instance(t.Context())
	ok(t, err)
	random := func(n int) []byte { b := make([]byte, n); rand.Read(b); return b }
	seed := random(32)
	root, err := identity.Public(seed)
	ok(t, err)
	sig, err := identity.Public(random(32))
	ok(t, err)
	login, err := mlkem.NewDecapsulationKey1024(random(64))
	ok(t, err)
	peer, err := mlkem.NewDecapsulationKey1024(random(64))
	ok(t, err)
	account := [32]byte(random(32))
	cert, err := i.Site.Issue(account, root, nil, seed, [32]byte(random(32)), identity.DeviceKeys{Sig: sig, Login: login.EncapsulationKey().Bytes(), Peer: peer.EncapsulationKey().Bytes()})
	ok(t, err)
	r, err := db.Apply(t.Context(), i.Site, "register", store.Application{ID: strings.Repeat("a", 64), Account: account[:], Root: root, Cert: cert, Name: "First"})
	ok(t, err)
	args := []string{"admin", "bootstrap", "--request", r.ID}
	command(t, false, "wrong", args...)
	fp := hex.EncodeToString(identity.Hash(cert))
	if !strings.Contains(command(t, true, fp+"\n", args...), fp) {
		t.Fatal("fingerprint not displayed")
	}
	command(t, false, fp, args...)
}

func TestDemoCLIIsolationAndHandoff(t *testing.T) {
	t.Chdir(t.TempDir())
	const pw = "isolated demo offline password"
	const origin = "https://review.example.org"
	const path = "review/data/chirp.db"
	t.Setenv("CHIRP_DATABASE_PATH", path)
	t.Setenv("CHIRP_PUBLIC_ORIGIN", "https://unrelated.example.org")
	t.Setenv("CHIRP_LISTEN_ADDR", "invalid") // A broken guard must not hang this test.
	command(t, false, pw, "init-demo", "--out", "offline")
	command(t, false, pw, "init-demo", "--origin", origin)
	command(t, false, "short", "init-demo", "--origin", origin, "--out", "offline")
	command(t, false, pw, "init-demo", "--origin", origin, "--out", "review/data/private")
	ok(t, os.Mkdir("existing", 0700))
	command(t, false, pw, "init-demo", "--origin", origin, "--out", "existing")
	args := []string{"init-demo", "--origin", origin, "--out", "offline"}
	msg := command(t, true, pw, args...)
	link, _, _ := strings.Cut(command(t, true, "", "invite"), "\n")
	u, err := url.Parse(link)
	ok(t, err)
	if len(u.Query()) != 4 || u.Query().Get("origin") != origin {
		t.Fatal("demo does not use the ordinary pinned connection code")
	}
	const marker = "review/data/keys/demo-recovery"
	for _, file := range []string{marker, "offline/server-root.chirproot", "offline/Chirp-Demo.zip", "offline/Chirp-App-Review.txt"} {
		info, err := os.Lstat(file)
		ok(t, err)
		if !privatefile.IsPrivate(file, info) {
			t.Error("unsafe file", file)
		}
	}
	notes := string(read(t, "offline/Chirp-App-Review.txt"))
	if !strings.Contains(notes, link) || len(notes) > 4000 || strings.Contains(notes+msg, pw) {
		t.Fatal("wrong review notes or exposed root password")
	}
	policy := read(t, marker)
	if strings.Contains(msg, link) || !bytes.HasPrefix(policy, []byte(link+"\n")) {
		t.Fatal("unexpected demo output")
	}
	credentials := regexp.MustCompile(`(?m)^Password +([A-Z2-7]{26,})$`).FindAllStringSubmatch(notes, -1)
	if len(credentials) != 3 || credentials[0][1] == credentials[1][1] || credentials[0][1] == credentials[2][1] || credentials[1][1] == credentials[2][1] {
		t.Fatal("expected three independent passwords")
	}
	for _, match := range credentials {
		for _, content := range [][]byte{[]byte(msg), policy, read(t, path), read(t, "offline/Chirp-Demo.zip")} {
			if bytes.Contains(content, []byte(match[1])) {
				t.Fatal("demo password outside the offline instructions")
			}
		}
	}
	command(t, false, pw, "init-demo", "--origin", origin, "--out", "another")
	assertStartupError := func(want string, args ...string) {
		t.Helper()
		if err := run(args, strings.NewReader(""), io.Discard); err == nil || !strings.Contains(err.Error(), want) {
			t.Fatalf("%v: expected %q, got %v", args, want, err)
		}
	}
	assertStartupError("requires serve --demo", "serve")
	db, err := store.Open(t.Context(), path)
	ok(t, err)
	ok(t, authorization.ConfigureDemo(t.Context(), db, true))
	ok(t, db.Close())
	// The invite and administrator are unchanged. A validly formatted
	// replacement of only the second fingerprint must also fail closed.
	edited := bytes.Clone(policy)
	copy(edited[len(link)+1+97:], strings.Repeat("a", 96))
	ok(t, os.WriteFile(marker, edited, 0600))
	assertStartupError("invalid demo recovery signature", "serve", "--demo")
	t.Setenv("CHIRP_DATABASE_PATH", "ordinary/chirp.db")
	command(t, true, pw, "init", "--origin", origin)
	ordinary := command(t, true, "", "invite")
	command(t, false, pw, "init-demo", "--origin", origin, "--out", "another")
	assertStartupError("demo-recovery", "serve", "--demo")
	// Same hostname, different SID and root. An unclaimed normal site
	// cannot be converted by copying a demo policy or passing a switch.
	f, err := privatefile.Create("ordinary/keys/demo-recovery")
	ok(t, err)
	_, err = f.Write(policy)
	ok(t, err)
	ok(t, f.Close())
	assertStartupError("does not match", "serve", "--demo")
	if command(t, true, "", "invite") != ordinary || strings.HasPrefix(ordinary, link) {
		t.Fatal("changed the ordinary site")
	}
}
