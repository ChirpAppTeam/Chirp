//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"maps"
	"strings"
	"unicode"
	"unicode/utf8"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// The service applies nickname rules to people only. Room names and
// descriptions have separate limits measured in Unicode scalars.
func validRoomName(s string) bool {
	return s != "" && strings.TrimSpace(s) == s && utf8.ValidString(s) &&
		utf8.RuneCountInString(s) <= 80 && !strings.ContainsFunc(s, unicode.IsControl)
}
func validRoomDescription(s string) bool {
	return utf8.ValidString(s) && utf8.RuneCountInString(s) <= 280 &&
		!strings.ContainsFunc(s, func(r rune) bool { return r != '\n' && unicode.IsControl(r) })
}
func validRoomConfig(r store.RoomConfig) bool {
	return store.ValidRoomID(r.RoomID) && r.IsDefault == (r.RoomID == store.DefaultRoomID) &&
		validRoomName(r.DisplayName) && validRoomDescription(r.Description)
}

func validMaintenance(w store.MaintenanceWindow) bool {
	if w.Revision < 0 {
		return false
	}
	if !w.Active {
		return w.StartedAt == 0 && w.DeadlineAt == 0
	}
	return w.StartedAt > 0 && w.DeadlineAt > w.StartedAt && w.DeadlineAt <= 253402300799
}
func validProfile(p store.MemberProfile) bool {
	return len(p.ID) == 32 && p.ProfileRevision >= 0 && validName(p.DisplayName) &&
		(p.AvatarRevision == "" || unhex(p.AvatarRevision, 48) != nil)
}
func (l *login) validateLobby(state httpapi.LobbyState) error {
	if !bytes.Equal(state.Profile.ID, l.own.Account) || !validProfile(state.Profile) {
		return changed
	}
	if !validMaintenance(state.Maintenance) || len(state.Invitations) > 64 || state.Rooms == nil || state.Invitations == nil {
		return invalid
	}
	seen := map[string]bool{}
	for _, room := range state.Rooms {
		if !validRoomConfig(room.RoomConfig) || seen[room.RoomID] || room.MaxMembers != 10 || room.WaitingCount < 0 ||
			room.Members == nil || room.WaitingCount > room.MaxMembers-len(room.Members) {
			return invalid
		}
		seen[room.RoomID] = true
		accounts, entries := map[string]bool{}, map[string]bool{}
		for _, m := range room.Members {
			if len(m.Account) != 32 || !validName(m.DisplayName) || key(m.EntryID) == nil || accounts[hx(m.Account)] || entries[m.EntryID] {
				return invalid
			}
			accounts[hx(m.Account)], entries[m.EntryID] = true, true
		}
		if room.HasPlace != accounts[hx(l.own.Account)] && (!room.HasPlace || room.WaitingCount == 0) {
			return invalid
		}
	}
	invitations := map[string]bool{}
	for _, inv := range state.Invitations {
		if len(inv.ID) != 32 || len(inv.Account) != 32 || len(inv.Device) != 32 || len(inv.Fingerprint) != 48 ||
			bytes.Equal(inv.Account, l.own.Account) || invitations[hx(inv.ID)] {
			return invalid
		}
		if c := inv.RoomContext; !c.Valid() || !bytes.Equal(c.FromHash, inv.Fingerprint) ||
			!bytes.Equal(c.ToHash, l.own.fingerprint()) {
			return invalid
		}
		invitations[hx(inv.ID)] = true
	}
	return nil
}
func (l *login) setLobby(state httpapi.LobbyState) error {
	if err := l.validateLobby(state); err != nil {
		return err
	}
	// The initial /state and the one /events reader are successive writers.
	sequence := int64(1)
	if previous := l.lobby.Load(); previous != nil {
		if state.Maintenance != previous.Maintenance && state.Maintenance.Revision <= previous.Maintenance.Revision {
			return stale
		}
		sequence = previous.sequence + 1
	}
	l.mergeProfiles([]store.MemberProfile{state.Profile}, false)
	l.lobby.Store(&lobbySnapshot{state, sequence})
	if r := l.active.Load(); state.Maintenance.Active && r != nil {
		if files, ok := r.files.(*library); ok {
			files.maintenance()
		}
	}
	return nil
}
func (l *login) mergeProfiles(list []store.MemberProfile, replace bool) {
	for {
		old := l.profiles.Load()
		next := map[string]store.MemberProfile{}
		if old != nil && !replace {
			next = maps.Clone(*old)
		}
		for _, p := range list {
			id := hx(p.ID)
			if old != nil {
				if known, ok := (*old)[id]; ok && known.ProfileRevision >= p.ProfileRevision {
					p = known
				}
			}
			next[id] = p
		}
		if l.profiles.CompareAndSwap(old, &next) {
			return
		}
	}
}
func (l *login) profile(id string) store.MemberProfile {
	if profiles := l.profiles.Load(); profiles != nil {
		return (*profiles)[id]
	}
	return store.MemberProfile{}
}
