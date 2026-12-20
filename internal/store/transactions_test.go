package store

import (
	"bytes"
	"crypto/mlkem"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"slices"
	"sync"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
)

func requireOK(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func secret(n int) []byte { b := make([]byte, n); rand.Read(b); return b }

type accountFixture struct {
	site       identity.Site
	device     identity.Device
	login      *mlkem.DecapsulationKey1024
	signing    []byte
	root, cert []byte
}

func newAccount(t *testing.T, site identity.Site) accountFixture {
	t.Helper()
	rootSeed := secret(32)
	root, err := identity.Public(rootSeed)
	requireOK(t, err)
	signer := secret(32)
	sig, err := identity.Public(signer)
	requireOK(t, err)
	login, err := mlkem.NewDecapsulationKey1024(secret(64))
	requireOK(t, err)
	peer, err := mlkem.NewDecapsulationKey1024(secret(64))
	requireOK(t, err)
	account := [32]byte(secret(32))
	cert, err := site.Issue(account, root, nil, rootSeed, [32]byte(secret(32)), identity.DeviceKeys{Sig: sig, Login: login.EncapsulationKey().Bytes(), Peer: peer.EncapsulationKey().Bytes()})
	requireOK(t, err)
	d, err := site.VerifyChain(account, root, [][]byte{cert})
	requireOK(t, err)
	return accountFixture{site, d, login, signer, root, cert}
}

func (f accountFixture) application(name string) Application {
	return Application{ID: randomID("", 32), Account: f.device.Account[:], Root: f.root, Cert: f.cert, Name: name}
}

func firstRequest(t *testing.T, s *Store) (accountFixture, Request) {
	t.Helper()
	ctx := t.Context()
	site := identity.Site{SID: [32]byte(secret(32)), Origin: "https://test.example"}
	serverRoot, err := identity.Public(secret(32))
	requireOK(t, err)
	requireOK(t, s.Publish(ctx, Instance{site, serverRoot, 1}))
	f := newAccount(t, site)
	r, err := s.Apply(ctx, site, "register", f.application("Robin"))
	requireOK(t, err)
	return f, r
}

func registered(t *testing.T, s *Store) accountFixture {
	t.Helper()
	ctx := t.Context()
	f, r := firstRequest(t, s)
	// Abort after the member and key registry writes. Even the bootstrap gate
	// must roll back, so the same fingerprint can be approved on retry.
	_, err := s.db.Exec("CREATE TRIGGER fail_enroll BEFORE INSERT ON devices BEGIN SELECT RAISE(ABORT,'disk failure'); END")
	requireOK(t, err)
	if s.Bootstrap(ctx, f.site, r.ID, r.Fingerprint) == nil {
		t.Fatal("enrollment unexpectedly committed")
	}
	_, err = s.db.Exec("DROP TRIGGER fail_enroll")
	requireOK(t, err)
	return approveFirst(t, s, f, r)
}

func approveFirst(t *testing.T, s *Store, f accountFixture, r Request) accountFixture {
	t.Helper()
	ctx := t.Context()
	requireOK(t, s.Bootstrap(ctx, f.site, r.ID, r.Fingerprint))
	p, mac := f.proof(t, s, true)
	requireOK(t, s.FinishActivation(ctx, "activation", p, mac))
	f.signIn(t, s, "original")
	return f
}

func (f accountFixture) proof(t *testing.T, s *Store, activation bool) (*LoginProof, []byte) {
	t.Helper()
	binding := secret(48)
	ct, p, err := s.Challenge(t.Context(), Instance{Site: f.site, Generation: 1}, f.device.Account[:], f.device.ID[:], binding, activation)
	requireOK(t, err)
	k, err := f.login.Decapsulate(ct)
	requireOK(t, err)
	mac, err := f.device.LoginMAC(k, binding)
	requireOK(t, err)
	return p, mac
}

func (f accountFixture) signIn(t *testing.T, s *Store, login string) {
	t.Helper()
	p, mac := f.proof(t, s, false)
	marker, err := s.FinishLogin(t.Context(), login, p, mac, LoginCondition{})
	requireOK(t, err)
	if len(marker) != 32 {
		t.Fatal("missing login continuity marker")
	}
}

func seedAdmission(t *testing.T, s *Store) {
	t.Helper()
	_, err := s.db.Exec(`INSERT INTO room_admissions SELECT id,login_id,'current','friends',1,unixepoch()+60 FROM members;
 INSERT INTO room_join_reservations SELECT id,login_id,'friends','candidate',2,0,unixepoch()+60 FROM members`)
	requireOK(t, err)
}

func counts(t *testing.T, s *Store, live, reserved, cleanup, revoked int) {
	t.Helper()
	var a, b, c, d int
	requireOK(t, s.db.QueryRow(`SELECT (SELECT count(*) FROM room_admissions),(SELECT count(*) FROM room_join_reservations),
 (SELECT count(*) FROM session_cleanup WHERE entry_id='current' AND login_id='original'),(SELECT count(*) FROM revocations)`).Scan(&a, &b, &c, &d))
	if a != live || b != reserved || c != cleanup || d != revoked {
		t.Fatalf("admissions=%d reservations=%d cleanup=%d revoked=%d", a, b, c, d)
	}
}

func TestAdminBanAndCleanupCommitTogether(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	f := registered(t, s)
	pairSecond(t, s, f)
	seedAdmission(t, s)
	pending, mac := f.proof(t, s, false)
	id := hex.EncodeToString(f.device.Account[:])
	var err error
	_, err = s.db.Exec("CREATE TRIGGER fail_queue BEFORE INSERT ON session_cleanup BEGIN SELECT RAISE(ABORT,'disk failure'); END")
	requireOK(t, err)
	if s.Ban(ctx, "original", id, f.device.ID[:]) == nil {
		t.Fatal("revocation committed without cleanup")
	}
	counts(t, s, 1, 1, 0, 0)
	m, err := s.Current(ctx, "original")
	requireOK(t, err)
	before, err := s.Status(ctx, "original", m.ID, m.Device)
	requireOK(t, err)
	if before.Revision != 2 || before.DeviceRevoked {
		t.Fatal("rollback leaked a new revision")
	}
	_, err = s.db.Exec("DROP TRIGGER fail_queue")
	requireOK(t, err)
	requireOK(t, s.Ban(ctx, "original", id, f.device.ID[:]))
	counts(t, s, 0, 0, 1, 1)
	if _, err = s.Current(ctx, "original"); !errors.Is(err, ErrDenied) {
		t.Fatal("revoked session survived", err)
	}
	if _, err = s.FinishLogin(ctx, "later", pending, mac, LoginCondition{}); !errors.Is(err, ErrDenied) {
		t.Fatal("stale proof survived revocation", err)
	}
	for _, q := range []string{"DELETE FROM revocations", "UPDATE revocations SET statement=NULL"} {
		if _, err = s.db.Exec(q); err == nil {
			t.Fatal("rewrote permanent event")
		}
	}
	reopened, err := Open(ctx, s.Path())
	requireOK(t, err)
	defer reopened.Close()
	counts(t, reopened, 0, 0, 1, 1)
	if _, _, err = reopened.Challenge(ctx, Instance{Site: f.site, Generation: 1}, f.device.Account[:], m.Device, secret(48), false); !errors.Is(err, ErrDenied) {
		t.Fatal("restart lost revocation", err)
	}
}

func TestConcurrentTakeoverAndSyncCASAcrossPools(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	f := registered(t, s)
	seedAdmission(t, s)
	other, err := Open(ctx, s.Path())
	requireOK(t, err)
	defer other.Close()
	const n = 12
	var group sync.WaitGroup
	start := make(chan struct{})
	for j := range n {
		db := []*Store{s, other}[j%2]
		p, mac := f.proof(t, db, false)
		group.Go(func() {
			<-start
			if _, err := db.FinishLogin(ctx, fmt.Sprint(j), p, mac, LoginCondition{}); err != nil {
				t.Error(err)
			}
		})
	}
	close(start)
	group.Wait()
	counts(t, s, 0, 0, 1, 0)
	requireOK(t, s.Disconnect(ctx, "original"))
	winner := ""
	for j := range n {
		m, err := s.Current(ctx, fmt.Sprint(j))
		if errors.Is(err, ErrDenied) {
			continue
		}
		requireOK(t, err)
		if winner != "" || m.ID != hex.EncodeToString(f.device.Account[:]) {
			t.Fatal("multiple active logins")
		}
		winner = m.LoginID
	}
	if winner == "" {
		t.Fatal("no active login")
	}
	accepted := make(chan []byte, n)
	for j := range n {
		db := []*Store{s, other}[j%2]
		group.Go(func() {
			data := secret(64)
			v, err := db.Sync(ctx, winner, &Sync{Version: 0, Sealed: data})
			if errors.Is(err, ErrConflict) {
				return
			}
			if err != nil || v.Version != 1 {
				t.Errorf("sync write: %v", err)
				return
			}
			accepted <- data
		})
	}
	group.Wait()
	close(accepted)
	v, err := s.Sync(ctx, winner, nil)
	requireOK(t, err)
	if len(accepted) != 1 || v.Version != 1 || !bytes.Equal(v.Sealed, <-accepted) {
		t.Fatal("lost CAS update")
	}
	if _, err = other.Sync(ctx, "original", nil); !errors.Is(err, ErrDenied) {
		t.Fatal("old login read sync")
	}
}

func TestWriterWaitsWhileReadersSeeCommittedLogin(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	registered(t, s)
	tx, err := s.beginWrite(ctx)
	requireOK(t, err)
	defer tx.Rollback()
	_, err = tx.Exec("UPDATE members SET login_id='',login_device=NULL")
	requireOK(t, err)
	m, err := s.Current(ctx, "original")
	requireOK(t, err)
	done := make(chan error, 1)
	go func() { _, err := s.UpdateOwnDisplayName(ctx, m, "stale"); done <- err }()
	requireOK(t, tx.Commit())
	if err = <-done; !errors.Is(err, ErrProfileSessionChanged) {
		t.Fatal("stale write", err)
	}
}

func TestExpiredOrPreRotationProofCannotTakeOver(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	f := registered(t, s)
	p, mac := f.proof(t, s, false)
	p.until = time.Now().Add(-time.Second)
	if _, err := s.FinishLogin(ctx, "expired", p, mac, LoginCondition{}); !errors.Is(err, ErrDenied) {
		t.Fatal("expired proof", err)
	}
	if _, err := s.Current(ctx, "original"); err != nil {
		t.Fatal("failed login interrupted current login", err)
	}
	p, mac = f.proof(t, s, false)
	i, err := s.Instance(ctx)
	requireOK(t, err)
	i.Generation++
	requireOK(t, s.Publish(ctx, i))
	if _, err = s.FinishLogin(ctx, "stale", p, mac, LoginCondition{}); !errors.Is(err, ErrDenied) {
		t.Fatal("pre-rotation proof", err)
	}
	if _, err = s.Current(ctx, "original"); !errors.Is(err, ErrDenied) {
		t.Fatal("pre-rotation session", err)
	}
}

func pairSecond(t *testing.T, s *Store, first accountFixture) accountFixture {
	t.Helper()
	signer := secret(32)
	sig, err := identity.Public(signer)
	requireOK(t, err)
	login, err := mlkem.NewDecapsulationKey1024(secret(64))
	requireOK(t, err)
	peer, err := mlkem.NewDecapsulationKey1024(secret(64))
	requireOK(t, err)
	cert, err := first.site.Issue(first.device.Account, first.root, [][]byte{first.cert}, first.signing, [32]byte(secret(32)), identity.DeviceKeys{Sig: sig, Login: login.EncapsulationKey().Bytes(), Peer: peer.EncapsulationKey().Bytes()})
	requireOK(t, err)
	claim, err := s.Pair(t.Context(), first.site, "original", cert, secret(60))
	requireOK(t, err)
	pair, err := s.Pickup(t.Context(), claim)
	requireOK(t, err)
	d, err := first.site.VerifyChain(first.device.Account, pair.Root, pair.Chain)
	requireOK(t, err)
	return accountFixture{first.site, d, login, signer, first.root, cert}
}

func TestLoginContinuitySurvivesTransportLossButNotReplacementOrLogout(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	first := registered(t, s)
	second := pairSecond(t, s, first)
	login := func(f accountFixture, id string, previous []byte) []byte {
		t.Helper()
		p, mac := f.proof(t, s, false)
		marker, err := s.FinishLogin(ctx, id, p, mac, LoginCondition{Previous: previous})
		requireOK(t, err)
		if len(marker) != 32 || (previous != nil && !bytes.Equal(previous, marker)) {
			t.Fatal("missing or changed continuity marker")
		}
		return marker
	}
	denied := func(f accountFixture, marker []byte) {
		t.Helper()
		p, mac := f.proof(t, s, false)
		if _, err := s.FinishLogin(ctx, "stale", p, mac, LoginCondition{Previous: marker}); !errors.Is(err, ErrDenied) {
			t.Fatal("expected reconnect denial", err)
		}
	}
	marker := login(first, "phone", nil)
	requireOK(t, s.Disconnect(ctx, "phone"))
	login(first, "awake", marker)
	login(first, "retry", marker) // lost reply, old tunnel still open
	requireOK(t, s.Disconnect(ctx, "awake"))
	denied(second, marker)
	p, _ := first.proof(t, s, false)
	if _, err := s.FinishLogin(ctx, "unproved", p, secret(48), LoginCondition{Previous: marker}); !errors.Is(err, ErrDenied) {
		t.Fatal("marker bypassed fresh login proof", err)
	}
	pending, mac := first.proof(t, s, false)
	newer := login(second, "mac", nil)
	if _, err := s.FinishLogin(ctx, "late", pending, mac, LoginCondition{Previous: marker}); !errors.Is(err, ErrDenied) || errors.Is(err, ErrLoginExpired) {
		t.Fatal("delayed reconnect displaced a newer login", err)
	}
	_, err := s.Current(ctx, "mac")
	requireOK(t, err)
	requireOK(t, s.Disconnect(ctx, "mac"))
	denied(first, marker)
	login(second, "mac-again", newer)
	requireOK(t, s.Logout(ctx, "mac-again"))
	p, mac = second.proof(t, s, false)
	if _, err := s.FinishLogin(ctx, "expired", p, mac, LoginCondition{Previous: newer}); !errors.Is(err, ErrLoginExpired) {
		t.Fatal("expected a fresh unlock after loss of the login record", err)
	}
}

func TestUnlockedRecoveryCannotDisplaceALaterLogin(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	phone := registered(t, s)
	other := pairSecond(t, s, phone)
	requireOK(t, s.Logout(ctx, "original"))
	idle := LoginCondition{OnlyIfIdle: true}
	// Neither an invalid proof nor ambiguous conditions can learn that
	// the server forgot the login, or acquire a fresh one.
	for _, condition := range []LoginCondition{idle, {Previous: secret(32)}, {OnlyIfIdle: true, Previous: secret(32)}} {
		p, _ := phone.proof(t, s, false)
		if _, err := s.FinishLogin(ctx, "unproved", p, secret(48), condition); err != ErrDenied {
			t.Fatal("unexpected result for invalid proof", err)
		}
	}
	for _, condition := range []LoginCondition{{Previous: secret(31)}, {OnlyIfIdle: true, Previous: secret(32)}} {
		p, mac := phone.proof(t, s, false)
		if _, err := s.FinishLogin(ctx, "invalid", p, mac, condition); err != ErrDenied {
			t.Fatal("unexpected result for invalid condition", err)
		}
	}
	p, mac := phone.proof(t, s, false)
	pending, pendingMAC := phone.proof(t, s, false)
	first, err := s.FinishLogin(ctx, "unlocked", p, mac, idle)
	requireOK(t, err)
	if len(first) != 32 {
		t.Fatal("missing new continuity marker")
	}
	p, mac = other.proof(t, s, false)
	_, err = s.FinishLogin(ctx, "other", p, mac, LoginCondition{})
	requireOK(t, err)
	if _, err := s.FinishLogin(ctx, "late", pending, pendingMAC, idle); !errors.Is(err, ErrDenied) {
		t.Fatal("delayed unlock displaced a newer login", err)
	}
	_, err = s.Current(ctx, "other")
	requireOK(t, err)
	requireOK(t, s.Disconnect(ctx, "other"))
	p, mac = phone.proof(t, s, false)
	if _, err := s.FinishLogin(ctx, "late", p, mac, idle); !errors.Is(err, ErrDenied) {
		t.Fatal("disconnected newer login must still win", err)
	}
}

func TestPairedDeviceRevokesPreviousLogin(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	first := registered(t, s)
	second := pairSecond(t, s, first)
	seedAdmission(t, s)
	self, err := first.device.Revoke(first.signing, first.device)
	requireOK(t, err)
	if err = s.Revoke(ctx, first.site, "original", first.device.ID[:], self); !errors.Is(err, ErrDenied) {
		t.Fatal("self revocation", err)
	}
	counts(t, s, 1, 1, 0, 0)
	pending, oldMAC := first.proof(t, s, false)
	second.signIn(t, s, "second")
	counts(t, s, 0, 0, 1, 0)
	wire, err := second.device.Revoke(second.signing, first.device)
	requireOK(t, err)
	requireOK(t, s.Revoke(ctx, first.site, "second", first.device.ID[:], wire))
	counts(t, s, 0, 0, 1, 1)
	if _, err = s.FinishLogin(ctx, "again", pending, oldMAC, LoginCondition{}); !errors.Is(err, ErrDenied) {
		t.Fatal("old proof accepted", err)
	}
	m, err := s.Current(ctx, "second")
	requireOK(t, err)
	d, err := s.Status(ctx, "second", m.ID, first.device.ID[:])
	requireOK(t, err)
	if !d.DeviceRevoked || !bytes.Equal(d.Revocation, wire) || d.Revision != 3 {
		t.Fatal("missing signed revocation")
	}
	if err = s.Ban(ctx, "second", m.ID, m.Device); !errors.Is(err, ErrDenied) {
		t.Fatal("last unrevoked device", err)
	}
}

func TestRevocationSurvivesReopenAndRotation(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	parent := registered(t, s)
	child := pairSecond(t, s, parent)
	child.signIn(t, s, "child")
	statement, err := child.device.Revoke(child.signing, parent.device)
	requireOK(t, err)
	requireOK(t, s.Revoke(ctx, parent.site, "child", parent.device.ID[:], statement))
	instance, err := s.Instance(ctx)
	requireOK(t, err)
	instance.Generation++
	requireOK(t, s.Publish(ctx, instance))
	requireOK(t, s.Close())

	db, err := Open(ctx, s.Path())
	requireOK(t, err)
	defer db.Close()
	// The enrolled child can still log in using its original chain.
	binding := secret(48)
	ct, proof, err := db.Challenge(ctx, instance, child.device.Account[:], child.device.ID[:], binding, false)
	requireOK(t, err)
	k, err := child.login.Decapsulate(ct)
	requireOK(t, err)
	response, err := child.device.LoginMAC(k, binding)
	requireOK(t, err)
	_, err = db.FinishLogin(ctx, "reconnected", proof, response, LoginCondition{})
	requireOK(t, err)
	id := hex.EncodeToString(parent.device.Account[:])
	old, err := db.Status(ctx, "reconnected", id, parent.device.ID[:])
	requireOK(t, err)
	current, err := db.Status(ctx, "reconnected", id, child.device.ID[:])
	requireOK(t, err)
	if !old.DeviceRevoked || !bytes.Equal(old.Revocation, statement) || current.DeviceRevoked || current.AccountBanned ||
		old.Revision != current.Revision || !slices.EqualFunc(old.SignerChain, current.Chain, bytes.Equal) {
		t.Fatal("revocation, signer chain or child authorization changed")
	}
}

func TestLastAdministratorCannotBeLockedOut(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	f := registered(t, s)
	seedAdmission(t, s)
	id := hex.EncodeToString(f.device.Account[:])
	// None of these rows may keep the server administrable.
	for _, flags := range [][3]int{{0, 1, 1}, {1, 0, 1}, {1, 1, 0}, {1, 1, 1}} {
		account := newAccount(t, f.site)
		other := hex.EncodeToString(account.device.Account[:])
		_, err := s.db.Exec("INSERT INTO members(id,root,display_name,display_name_key,enabled,active,is_admin) VALUES(?,?,?,?,?,?,?)", other, account.root, other, other, flags[0], flags[1], flags[2])
		requireOK(t, err)
		if flags != [3]int{1, 1, 1} {
			_, err = s.db.Exec("INSERT INTO devices(member_id,id,cert,login_key) VALUES(?,?,?,?)", other, account.device.ID[:], account.cert, account.login.EncapsulationKey().Bytes())
			requireOK(t, err)
		}
	}
	for _, target := range [][]byte{nil, f.device.ID[:]} {
		if err := s.Ban(ctx, "original", id, target); !errors.Is(err, ErrDenied) {
			t.Fatal("last administrator ban", err)
		}
		counts(t, s, 1, 1, 0, 0)
		_, err := s.Current(ctx, "original")
		requireOK(t, err)
		d, err := s.Status(ctx, "original", id, f.device.ID[:])
		requireOK(t, err)
		if d.Revision != 1 || d.AccountBanned || d.DeviceRevoked {
			t.Fatal("denied ban changed status")
		}
	}
}

func TestConcurrentAdminBansLeaveOneUsableDevice(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	a := registered(t, s)
	b := pairSecond(t, s, a)
	other, err := Open(ctx, s.Path())
	requireOK(t, err)
	defer other.Close()
	id := hex.EncodeToString(a.device.Account[:])
	start := make(chan struct{})
	results := make(chan error, 2)
	go func() { <-start; results <- s.Ban(ctx, "original", id, a.device.ID[:]) }()
	go func() { <-start; results <- other.Ban(ctx, "original", id, b.device.ID[:]) }()
	close(start)
	x, y := <-results, <-results
	if !(x == nil && errors.Is(y, ErrDenied) || y == nil && errors.Is(x, ErrDenied)) {
		t.Fatalf("concurrent bans: %v / %v", x, y)
	}
	var n int
	requireOK(t, s.db.QueryRow("SELECT count(*) FROM devices d WHERE NOT EXISTS(SELECT 1 FROM revocations r WHERE r.device=d.id)").Scan(&n))
	if n != 1 {
		t.Fatal("remaining devices", n)
	}
}

func TestSessionCancellationTracksExactEntry(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	first := registered(t, s)
	second := pairSecond(t, s, first)
	m, err := s.Current(ctx, "original")
	requireOK(t, err)
	entry := hex.EncodeToString(secret(32))
	_, err = s.db.Exec("INSERT INTO room_admissions VALUES(?,?,?,'friends',1,unixepoch()+60)", m.ID, m.LoginID, entry)
	requireOK(t, err)
	login, stop, err := s.WatchSession(ctx, m, "", "")
	requireOK(t, err)
	defer stop()
	room, leave, err := s.WatchSession(login, m, "friends", entry)
	requireOK(t, err)
	defer leave()
	// Removing another device must not interrupt either stream.
	wire, err := first.device.Revoke(first.signing, second.device)
	requireOK(t, err)
	requireOK(t, s.Revoke(ctx, first.site, m.LoginID, second.device.ID[:], wire))
	if err = s.RemoveAdmission(ctx, "stale", m, "friends", entry); !errors.Is(err, ErrDenied) {
		t.Fatal("unauthorized kick", err)
	}
	if err = s.RemoveAdmission(ctx, m.LoginID, m, "friends", hex.EncodeToString(secret(32))); !errors.Is(err, ErrNotFound) {
		t.Fatal("stale kick", err)
	}
	if room.Err() != nil || login.Err() != nil {
		t.Fatal("unrelated removal interrupted the call")
	}
	requireOK(t, s.RemoveAdmission(ctx, m.LoginID, m, "friends", entry))
	select {
	case <-room.Done():
	case <-time.After(2 * time.Second):
		t.Fatal("kick waited for polling")
	}
	if login.Err() != nil {
		t.Fatal("kick ended the login")
	}
	_, err = s.Current(ctx, m.LoginID)
	requireOK(t, err)
	var queued int
	requireOK(t, s.db.QueryRow("SELECT count(*) FROM session_cleanup WHERE login_id=? AND entry_id=?", m.LoginID, entry).Scan(&queued))
	if queued != 1 {
		t.Fatal("missing exact cleanup")
	}
	if _, stop, err := s.WatchSession(ctx, m, "friends", entry); !errors.Is(err, ErrAdmissionChanged) {
		if stop != nil {
			stop()
		}
		t.Fatal("subscribed after kick", err)
	}
	requireOK(t, s.Disconnect(ctx, m.LoginID))
	select {
	case <-login.Done():
	case <-time.After(2 * time.Second):
		t.Fatal("disconnect waited for polling")
	}
}

func TestStreamEndsAtAdmissionExpiry(t *testing.T) {
	s := openTestStore(t)
	registered(t, s)
	m, err := s.Current(t.Context(), "original")
	requireOK(t, err)
	entry := hex.EncodeToString(secret(32))
	_, err = s.db.Exec("INSERT INTO room_admissions VALUES(?,?,?,'friends',1,unixepoch()+2)", m.ID, m.LoginID, entry)
	requireOK(t, err)
	ctx, cancel, err := s.WatchSession(t.Context(), m, "friends", entry)
	requireOK(t, err)
	defer cancel()
	select {
	case <-ctx.Done():
	case <-time.After(4 * time.Second):
		t.Fatal("expired entry remained live")
	}
	if _, err = s.StreamAdmission(t.Context(), m, "friends", entry); !errors.Is(err, ErrAdmissionChanged) {
		t.Fatal("premature cancellation", err)
	}
}

func TestBanCanLeaveAnotherActivatedAdministrator(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	first := registered(t, s)
	other := newAccount(t, first.site)
	r, err := s.Apply(ctx, first.site, "register", other.application("other"))
	requireOK(t, err)
	requireOK(t, s.Decide(ctx, first.site, "original", r.ID, r.Fingerprint, true))
	otherID := hex.EncodeToString(other.device.Account[:])
	_, err = s.db.Exec("UPDATE members SET is_admin=1 WHERE id=?", otherID)
	requireOK(t, err)
	id := hex.EncodeToString(first.device.Account[:])
	if err = s.Ban(ctx, "original", id, nil); !errors.Is(err, ErrDenied) {
		t.Fatal("inactive administrator counted", err)
	}
	p, mac := other.proof(t, s, true)
	requireOK(t, s.FinishActivation(ctx, "activate-other", p, mac))
	requireOK(t, s.Ban(ctx, "original", id, nil))
	if _, err = s.Current(ctx, "original"); !errors.Is(err, ErrDenied) {
		t.Fatal("banned login survived", err)
	}
	other.signIn(t, s, "survivor")
	if err = s.Ban(ctx, "survivor", otherID, nil); !errors.Is(err, ErrDenied) {
		t.Fatal("last account ban", err)
	}
}
