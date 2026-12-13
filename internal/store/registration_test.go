package store

import (
	"errors"
	"strings"
	"testing"
)

func TestRegistrationRetriesBeforeAndAfterBootstrap(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	owner, first := firstRequest(t, s)
	form := owner.application("Robin")
	form.ID = first.ID
	check := func(state string) {
		t.Helper()
		got, err := s.Apply(ctx, owner.site, "register", form)
		requireOK(t, err)
		if got.ID != first.ID || got.Fingerprint != first.Fingerprint || got.State != state {
			t.Fatalf("did not recover %s application", state)
		}
	}
	check("pending")
	requireOK(t, s.Bootstrap(ctx, owner.site, first.ID, first.Fingerprint))
	check("approved")
	for _, id := range []string{"", "abc", strings.Repeat("F", 64), strings.Repeat("0", 63)} {
		form.ID = id
		if _, err := s.Apply(ctx, owner.site, "register", form); !errors.Is(err, ErrInvalid) {
			t.Fatal("invalid application ID accepted", err)
		}
	}
}

func TestConcurrentRegistrationRetriesBindTheOriginalApplication(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	admin := registered(t, s)
	member := newAccount(t, admin.site)
	form := member.application("River")
	other, err := Open(ctx, s.Path())
	requireOK(t, err)
	defer other.Close()
	start := make(chan struct{})
	type result struct {
		r   Request
		err error
	}
	results := make(chan result, 2)
	for _, db := range []*Store{s, other} {
		go func() {
			<-start
			r, err := db.Apply(ctx, admin.site, "register", form)
			results <- result{r, err}
		}()
	}
	close(start)
	for range 2 {
		got := <-results
		requireOK(t, got.err)
		if got.r.ID != form.ID || got.r.State != "pending" {
			t.Fatal("concurrent retry did not return the pending application")
		}
	}
	pending, err := s.Pending(ctx)
	requireOK(t, err)
	if len(pending) != 1 || pending[0].ID != form.ID {
		t.Fatal("concurrent retries produced multiple applications")
	}
	otherAccount := newAccount(t, admin.site).application("River")
	otherAccount.ID = form.ID
	renamed := form
	renamed.Name = "Brook"
	for _, changed := range []Application{renamed, otherAccount, member.application("River")} {
		if _, err := s.Apply(ctx, admin.site, "register", changed); !errors.Is(err, ErrConflict) {
			t.Fatal("different application returned the original receipt", err)
		}
	}
	recovery := form
	recovery.Name = ""
	if _, err := s.Apply(ctx, admin.site, "recover", recovery); !errors.Is(err, ErrConflict) {
		t.Fatal("different application kind reused the receipt", err)
	}
	requireOK(t, s.SetRegistration(ctx, "original", false))
	if r, err := s.Apply(ctx, admin.site, "register", form); err != nil || r.ID != form.ID || r.State != "pending" {
		t.Fatal("closing registration hid an earlier receipt", err)
	}
	requireOK(t, s.Decide(ctx, admin.site, "original", form.ID, pending[0].Fingerprint, false))
	if r, err := s.Apply(ctx, admin.site, "register", form); err != nil || r.ID != form.ID || r.State != "rejected" {
		t.Fatal("retry reopened rejected application", err)
	}
	requireOK(t, s.SetRegistration(ctx, "original", true))
	if fresh, err := s.Apply(ctx, admin.site, "register", member.application("River")); err != nil || fresh.ID == form.ID || fresh.State != "pending" {
		t.Fatal("fresh application after rejection", err)
	}
}
