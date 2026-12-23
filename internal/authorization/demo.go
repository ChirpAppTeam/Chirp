package authorization

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/mldsa"
	"crypto/rand"
	"crypto/sha512"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/privatefile"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

const demoFile = "demo-recovery"
const demoContext = "Chirp demo recovery policy v1"

// InitDemo only runs instead of Init, never as an upgrade of an initialized
// site. Neither the live database nor its key directory gets a user secret.
func InitDemo(ctx context.Context, path, origin, output string, password []byte) (result error) {
	if _, err := (identity.Site{Origin: origin}).ExporterContext(); err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return err
	}
	entries, err := os.ReadDir(filepath.Dir(path))
	if err != nil {
		return err
	}
	if len(entries) != 0 {
		return errors.New("init-demo requires a new, empty data directory")
	}
	output, err = filepath.Abs(output)
	if err != nil {
		return err
	}
	parent, err := filepath.EvalSymlinks(filepath.Dir(output))
	if err != nil {
		return err
	}
	data, err := filepath.Abs(filepath.Dir(path))
	if err != nil {
		return err
	}
	data, err = filepath.EvalSymlinks(data)
	if err != nil {
		return err
	}
	rel, err := filepath.Rel(data, filepath.Join(parent, filepath.Base(output)))
	if err != nil || filepath.IsLocal(rel) {
		return errors.New("demo output must be outside the data directory")
	}
	if err = os.Mkdir(output, 0700); err != nil {
		return err
	}
	// Exclusive creation prevents ever opening a pre-existing database,
	// including an ordinary site still waiting for its first administrator.
	f, err := privatefile.Create(path)
	if err != nil {
		return err
	}
	if err = f.Close(); err != nil {
		return err
	}
	db, err := store.Open(ctx, path)
	if err != nil {
		return err
	}
	defer func() { result = errors.Join(result, db.Close()) }()
	backupPath := filepath.Join(output, "server-root.chirproot")
	i, err := Init(ctx, db, origin, backupPath, password)
	if err != nil {
		return err
	}

	var accounts [3]store.DemoAccount
	var passwords [3]string
	var archive bytes.Buffer
	z := zip.NewWriter(&archive)
	link := Invite(i)
	var policy bytes.Buffer
	policy.WriteString(link)
	for j, name := range [...]string{"Robin", "Wren", "Finch"} {
		passwords[j] = rand.Text()
		account, backup, err := demoBackup(i.Site, name, []byte(passwords[j]))
		if err != nil {
			return err
		}
		accounts[j] = account
		fmt.Fprintf(&policy, "\n%x", identity.Hash(account.Root))
		entry, err := z.Create(name + ".chirpkey")
		if err != nil {
			return err
		}
		if _, err = entry.Write(backup); err != nil {
			return err
		}
	}
	if err = z.Close(); err != nil {
		return err
	}
	if err = writeNew(filepath.Join(output, "Chirp-Demo.zip"), archive.Bytes()); err != nil {
		return err
	}
	pin := base64.RawURLEncoding.EncodeToString(identity.Hash(i.Root))
	notes := fmt.Sprintf(reviewText, passwords[0], link, origin, pin, passwords[1], passwords[2])
	if err = writeNew(filepath.Join(output, "Chirp-App-Review.txt"), []byte(notes)); err != nil {
		return err
	}
	if err = syncDir(output); err != nil {
		return err
	}
	if err = syncDir(parent); err != nil {
		return err
	}
	signature, err := signDemoPolicy(i, backupPath, password, policy.Bytes())
	if err != nil {
		return err
	}
	policy.WriteString("\n\n")
	policy.Write(signature)
	// Publish the marker before seeding. Until the transaction succeeds
	// neither ordinary nor demo serving will accept this marked site.
	if err = writeNew(filepath.Join(keys(db), demoFile), policy.Bytes()); err != nil {
		return err
	}
	if err = syncDir(keys(db)); err != nil {
		return err
	}
	return db.SeedDemo(ctx, i, accounts)
}

