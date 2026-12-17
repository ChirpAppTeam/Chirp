//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"strings"
	"sync/atomic"
	"unicode"
	"unicode/utf8"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type adminIntent struct {
	owner               *login
	id, path, challenge string
	body                []byte
	expected            adminResult
	until               int64
	used                atomic.Bool
}

// Only non-secret fields needed to correlate a typed response. Capture these
// from the actual canonical request, never a second submission of the form.
type adminResult struct {
	room, name, description, account string
	revision                         int64
	minutes                          int
}

func expectedAdminResult(args obj) (a adminResult) {
	a.room, _ = args["room"].(string)
	a.name, _ = args["name"].(string)
	a.description, _ = args["description"].(string)
	if a.description == "" {
		a.description = store.DefaultRoomDescription
	}
	account, _ := args["account"].([]byte)
	a.account = hx(account)
	a.revision, _ = args["revision"].(int64)
	a.minutes, _ = args["minutes"].(int)
	return a
}

func (i *adminIntent) accepts(reply any) bool {
	a := i.expected
	switch v := reply.(type) {
	case *store.MemberProfile:
		return i.path == "/admin/reset-name" && validProfile(*v) && a.account == hx(v.ID)
	case *store.MaintenanceWindow:
		return i.path == "/admin/maintenance" && validMaintenance(*v) && v.Revision == a.revision+1 &&
			v.Active == (a.minutes > 0) && (!v.Active || v.DeadlineAt-v.StartedAt >= int64(a.minutes)*60)
	case *store.RoomConfig:
		if !validRoomConfig(*v) || i.path != "/admin/room/create" && v.RoomID != a.room {
			return false
		}
		switch i.path {
		case "/admin/room/create":
			return !v.IsDefault && !v.PasswordRequired && v.DisplayName == a.name
		case "/admin/room/rename":
			return v.DisplayName == a.name
		case "/admin/room/description":
			return v.Description == a.description
		case "/admin/room/password", "/admin/room/clear-password":
			return v.PasswordRequired == (i.path == "/admin/room/password")
		}
	case nil:
		// postBytes checked the exact empty response map.
		switch i.path {
		case "/admin/registration", "/admin/approve", "/admin/reject", "/admin/ban-device", "/admin/ban-account", "/admin/room/kick", "/admin/room/delete":
			return true
		}
	}
	return false
}

