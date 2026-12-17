//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"image/png"
	"strings"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func profileView(v store.MemberProfile) obj {
	return obj{"account": hx(v.ID), "name": v.DisplayName, "revision": v.ProfileRevision, "avatar": v.AvatarRevision}
}
func roomConfig(v store.RoomConfig) obj {
	return obj{"room": v.RoomID, "name": v.DisplayName, "description": v.Description, "password": v.PasswordRequired, "default": v.IsDefault}
}
func requestView(v store.Request) obj {
	return obj{"request": v.ID, "kind": v.Kind, "account": hx(v.Account), "name": v.Name, "fingerprint": v.Fingerprint, "state": v.State}
}
func windowView(w store.MaintenanceWindow) obj {
	return obj{"active": w.Active, "revision": w.Revision, "start": w.StartedAt, "end": w.DeadlineAt}
}
func (l *login) invitationView(v httpapi.FriendInvitation) obj {
	c, r := v.RoomContext, l.active.Load()
	if c == nil || r == nil {
		return nil
	}
	r.gate.Lock()
	room := r.sasTarget(r.view.Load(), c.FromEntry)
	r.gate.Unlock()
	if room == nil || !room.matches(v) {
		return nil
	}
	out := obj{"id": hx(v.ID)}
	room.describe(out)
	return out
}
func (l *login) lobbyView() obj {
	state := l.lobby.Load()
	invitations := []obj{}
	for _, v := range state.Invitations {
		if row := l.invitationView(v); row != nil {
			invitations = append(invitations, row)
		}
	}
	rooms := []obj{}
	for _, room := range state.Rooms {
		item := roomConfig(room.RoomConfig)
		item["waiting"] = room.WaitingCount
		item["capacity"] = room.MaxMembers
		item["hasPlace"] = room.HasPlace
		people := []obj{}
		for _, p := range room.Members {
			account := hx(p.Account)
			people = append(people, obj{"entry": p.EntryID, "account": account, "name": p.DisplayName, "avatar": l.profile(account).AvatarRevision})
		}
		item["members"] = people
		rooms = append(rooms, item)
	}
	return obj{"sequence": state.sequence, "rooms": rooms, "invitations": invitations, "maintenance": windowView(state.Maintenance), "profile": profileView(l.profile(hx(l.own.Account)))}
}
func (l *login) identityView() obj {
	row := l.own.summary()
	row["name"] = l.profile(hx(l.own.Account)).DisplayName
	row["admin"] = l.user.Admin
	if l.user.Admin {
		row["expiry"] = l.t.expiry
	}
	if entry := l.v.snapshot().Accounts[l.t.site.slot(l.own.Account)]; entry != nil {
		row["reviews"] = entry.Review
	}
	return row
}
func validAvatar(b []byte) bool {
	if len(b) == 0 || len(b) > store.MaxAvatarBytes {
		return false
	}
	cfg, e := png.DecodeConfig(bytes.NewReader(b))
	if e != nil || cfg.Width != 240 || cfg.Height != 240 {
		return false
	}
	_, e = png.Decode(bytes.NewReader(b))
	return e == nil
}
func (l *login) avatar(ctx context.Context, account, revision string) (obj, error) {
	if key(account) == nil || unhex(revision, 48) == nil || l.profile(account).AvatarRevision != revision {
		return nil, changed
	}
	var b []byte
	if e := l.t.post(ctx, "/profile/avatar", obj{"account": key(account), "revision": revision}, &b); e != nil {
		return nil, e
	}
	p := l.profile(account)
	if hx(digest(b)) != revision || !validAvatar(b) || p.AvatarRevision != revision {
		return nil, invalid
	}
	// Backfill older profiles on the normal authenticated read. A failed
	// preview write must not prevent displaying the verified online photo.
	if bytes.Equal(p.ID, l.own.Account) {
		c := l.v.snapshot().Launch
		if c.matches(l.t.site.slot(p.ID), hx(l.own.ID)) &&
			(c.Avatar == nil || c.Avatar.Revision != revision || !bytes.Equal(c.Avatar.PNG, b)) {
			_ = l.saveProfile(p, b)
		}
	}
	return obj{"data": b}, nil
}
func (l *login) editProfile(ctx context.Context, op, name string, image []byte) (obj, error) {
	var v store.MemberProfile
	var data obj
	switch op {
	case "name":
		name = strings.TrimSpace(name)
		if !validName(name) {
			return nil, failure("INVALID_NAME")
		}
		data = obj{"name": name}
	case "avatar/set":
		if !validAvatar(image) {
			return nil, failure("INVALID_AVATAR")
		}
		data = obj{"image": image}
	case "avatar/delete":
		data = obj{}
	default:
		return nil, invalid
	}
	if e := l.t.post(ctx, "/profile/"+op, data, &v); e != nil {
		return nil, e
	}
	if !bytes.Equal(v.ID, l.own.Account) || !validProfile(v) ||
		op == "avatar/set" && v.AvatarRevision == "" || op == "avatar/delete" && v.AvatarRevision != "" {
		return nil, changed
	}
	l.mergeProfiles([]store.MemberProfile{v}, false)
	if op != "avatar/set" {
		image = nil
	}
	if e := l.saveProfile(v, image); e != nil {
		return nil, e
	}
	return profileView(v), nil
}

func (l *login) saveProfile(v store.MemberProfile, image []byte) error {
	return l.v.update(func(db *database) error {
		a := db.slot(l.t.site, v.ID)
		if a.Active == nil || !bytes.Equal(a.Active.ID, l.own.ID) {
			return changed
		}
		photoChanged := db.Launch.matches(l.t.site.slot(v.ID), hx(l.own.ID)) &&
			db.Launch.updateAvatar(v.AvatarRevision, image)
		if !photoChanged && a.Active.Name == v.DisplayName {
			return unchanged
		}
		a.Active.Name = v.DisplayName
		return nil
	})
}