// Read back the new offline backup during initialization. Even with the
// public invitation and all public account roots, a service operator cannot
// silently expand this list with an edit to the online key directory.
func signDemoPolicy(i store.Instance, path string, password, policy []byte) ([]byte, error) {
	backup, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	seed, err := i.Site.Restore("chirproot", password, backup)
	if err != nil {
		return nil, err
	}
	defer clear(seed)
	key, err := mldsa.NewPrivateKey(mldsa.MLDSA87(), seed)
	if err != nil || !bytes.Equal(key.PublicKey().Bytes(), i.Root) {
		return nil, identity.ErrInvalid
	}
	return key.Sign(rand.Reader, policy, &mldsa.Options{Context: demoContext})
}

func demoBackup(site identity.Site, name string, password []byte) (store.DemoAccount, []byte, error) {
	secret := random(96) // root seed, sync key, account ID
	defer clear(secret)
	root, err := identity.Public(secret[:32])
	if err != nil {
		return store.DemoAccount{}, nil, err
	}
	backup, err := site.Backup("chirpkey", password, secret)
	return store.DemoAccount{Name: name, ID: [32]byte(secret[64:]), Root: root}, backup, err
}

// ConfigureDemo runs before the gateway accepts connections. Both a local
// opt-in and the site-specific file from init-demo are required.
func ConfigureDemo(ctx context.Context, db *store.Store, enabled bool) error {
	path := filepath.Join(keys(db), demoFile)
	info, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) && !enabled {
		return nil
	}
	if err != nil {
		return err
	}
	if !enabled {
		return errors.New("isolated demo site requires serve --demo")
	}
	if !privatefile.IsPrivate(path, info) || info.Size() > 8192 {
		return errors.New("unsafe demo recovery file")
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	i, err := db.Instance(ctx)
	if err != nil {
		return err
	}
	body, signature, found := bytes.Cut(raw, []byte("\n\n"))
	var roots store.DemoRoots
	lines := strings.Split(string(body), "\n")
	if !found || len(lines) != len(roots)+1 || lines[0] != Invite(i) {
		return errors.New("demo recovery file does not match this site")
	}
	pk, err := mldsa.NewPublicKey(mldsa.MLDSA87(), i.Root)
	if err != nil || mldsa.Verify(pk, body, signature, &mldsa.Options{Context: demoContext}) != nil {
		return errors.New("invalid demo recovery signature")
	}
	for j, line := range lines[1:] {
		digest, err := hex.DecodeString(line)
		if err != nil || len(digest) != sha512.Size384 {
			return errors.New("invalid demo root fingerprint")
		}
		copy(roots[j][:], digest)
	}
	return db.EnableDemoRecovery(ctx, i.Site, roots)
}

const reviewText = `App Review Information
Sign-in required
Username    Robin
Password    %s
Attachment  Chirp-Demo.zip

Notes
Chirp is a free voice-room app for private groups with self-hosted servers. This isolated server runs the regular service with LiveKit for media. These shared test accounts do not expire. Please use sample data only.

1. Unzip Chirp-Demo.zip. In Chirp, paste the entire line below into Server connection code and click Check Connection Code.

%s

2. Verify the server and root fingerprint below, then click Confirm and Connect.

%s
%s

3. Choose Recover account. Chirp uses device keys, so there is no username field. For Robin (administrator), enter the password from Sign-in Information. Click Choose recovery file, select Robin.chirpkey and click Submit Recovery Request. Authenticate locally on the Mac when prompted.

4. This server approves recovery automatically for the three supplied accounts only. You do not need to contact anyone. Click Sign In and confirm. If needed, click Check Status first. On the same Mac, use the saved identity next time. To switch accounts, sign out, select Switch Server or Account, reconnect and expand Other sign-in options.

5. Open Rooms and join the default room. Joining turns on the microphone if permission is granted. To test two-way voice, device verification, messages and files, repeat steps 1-4 on another Mac with Wren and join the same room. Each account supports one session at a time. New arrivals cannot see earlier messages.

Wren (member)    Wren.chirpkey
Password    %s

6. As Robin, open Administration to manage rooms, members and requests. New registrations require manual approval there. To test permanent deletion after signing in as Robin, switch to Finch and open Account & Settings > Delete Account. The last administrator cannot be deleted.

Finch (member for deletion)    Finch.chirpkey
Password    %s
`
