package store

import (
	"bytes"
	"encoding/hex"
	"errors"
	"regexp"
	"strings"
	"testing"
)

func requireRandomNickname(t *testing.T, name string) {
	t.Helper()
	if !regexp.MustCompile(`^[A-Za-z0-9]{8}$`).MatchString(name) ||
		!strings.ContainsAny(name, "0123456789") || strings.Trim(name, "0123456789") == "" {
		t.Fatalf("expected eight mixed letters and digits, got %q", name)
	}
}

func registerPeer(t *testing.T, s *Store, first accountFixture, name string) Member {
	t.Helper()
	ctx := t.Context()
	f := newAccount(t, first.site)
	r, err := s.Apply(ctx, f.site, "register", f.application(name))
	requireOK(t, err)
	requireOK(t, s.Decide(ctx, f.site, "original", r.ID, r.Fingerprint, true))
	p, mac := f.proof(t, s, true)
	requireOK(t, s.Finish(ctx, "activation", p, mac, true))
	p, mac = f.proof(t, s, false)
	requireOK(t, s.Finish(ctx, "peer", p, mac, false))
	m, err := s.Current(ctx, "peer")
	requireOK(t, err)
	return m
}

func TestNicknameAllocationAndReset(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	s := openTestStore(t)
	first := registered(t, s)
	admin, err := s.Current(ctx, "original")
	requireOK(t, err)
	peer := registerPeer(t, s, first, "robin")
	requireRandomNickname(t, peer.DisplayName)

	p, err := s.UpdateOwnDisplayName(ctx, admin, "  Élo  茶  ")
	requireOK(t, err)
	if p.DisplayName != "Élo  茶" {
		t.Fatal("lost display spelling", p.DisplayName)
	}
	p, err = s.UpdateOwnDisplayName(ctx, admin, "ÉLO 茶")
	requireOK(t, err)
	if p.DisplayName != "ÉLO 茶" {
		t.Fatal("own name was treated as taken")
	}
	avatar, err := s.SetOwnAvatar(ctx, peer, []byte("image"))
	requireOK(t, err)
	watch := s.Changes().State()
	saved, err := s.UpdateOwnDisplayName(ctx, peer, "e\u0301Ｌ\u200bＯ　茶")
	requireOK(t, err)
	requireRandomNickname(t, saved.DisplayName)
	if saved.DisplayName == peer.DisplayName || saved.ProfileRevision != avatar.ProfileRevision+1 {
		t.Fatal("collision did not assign a fresh name and revision")
	}
	select {
	case <-watch:
	default:
		t.Fatal("nickname change did not notify the directory")
	}
	if _, err := s.UpdateOwnDisplayName(ctx, peer, "Admin"); !errors.Is(err, ErrReservedNickname) {
		t.Fatal("reserved nickname accepted", err)
	}
	for _, login := range []string{peer.LoginID, "expired", ""} {
		if _, err := s.ResetDisplayName(ctx, login, peer.ID); !errors.Is(err, ErrDenied) {
			t.Fatal("unauthorized reset", err)
		}
	}
	if _, err := s.ResetDisplayName(ctx, admin.LoginID, strings.Repeat("0", 64)); !errors.Is(err, ErrNotFound) {
		t.Fatal("missing member", err)
	}
	stored, err := s.MemberProfile(ctx, peer.ID)
	requireOK(t, err)
	if stored.DisplayName != saved.DisplayName || stored.ProfileRevision != saved.ProfileRevision {
		t.Fatal("failed edits changed the saved profile")
	}
	reset, err := s.ResetDisplayName(ctx, admin.LoginID, peer.ID)
	requireOK(t, err)
	requireRandomNickname(t, reset.DisplayName)
	if reset.DisplayName == saved.DisplayName || reset.ProfileRevision != saved.ProfileRevision+1 ||
		reset.AvatarRevision != avatar.AvatarRevision || !bytes.Equal(reset.ID, saved.ID) {
		t.Fatal("reset did not preserve the rest of the profile")
	}
	currentPeer, err := s.Current(ctx, peer.LoginID)
	requireOK(t, err)
	if currentPeer.DisplayName != reset.DisplayName {
		t.Fatal("current login did not see the reset")
	}
	other, err := s.MemberProfile(ctx, admin.ID)
	requireOK(t, err)
	if other.DisplayName != p.DisplayName || other.ProfileRevision != p.ProfileRevision {
		t.Fatal("another account changed")
	}
	again, err := s.UpdateOwnDisplayName(ctx, peer, "Robin")
	requireOK(t, err)
	if again.DisplayName != "Robin" {
		t.Fatal("member could not reuse a released nickname after reset")
	}
}

