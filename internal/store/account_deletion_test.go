package store

import (
	"encoding/hex"
	"errors"
	"fmt"
	"testing"
	"time"
)

func (f accountFixture) deletion(t *testing.T, s *Store, login string) (*DeletionProof, []byte) {
	t.Helper()
	binding := secret(48)
	ct, p, err := s.DeletionChallenge(t.Context(), Instance{Site: f.site, Generation: 1}, login, binding)
	requireOK(t, err)
	key, err := f.login.Decapsulate(ct)
	requireOK(t, err)
	mac, err := f.device.LoginMAC(key, binding)
	requireOK(t, err)
	return p, mac
}

func TestDeletionRequiresFreshProofAndSurvivingAdmin(t *testing.T) {
	s := openTestStore(t)
	f := registered(t, s)
	ctx := t.Context()
	seedAdmission(t, s)
	check := func(p *DeletionProof, mac []byte, want error) {
		t.Helper()
		if _, err := s.DeleteAccount(ctx, "original", p, mac); !errors.Is(err, want) {
			t.Fatalf("expected %v, got %v", want, err)
		}
		if p.proof.expected != nil {
			t.Fatal("retained proof")
		}
		counts(t, s, 1, 1, 0, 0)
		_, err := s.Current(ctx, "original")
		requireOK(t, err)
	}
	p, mac := f.deletion(t, s, "original")
	check(p, mac, ErrLastAdmin)
	check(p, mac, ErrDenied)
	var retired int
	requireOK(t, s.db.QueryRow("SELECT count(*) FROM retired_identifiers").Scan(&retired))
	if retired != 0 {
		t.Fatal("failed deletion left fingerprints")
	}
	p, mac = f.deletion(t, s, "original")
	p.proof.until = time.Now().Add(-time.Second)
	check(p, mac, ErrDenied)
	p, mac = f.deletion(t, s, "original")
	check(p, secret(48), ErrDenied)
	check(p, mac, ErrDenied)
	p, mac = f.deletion(t, s, "original")
	f.signIn(t, s, "new")
	if _, err := s.DeleteAccount(ctx, "original", p, mac); !errors.Is(err, ErrDenied) {
		t.Fatal("replaced login retained deletion rights", err)
	}
	_, err := s.Current(ctx, "new")
	requireOK(t, err)
}

func secondDeletionAdmin(t *testing.T, s *Store, f accountFixture) accountFixture {
	t.Helper()
	ctx := t.Context()
	admin := newAccount(t, f.site)
	r, err := s.Apply(ctx, f.site, "register", admin.application("Survivor"))
	requireOK(t, err)
	requireOK(t, s.Decide(ctx, f.site, "original", r.ID, r.Fingerprint, true))
	proof, answer := admin.proof(t, s, true)
	requireOK(t, s.FinishActivation(ctx, "activate", proof, answer))
	_, err = s.db.ExecContext(ctx, "UPDATE members SET is_admin=1 WHERE id=?", hex.EncodeToString(admin.device.Account[:]))
	requireOK(t, err)
	admin.signIn(t, s, "admin")
	return admin
}

func TestDeletionConcurrentRequestsPreserveLastAdmin(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	first := registered(t, s)
	second := secondDeletionAdmin(t, s, first)
	start, results := make(chan struct{}), make(chan error, 2)
	for login, f := range map[string]accountFixture{"original": first, "admin": second} {
		p, mac := f.deletion(t, s, login)
		go func() {
			<-start
			_, err := s.DeleteAccount(ctx, login, p, mac)
			results <- err
		}()
	}
	close(start)
	a, b := <-results, <-results
	if !(a == nil && errors.Is(b, ErrLastAdmin) || b == nil && errors.Is(a, ErrLastAdmin)) {
		t.Fatalf("expected one commit and one rollback, got %v and %v", a, b)
	}
	var survivors int
	requireOK(t, s.db.QueryRow("SELECT count(*) FROM members WHERE is_admin=1 AND login_id<>''").Scan(&survivors))
	if survivors != 1 {
		t.Fatal("wrong number of surviving administrators", survivors)
	}
}

