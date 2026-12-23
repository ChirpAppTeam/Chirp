package store

import (
	"crypto/sha512"
	"encoding/hex"
	"errors"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
)

func newDemo(t *testing.T, s *Store) (Instance, [3]accountFixture, DemoRoots) {
	t.Helper()
	ctx := t.Context()
	root, err := identity.Public(secret(32))
	requireOK(t, err)
	i := Instance{Site: identity.Site{SID: [32]byte(secret(32)), Origin: "https://demo.test"}, Root: root, Generation: 1}
	requireOK(t, s.Publish(ctx, i))
	var fixtures [3]accountFixture
	var accounts [3]DemoAccount
	var roots DemoRoots
	for j, name := range []string{"Robin", "Wren", "Finch"} {
		f := newAccount(t, i.Site)
		fixtures[j] = f
		accounts[j] = DemoAccount{Name: name, ID: f.device.Account, Root: f.root}
		roots[j] = sha512.Sum384(f.root)
	}
	requireOK(t, s.SeedDemo(ctx, i, accounts))
	if s.SeedDemo(ctx, i, accounts) == nil {
		t.Fatal("repeated initialization succeeded")
	}
	return i, fixtures, roots
}

func TestDemoRecoveryUsesOnlyProvisionedRoots(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	s := openTestStore(t)
	i, accounts, roots := newDemo(t, s)
	a := accounts[0]
	if _, err := s.Apply(ctx, i.Site, "recover", a.application("")); !errors.Is(err, ErrNotFound) {
		t.Fatal("unconfigured store activated a demo account", err)
	}
	bad := roots
	bad[0] = roots[1]
	if s.EnableDemoRecovery(ctx, i.Site, bad) == nil {
		t.Fatal("accepted a mismatched administrator")
	}
	requireOK(t, s.EnableDemoRecovery(ctx, i.Site, roots))
	// A third party may claim the same public account ID or display name.
	outsider := newAccount(t, i.Site)
	form := outsider.application("")
	form.Account = a.device.Account[:]
	if _, err := s.Apply(ctx, i.Site, "recover", form); err == nil {
		t.Fatal("accepted a different account certificate")
	}
	r, err := s.Apply(ctx, i.Site, "register", outsider.application("Robin"))
	requireOK(t, err)
	if r.State != "pending" || s.Bootstrap(ctx, i.Site, r.ID, r.Fingerprint) == nil {
		t.Fatal("demo registration got administrator access")
	}
	recoverDemo := func(f accountFixture, login string) {
		t.Helper()
		r, err := s.Apply(ctx, i.Site, "recover", f.application(""))
		requireOK(t, err)
		if r.State != "approved" {
			t.Fatal("unexpected recovery state", r.State)
		}
		f.signIn(t, s, login)
	}
	recoverDemo(a, "original")
	directory, err := s.StatusTargets(ctx, "original")
	requireOK(t, err)
	if len(directory) != 1 || len(directory[0].Devices) != 1 {
		t.Fatal("unclaimed accounts or placeholder devices visible")
	}
	recoverDemo(accounts[1], "member")
	if !errors.Is(s.SetRegistration(ctx, "member", false), ErrDenied) {
		t.Fatal("ordinary member changed registration")
	}
	id := hex.EncodeToString(accounts[1].device.Account[:])
	requireOK(t, s.Ban(ctx, "original", id, nil))
	if _, err := s.Apply(ctx, i.Site, "recover", accounts[1].application("")); !errors.Is(err, ErrNotFound) {
		t.Fatal("recovered a banned account", err)
	}
	recoverDemo(accounts[2], "disposable")
	p, mac := accounts[2].deletion(t, s, "disposable")
	_, err = s.DeleteAccount(ctx, "disposable", p, mac)
	requireOK(t, err)
	other, err := Open(ctx, s.Path())
	requireOK(t, err)
	defer other.Close()
	requireOK(t, other.EnableDemoRecovery(ctx, i.Site, roots))
	if _, err := other.Apply(ctx, i.Site, "recover", accounts[2].application("")); !errors.Is(err, ErrNotFound) {
		t.Fatal("recovered a deleted demo account", err)
	}
}

func TestDemoRecoveryAtomicAndRetryable(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	s := openTestStore(t)
	i, accounts, roots := newDemo(t, s)
	requireOK(t, s.EnableDemoRecovery(ctx, i.Site, roots))
	form := accounts[0].application("")
	_, err := s.db.Exec("CREATE TRIGGER stop_enroll BEFORE INSERT ON devices BEGIN SELECT RAISE(ABORT,'disk failure'); END")
	requireOK(t, err)
	if _, err = s.Apply(ctx, i.Site, "recover", form); err == nil {
		t.Fatal("expected enrollment failure")
	}
	if _, err = s.Request(ctx, form.ID); !errors.Is(err, ErrNotFound) {
		t.Fatal("partial recovery persisted", err)
	}
	if profiles, err := s.MemberProfiles(ctx); err != nil || len(profiles) != 0 {
		t.Fatal("failed recovery activated the account", err)
	}
	_, err = s.db.Exec("DROP TRIGGER stop_enroll")
	requireOK(t, err)
	type result struct {
		r   Request
		err error
	}
	results := make(chan result, 2)
	for range 2 {
		go func() {
			r, err := s.Apply(ctx, i.Site, "recover", form)
			results <- result{r, err}
		}()
	}
	for range 2 {
		got := <-results
		requireOK(t, got.err)
		if got.r.ID != form.ID || got.r.State != "approved" {
			t.Fatal("lost recovery receipt")
		}
	}
	accounts[0].signIn(t, s, "original")
	targets, err := s.StatusTargets(ctx, "original")
	requireOK(t, err)
	if len(targets) != 1 || len(targets[0].Devices) != 1 {
		t.Fatal("duplicate enrollment")
	}
}