func (i *adminIntent) cancel() {
	if i != nil && !i.used.Swap(true) {
		clear(i.body)
	}
}
func (l *login) prepare(ctx context.Context, action string, args obj) (*adminIntent, error) {
	if !l.user.Admin || l.ctx.Err() != nil {
		return nil, denied
	}
	switch action {
	case "registration", "approve", "reject", "ban-account", "ban-device", "reset-name", "room/kick", "room/create", "room/rename", "room/description", "room/delete", "room/password", "room/clear-password", "maintenance":
	default:
		return nil, invalid
	}
	path := "/admin/" + action
	body, e := enc.Marshal(args)
	if e != nil {
		return nil, invalid
	}
	until := ticks() + 60000
	// Keep confirmation bytes independent of outstanding HTTP/2 writes.
	err := l.t.postBytes(ctx, path, bytes.Clone(body), "", nil)
	var cause *serviceError
	if !errors.As(err, &cause) || cause.status != 428 {
		if err == nil {
			err = invalid
		}
		clear(body)
		return nil, err
	}
	var reply struct {
		Challenge string `cbor:"challenge"`
		Operation string `cbor:"operation"`
		Digest    []byte `cbor:"digest"`
	}
	if unpack(cause.wire, &reply) != nil || reply.Operation != path || key(reply.Challenge) == nil || !bytes.Equal(reply.Digest, digest(body)) {
		clear(body)
		return nil, changed
	}
	return &adminIntent{owner: l, id: hx(id()), path: path, challenge: reply.Challenge, body: body, expected: expectedAdminResult(args), until: until}, nil
}
func (l *login) commit(ctx context.Context, i *adminIntent) error {
	if i == nil || i.owner != l || i.used.Swap(true) {
		return denied
	}
	defer clear(i.body)
	if l.ctx.Err() != nil || !l.user.Admin {
		return denied
	}
	if ticks() >= i.until {
		return failure("CONFIRMATION_EXPIRED")
	}
	var reply any
	switch i.path {
	case "/admin/reset-name":
		reply = &store.MemberProfile{}
	case "/admin/room/create", "/admin/room/rename", "/admin/room/description", "/admin/room/password", "/admin/room/clear-password":
		reply = &store.RoomConfig{}
	case "/admin/maintenance":
		reply = &store.MaintenanceWindow{}
	}
	if e := l.t.postBytes(ctx, i.path, bytes.Clone(i.body), i.challenge, reply); e != nil {
		var service *serviceError
		if !errors.As(e, &service) {
			return failure("ADMIN_RESULT_UNCERTAIN")
		}
		return e
	}
	if !i.accepts(reply) {
		return failure("ADMIN_RESULT_UNCERTAIN")
	}
	if i.path == "/admin/room/delete" {
		if r := l.active.Load(); r != nil && r.room == i.expected.room {
			r.stop(noRoom)
		}
	}
	if i.path == "/admin/room/kick" {
		var body map[string]string
		if unpack(i.body, &body) != nil {
			return invalid
		}
		if r := l.active.Load(); r != nil && body["room"] == r.room {
			r.withdraw(func(p store.Place) bool { return p.Entry == body["entry_id"] })
		}
	}
	if i.path == "/admin/ban-device" || i.path == "/admin/ban-account" {
		var a map[string][]byte
		if unpack(i.body, &a) != nil {
			return invalid
		}
		l.refreshMu.Lock()
		defer l.refreshMu.Unlock()
		e := l.v.recordDenial(l.t, a["account"], a["device"], i.path == "/admin/ban-account", i.path == "/admin/ban-device")
		if e != nil {
			l.cancel(e)
			return e
		}
		l.prune()
	}
	if profile, ok := reply.(*store.MemberProfile); ok {
		l.mergeProfiles([]store.MemberProfile{*profile}, false)
	}
	return nil
}

type adminForm struct {
	Action, Account, Device, Room, Entry, Name, Description, Password, Request, Fingerprint string
	Open                                                                                    bool
	Revision                                                                                int64
	Minutes                                                                                 int
}

