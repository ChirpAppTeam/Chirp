//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestOrderedLobbyAndDirectory(t *testing.T) {
	l := &login{own: &device{Account: id(), Chain: [][]byte{id()}}}
	l.ctx, l.cancel = context.WithCancelCause(t.Context())
	defer l.cancel(context.Canceled)
	l.install(&directory{until: ticks() + 60000, wall: nowMS() + 60000})
	self := store.MemberProfile{ID: l.own.Account, DisplayName: "岸", ProfileRevision: 2}
	other := store.MemberProfile{ID: id(), DisplayName: "岛"}
	check(t, l.acceptProfiles([]store.MemberProfile{self, other}))
	for _, people := range [][]store.MemberProfile{{other}, {self, self}, {self, {ID: id(), DisplayName: "a\u2028b"}}, {self, {ID: id(), DisplayName: "b", AvatarRevision: "abc"}}} {
		if l.acceptProfiles(people) == nil {
			t.Fatal("invalid member directory replaced the last verified list")
		}
	}
	if len(*l.profiles.Load()) != 2 || l.profile(hx(other.ID)).DisplayName != other.DisplayName {
		t.Fatal("partial profile update")
	}
	peer := store.RoomMember{Account: other.ID, EntryID: hx(id()), DisplayName: other.DisplayName}
	me := store.RoomMember{Account: self.ID, EntryID: hx(id()), DisplayName: self.DisplayName}
	inv := httpapi.FriendInvitation{ID: id(), Device: id(), Account: other.ID, Fingerprint: digest(id())}
	inv.RoomContext = &httpapi.SASRoomContext{Room: "friends", Session: id(), FromEntry: peer.EntryID, ToEntry: me.EntryID,
		FromHash: inv.Fingerprint, ToHash: l.own.fingerprint()}
	base := func() httpapi.LobbyState {
		return httpapi.LobbyState{Profile: self,
			Maintenance: store.MaintenanceWindow{Revision: 2, Active: true, StartedAt: 100, DeadlineAt: 200},
			Rooms:       []store.LobbyRoom{{RoomConfig: store.RoomConfig{RoomID: "friends", DisplayName: "朋友", IsDefault: true}, Members: []store.RoomMember{peer, me}, MaxMembers: 10, HasPlace: true}},
			Invitations: []httpapi.FriendInvitation{inv}}
	}
	check(t, l.setLobby(base()))
	original := l.lobby.Load()
	for i, mutate := range []func(*httpapi.LobbyState){
		func(s *httpapi.LobbyState) { s.Maintenance.Revision-- },
		func(s *httpapi.LobbyState) { s.Maintenance.DeadlineAt++ },
		func(s *httpapi.LobbyState) { s.Maintenance.Active = false },
		func(s *httpapi.LobbyState) { s.Rooms[0].HasPlace = false },
		func(s *httpapi.LobbyState) { s.Rooms[0].IsDefault = false },
		func(s *httpapi.LobbyState) { s.Rooms[0].DisplayName = "" },
		func(s *httpapi.LobbyState) { s.Rooms[0].Description = "invalid\u0000" },
		func(s *httpapi.LobbyState) { s.Rooms[0].Members[0].DisplayName = "" },
		func(s *httpapi.LobbyState) { s.Rooms[0].Members[0].Account = self.ID },
		func(s *httpapi.LobbyState) { s.Rooms[0].Members = append(s.Rooms[0].Members, peer) },
		func(s *httpapi.LobbyState) { s.Rooms[0].WaitingCount = 10 },
		func(s *httpapi.LobbyState) { s.Invitations = append(s.Invitations, inv) },
		func(s *httpapi.LobbyState) { s.Invitations[0].Account = self.ID },
		func(s *httpapi.LobbyState) { s.Invitations[0].RoomContext = nil },
		func(s *httpapi.LobbyState) { s.Invitations[0].Fingerprint = digest(id()) },
		func(s *httpapi.LobbyState) { s.Profile.ID = other.ID },
	} {
		s := base()
		mutate(&s)
		if l.setLobby(s) == nil || l.lobby.Load() != original {
			t.Fatalf("applied inconsistent lobby %d", i)
		}
	}
	next := base()
	next.Maintenance = store.MaintenanceWindow{Revision: 3}
	next.Rooms[0].WaitingCount = 1
	next.Profile.DisplayName = "旧昵称"
	next.Profile.ProfileRevision = 1
	check(t, l.setLobby(next))
	if l.lobby.Load().Maintenance.Active || l.profile(hx(self.ID)).DisplayName != self.DisplayName {
		t.Fatal("out-of-order event")
	}
	l.install(&directory{until: ticks() + 10000, wall: nowMS() - 1})
	if !errors.Is(l.requireCurrent(), stale) || !errors.Is(context.Cause(l.ctx), stale) {
		t.Fatal("expired login survived outside a room")
	}
}