func TestRegistrationAllocatesAtApproval(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	s := openTestStore(t)
	first := registered(t, s)
	admin, err := s.Current(ctx, "original")
	requireOK(t, err)
	f := newAccount(t, first.site)
	form := f.application("River")
	apply := func(name string) (Request, error) {
		form.Name = name
		return s.Apply(ctx, f.site, "register", form)
	}
	if _, err := apply("官方客服"); !errors.Is(err, ErrReservedNickname) {
		t.Fatal("registration accepted a reserved name", err)
	}
	r, err := apply("River")
	requireOK(t, err)
	p, err := s.UpdateOwnDisplayName(ctx, admin, "River")
	requireOK(t, err)
	if p.DisplayName != "River" {
		t.Fatal("pending request reserved a name")
	}
	requireOK(t, s.Decide(ctx, f.site, admin.LoginID, r.ID, r.Fingerprint, true))
	p, err = s.MemberProfile(ctx, hex.EncodeToString(f.device.Account[:]))
	requireOK(t, err)
	requireRandomNickname(t, p.DisplayName)
	approved, err := s.Request(ctx, r.ID)
	requireOK(t, err)
	retry, err := apply("River")
	requireOK(t, err)
	if approved.Name != "River" || retry.ID != r.ID || retry.State != "approved" || retry.Name != approved.Name {
		t.Fatal("nickname allocation changed the original application")
	}
	if _, err := apply(p.DisplayName); !errors.Is(err, ErrConflict) {
		t.Fatal("allocated nickname was accepted as the original request", err)
	}
	// Even an approved account awaiting activation holds its nickname.
	duplicate, err := s.UpdateOwnDisplayName(ctx, admin, p.DisplayName)
	requireOK(t, err)
	requireRandomNickname(t, duplicate.DisplayName)
	if duplicate.DisplayName == p.DisplayName {
		t.Fatal("inactive member lost their nickname")
	}
}

func TestResetCanReleaseBannedNicknameWithoutRestoringAccess(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	s := openTestStore(t)
	first := registered(t, s)
	peer := registerPeer(t, s, first, "River")
	admin, err := s.Current(ctx, "original")
	requireOK(t, err)
	requireOK(t, s.Ban(ctx, admin.LoginID, peer.ID, nil))

	taken, err := s.UpdateOwnDisplayName(ctx, admin, "River")
	requireOK(t, err)
	requireRandomNickname(t, taken.DisplayName)
	reset, err := s.ResetDisplayName(ctx, admin.LoginID, peer.ID)
	requireOK(t, err)
	requireRandomNickname(t, reset.DisplayName)
	if _, err := s.MemberProfile(ctx, peer.ID); !errors.Is(err, ErrNotFound) {
		t.Fatal("reset exposed a banned member", err)
	}
	reused, err := s.UpdateOwnDisplayName(ctx, admin, "River")
	requireOK(t, err)
	if reused.DisplayName != "River" {
		t.Fatal("reset did not release the old nickname")
	}
}

func TestConcurrentNicknameAcrossPools(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	s := openTestStore(t)
	first := registered(t, s)
	peer := registerPeer(t, s, first, "River")
	admin, err := s.Current(ctx, "original")
	requireOK(t, err)
	other, err := Open(ctx, s.Path())
	requireOK(t, err)
	defer other.Close()
	start := make(chan struct{})
	type result struct {
		p   MemberProfile
		err error
	}
	results := make(chan result, 2)
	for db, member := range map[*Store]Member{s: admin, other: peer} {
		go func() {
			<-start
			p, err := db.UpdateOwnDisplayName(ctx, member, "相同昵称")
			results <- result{p, err}
		}()
	}
	close(start)
	winners := 0
	for range 2 {
		r := <-results
		requireOK(t, r.err)
		if r.p.DisplayName == "相同昵称" {
			winners++
		} else {
			requireRandomNickname(t, r.p.DisplayName)
		}
		stored, err := other.MemberProfile(ctx, hex.EncodeToString(r.p.ID))
		requireOK(t, err)
		if stored.DisplayName != r.p.DisplayName {
			t.Fatal("success did not return the committed name")
		}
	}
	if winners != 1 {
		t.Fatalf("got %d owners of the requested name", winners)
	}
}