func (a adminForm) body() (obj, error) {
	if strings.HasPrefix(a.Action, "room/") && a.Action != "room/create" && !store.ValidRoomID(a.Room) {
		return nil, invalid
	}
	switch a.Action {
	case "registration":
		return obj{"open": a.Open}, nil
	case "approve", "reject":
		if key(a.Request) != nil && unhex(a.Fingerprint, 48) != nil {
			return obj{"request": a.Request, "fingerprint": a.Fingerprint}, nil
		}
	case "ban-account", "reset-name":
		if key(a.Account) != nil {
			return obj{"account": key(a.Account)}, nil
		}
	case "ban-device":
		if key(a.Account) != nil && key(a.Device) != nil {
			return obj{"account": key(a.Account), "device": key(a.Device)}, nil
		}
	case "room/kick":
		if key(a.Entry) != nil {
			return obj{"room": a.Room, "entry_id": a.Entry}, nil
		}
	case "room/create", "room/rename":
		name := strings.TrimSpace(a.Name)
		if validRoomName(name) {
			o := obj{"name": name}
			if a.Action == "room/rename" {
				o["room"] = a.Room
			}
			return o, nil
		}
	case "room/description":
		s := strings.TrimSpace(strings.ReplaceAll(a.Description, "\r\n", "\n"))
		if validRoomDescription(s) {
			return obj{"room": a.Room, "description": s}, nil
		}
	case "room/password":
		n := utf8.RuneCountInString(a.Password)
		if n >= 8 && n <= 128 && len(a.Password) <= 512 && utf8.ValidString(a.Password) && strings.IndexFunc(a.Password, unicode.IsControl) < 0 {
			return obj{"room": a.Room, "password": a.Password}, nil
		}
	case "room/clear-password", "room/delete":
		if a.Action != "room/delete" || a.Room != store.DefaultRoomID {
			return obj{"room": a.Room}, nil
		}
	case "maintenance":
		if a.Revision >= 0 && a.Minutes >= 0 && a.Minutes <= 1440 {
			return obj{"revision": a.Revision, "minutes": a.Minutes}, nil
		}
	}
	return nil, invalid
}
func (l *login) devices(ctx context.Context, all bool) ([]obj, error) {
	path := "/devices"
	if all {
		if !l.user.Admin {
			return nil, denied
		}
		path = "/admin/members"
	}
	var list []store.DeviceInfo
	if e := l.t.post(ctx, path, nil, &list); e != nil {
		return nil, e
	}
	return l.deviceRows(list, all)
}
func (l *login) deviceRows(list []store.DeviceInfo, all bool) ([]obj, error) {
	seen := map[string]bool{}
	rows := make([]obj, 0, len(list))
	for _, d := range list {
		self := bytes.Equal(l.own.ID, d.Device)
		if len(d.Account) != 32 || len(d.Device) != 32 || len(d.Fingerprint) != 48 || !validName(d.Name) || seen[hx(d.Device)] ||
			(!all || self) && !bytes.Equal(d.Account, l.own.Account) || self && !bytes.Equal(d.Fingerprint, l.own.fingerprint()) {
			return nil, changed
		}
		seen[hx(d.Device)] = true
		rows = append(rows, obj{"id": hx(d.Device), "account": hx(d.Account), "name": d.Name, "fingerprint": hx(d.Fingerprint), "banned": d.Banned, "revoked": d.Revoked, "self": self})
	}
	if !seen[hx(l.own.ID)] {
		return nil, changed
	}
	return rows, nil
}
func (l *login) admin(ctx context.Context) (obj, error) {
	if !l.user.Admin {
		return nil, denied
	}
	var settings struct {
		Registration bool                    `cbor:"registration"`
		Maintenance  store.MaintenanceWindow `cbor:"maintenance"`
	}
	var requests []store.Request
	var rooms []store.RoomConfig
	if e := l.t.post(ctx, "/admin/settings", nil, &settings); e != nil {
		return nil, e
	}
	if e := l.t.post(ctx, "/admin/requests", nil, &requests); e != nil {
		return nil, e
	}
	if e := l.t.post(ctx, "/admin/rooms", nil, &rooms); e != nil {
		return nil, e
	}
	members, e := l.devices(ctx, true)
	if e != nil {
		return nil, e
	}
	if !validMaintenance(settings.Maintenance) || requests == nil || rooms == nil {
		return nil, invalid
	}
	apps, config := []obj{}, []obj{}
	seenRequests, seenRooms := map[string]bool{}, map[string]bool{}
	for _, v := range requests {
		if key(v.ID) == nil || seenRequests[v.ID] || v.State != "pending" || v.Kind != "register" && v.Kind != "recover" ||
			!validName(v.Name) || len(v.Account) != 32 || unhex(v.Fingerprint, 48) == nil {
			return nil, invalid
		}
		seenRequests[v.ID] = true
		apps = append(apps, requestView(v))
	}
	for _, room := range rooms {
		if !validRoomConfig(room) || seenRooms[room.RoomID] {
			return nil, invalid
		}
		seenRooms[room.RoomID] = true
		config = append(config, roomConfig(room))
	}
	if !seenRooms[store.DefaultRoomID] {
		return nil, invalid
	}
	return obj{"registration": settings.Registration, "maintenance": windowView(settings.Maintenance), "requests": apps, "members": members, "rooms": config, "expiry": l.t.expiry}, nil
}