func TestFreshTrustSurvivesConflictingEdit(t *testing.T) {
	g := gateway(t)
	a, _ := g.register(t, "荷", nil)
	b, _ := g.register(t, "芦", a)
	verifyFriends(t, a, b)
	previous := a.auth.Load()
	original := previous.friends[0]
	// Simulate a newer private list received after the confirmation opened.
	renamed := previous.book.devices[hx(original.ID)]
	renamed.Label = "舟"
	writeTrust(t, a, trustRecords(renamed))
	if err := a.editFriend(t.Context(), "rename", original, "船"); !errors.Is(err, changed) {
		t.Fatal("stale edit", err)
	}
	if len(a.auth.Load().friends) != 1 || a.auth.Load().friends[0].Label != renamed.Label || len(previous.friends) != 1 || previous.friends[0].Label != original.Label {
		t.Fatal("failed edit either restored old trust or mutated an earlier snapshot")
	}
}

func TestRoomPlanMatchesUserChoice(t *testing.T) {
	l := &login{own: &device{Account: id()}}
	l.ctx, l.cancel = context.WithCancelCause(t.Context())
	defer l.cancel(context.Canceled)
	l.install(&directory{until: ticks() + 60000, wall: nowMS() + 60000})
	p := roomPlan{room: "friends", name: "朋友", until: ticks() + 60000}
	room := store.LobbyRoom{RoomConfig: store.RoomConfig{RoomID: "friends", DisplayName: "朋友"}, MaxMembers: 10}
	apply := func() { l.lobby.Store(&lobbySnapshot{LobbyState: httpapi.LobbyState{Rooms: []store.LobbyRoom{room}}}) }
	apply()
	check(t, p.validate(l, true))
	room.DisplayName = "重新命名"
	apply()
	if p.validate(l, true) != failure("ROOM_CHANGED") {
		t.Fatal("switched to a renamed room")
	}
	room.DisplayName = p.name
	room.PasswordRequired = true
	apply()
	if p.validate(l, false) != failure("ROOM_CHANGED") {
		t.Fatal("ignored changed password requirement")
	}
	p.password = []byte("room-password")
	room.WaitingCount = 10
	apply()
	if p.validate(l, true) != failure("ROOM_FULL") {
		t.Fatal("left a call for a full room")
	}
	room.HasPlace = true
	apply()
	check(t, p.validate(l, true))
	l.lobby.Store(&lobbySnapshot{LobbyState: httpapi.LobbyState{Maintenance: store.MaintenanceWindow{Active: true}}})
	if p.validate(l, false) != failure("MAINTENANCE") {
		t.Fatal("continued during maintenance")
	}
}

func TestIdentityReplacementRequiresBothApprovals(t *testing.T) {
	accountID, syncKey, root := id(), id(), make([]byte, 2592)
	create := func(kind string) *device {
		return &device{ID: id(), Account: accountID, Root: bytes.Clone(root), Secret: id(), Sync: bytes.Clone(syncKey), Kind: kind, Confirmed: true, Chain: [][]byte{id()}}
	}
	active, staged, incoming := create(""), create("recover"), create("pair")
	a := &account{Active: active, Pending: staged}
	expected, err := a.replacement()
	check(t, err)
	for _, approval := range []identityReplacement{{Active: expected.Active}, {Pending: expected.Pending}, {Active: expected.Active, Pending: hx(digest(id()))}} {
		if !errors.Is(a.savePending(incoming, approval), failure("REPLACEMENT_REQUIRED")) || a.Active != active || a.Pending != staged {
			t.Fatal("incomplete consent replaced an identity")
		}
	}
	for _, field := range []string{"root", "sync"} {
		t.Run(field, func(t *testing.T) {
			other := create("pair")
			if field == "root" {
				other.Root[0] ^= 1
			} else {
				other.Sync[0] ^= 1
			}
			if a.savePending(other, expected) != changed || a.Active != active || a.Pending != staged {
				t.Fatal("approval allowed a different account identity")
			}
		})
	}
	check(t, a.savePending(incoming, expected))
	incoming.wipe()
	if a.Active != active || !bytes.Equal(a.Pending.ID, incoming.ID) || bytes.Equal(a.Pending.Secret, incoming.Secret) {
		t.Fatal("replaced the active identity or retained shared secret buffers")
	}
	a.Pending.Kind = "register"
	if !errors.Is(a.savePending(create("recover"), identityReplacement{}), failure("ACTIVATION_REQUIRED")) {
		t.Fatal("overwrote first activation")
	}
}

func TestHistoricalDenialBeforeLogin(t *testing.T) {
	dev := &device{ID: id(), Account: id()}
	// Deliberately no open transport or credential material: a local denial
	// must end the attempt before issuing a challenge or replacing a session.
	tr := &tunnel{}
	db := emptyDB()
	v := &vault{db: db}
	for _, h := range []history{{Banned: true}, {Revoked: map[string]bool{hx(dev.ID): true}}} {
		db.History[tr.site.slot(dev.Account)] = h
		if _, err := tr.signIn(t.Context(), v, dev, loginCondition{}); !errors.Is(err, revoked) {
			t.Fatal("denied login reached transport", err)
		}
	}
}