func TestDeletionErasesOnlyTheCurrentAccount(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	f := registered(t, s)
	child := pairSecond(t, s, f)
	id := hex.EncodeToString(f.device.Account[:])
	requireOK(t, s.Ban(ctx, "original", id, child.device.ID[:]))
	pending := pairSecond(t, s, f)
	var claim []byte
	requireOK(t, s.db.QueryRow("SELECT claim FROM devices WHERE id=?", pending.device.ID[:]).Scan(&claim))
	seedAdmission(t, s)
	admin := secondDeletionAdmin(t, s, f)
	other := hex.EncodeToString(admin.device.Account[:])
	_, err := s.db.ExecContext(ctx, `
		UPDATE members SET is_admin=(id=?2);
		INSERT INTO member_avatars VALUES(?1,randomblob(20),'revision');
		INSERT INTO account_sync VALUES(?1,1,randomblob(50));
		INSERT INTO requests(id,kind,member_id,name,root,cert) VALUES('recovery','recover',?1,'Robin',randomblob(2592),randomblob(32));
		INSERT INTO room_media_aliases VALUES('current','opaque');
		INSERT INTO room_attachments(id,room_id,owner_identity,transfer_id,ciphertext_size,ciphertext_sha384,updated_at,expires_at)
			VALUES(printf('%032d',1),'friends',?1||'.a.b',printf('%064d',1),100,printf('%096d',1),1,2),
			      (printf('%032d',2),'friends',?2||'.a.b',printf('%064d',2),100,printf('%096d',2),1,unixepoch()+120),
			      (printf('%032d',3),'friends',?2||'.a.b',printf('%064d',3),100,printf('%096d',3),1,unixepoch()+120);
		UPDATE room_attachments SET state='completed',completed_at=unixepoch();
		INSERT INTO attachment_chunks VALUES(printf('%032d',1),0,printf('%096d',1));
		INSERT INTO attachment_recipients(attachment_id, identity) VALUES
			(printf('%032d',1),?2||'.a.b'), (printf('%032d',2),?1||'.c.d'),(printf('%032d',2),?2||'.c.d'),
			(printf('%032d',3),?1||'.c.d');`, id, other)
	requireOK(t, err)
	m, err := s.Current(ctx, "original")
	requireOK(t, err)
	session, cancel, err := s.WatchSession(ctx, m, "", "")
	requireOK(t, err)
	defer cancel()
	p, mac := f.deletion(t, s, "original")
	work, err := s.DeleteAccount(ctx, "original", p, mac)
	requireOK(t, err)
	if work.MemberID != id || len(work.Transfers) != 3 {
		t.Fatal("wrong cleanup scope")
	}
	states := make(map[string]AttachmentState)
	for _, a := range work.Transfers {
		states[a.ID] = a.State
	}
	for i, want := range []AttachmentState{AttachmentCancelled, AttachmentCompleted, AttachmentDelivered} {
		if got := states[fmt.Sprintf("%032d", i+1)]; got != want {
			t.Fatalf("transfer %d: got %q, want %q", i+1, got, want)
		}
	}
	select {
	case <-session.Done():
	case <-time.After(2 * time.Second):
		t.Fatal("session did not end")
	}
	if _, ok := s.logins.Load(id); ok {
		t.Fatal("login marker survived")
	}
	if _, ok := s.pairUntil.Load([48]byte(claim)); ok {
		t.Fatal("pending pair claim survived")
	}
	for _, table := range []string{"devices", "account_sync", "requests", "revocations", "registered_keys", "member_avatars",
		"room_admissions", "room_join_reservations", "session_cleanup"} {
		var n int
		requireOK(t, s.db.QueryRow("SELECT count(*) FROM "+table+" WHERE member_id=?", id).Scan(&n))
		if n != 0 {
			t.Fatalf("retained data in %s", table)
		}
	}
	var ok bool
	requireOK(t, s.db.QueryRow(`SELECT NOT EXISTS(SELECT 1 FROM members WHERE id=?1)
		AND NOT EXISTS(SELECT 1 FROM pragma_foreign_key_check)
		AND EXISTS(SELECT 1 FROM session_cleanup WHERE member_id='' AND login_id='' AND alias='opaque')
		AND (SELECT count(*) FROM room_attachments)=2 AND (SELECT count(*) FROM attachment_chunks)=0
		AND (SELECT count(*) FROM attachment_recipients)=1
		AND EXISTS(SELECT 1 FROM attachment_recipients WHERE identity=?2||'.c.d')`, id, other).Scan(&ok))
	if !ok {
		t.Fatal("partial erasure or unrelated data loss")
	}
	_, err = s.Current(ctx, "admin")
	requireOK(t, err)
	if _, err = s.Apply(ctx, f.site, "register", f.application("Robin")); !errors.Is(err, ErrDenied) {
		t.Fatal("deleted account could register again", err)
	}
	fresh := newAccount(t, f.site)
	r, err := s.Apply(ctx, f.site, "register", fresh.application("Robin"))
	requireOK(t, err)
	requireOK(t, s.Decide(ctx, f.site, "admin", r.ID, r.Fingerprint, true))
	var name string
	requireOK(t, s.db.QueryRow("SELECT display_name FROM members WHERE root=?", fresh.root).Scan(&name))
	if name != "Robin" {
		t.Fatal("deleted nickname not released")
	}
}
