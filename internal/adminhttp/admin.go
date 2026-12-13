// Package adminhttp handles native administration inside one authenticated
// tunnel. Each mutation requires the same canonical request to be confirmed.
package adminhttp

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"sync"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

var ErrConfirm = errors.New("confirm operation")

// Only one intent is outstanding per tunnel. Keep a digest, never a password.
type Intent struct {
	mu      sync.Mutex
	pending confirmation
}

type confirmation struct {
	challenge string
	path      string
	digest    []byte
	until     time.Time
}

func (i *Intent) Handle(ctx context.Context, db *store.Store, site identity.Site, login, path, confirm string, wire []byte) (any, error) {
	m, err := db.Current(ctx, login)
	if err != nil {
		return nil, err
	}
	if !m.IsAdmin {
		return nil, store.ErrDenied
	}
	switch path {
	case "/admin/settings", "/admin/requests", "/admin/members", "/admin/rooms":
		if err = httprequest.Decode(wire, &struct{}{}); err != nil {
			return nil, err
		}
		switch path {
		case "/admin/requests":
			return db.Pending(ctx)
		case "/admin/members":
			return db.Devices(ctx, login, true)
		case "/admin/rooms":
			return db.Rooms(ctx)
		}
		open, err := db.Registration(ctx)
		if err != nil {
			return nil, err
		}
		window, err := db.Maintenance(ctx)
		return map[string]any{"registration": open, "maintenance": window}, err
	case "/admin/registration", "/admin/approve", "/admin/reject", "/admin/ban-account", "/admin/ban-device", "/admin/reset-name",
		"/admin/room/kick", "/admin/room/create", "/admin/room/rename", "/admin/room/description", "/admin/room/delete", "/admin/room/password", "/admin/room/clear-password", "/admin/maintenance":
	default:
		return nil, store.ErrNotFound
	}
	digest := identity.Hash(wire)
	if confirm == "" {
		var b [32]byte
		rand.Read(b[:])
		next := confirmation{hex.EncodeToString(b[:]), path, digest, time.Now().Add(time.Minute)}
		i.mu.Lock()
		i.pending = next
		i.mu.Unlock()
		return map[string]any{"challenge": next.challenge, "operation": path, "digest": digest}, ErrConfirm
	}
	i.mu.Lock()
	pending := i.pending
	i.pending = confirmation{}
	i.mu.Unlock()
	if confirm != pending.challenge || path != pending.path || !bytes.Equal(pending.digest, digest) || !time.Now().Before(pending.until) {
		return nil, store.ErrDenied
	}
	switch path {
	case "/admin/registration":
		var a struct {
			Open bool `cbor:"open"`
		}
		if err = httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		return nil, db.SetRegistration(ctx, login, a.Open)
	case "/admin/approve", "/admin/reject":
		var a struct {
			Request     string `cbor:"request"`
			Fingerprint string `cbor:"fingerprint"`
		}
		if err = httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		return nil, db.Decide(ctx, site, login, a.Request, a.Fingerprint, path == "/admin/approve")
	case "/admin/ban-account", "/admin/reset-name":
		var a struct {
			Account []byte `cbor:"account"`
		}
		if err = httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		if len(a.Account) != 32 {
			return nil, store.ErrInvalid
		}
		if path == "/admin/reset-name" {
			return db.ResetDisplayName(ctx, login, hex.EncodeToString(a.Account))
		}
		return nil, db.Ban(ctx, login, hex.EncodeToString(a.Account), nil)
	case "/admin/ban-device":
		var a struct {
			Account []byte `cbor:"account"`
			Device  []byte `cbor:"device"`
		}
		if err = httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		if len(a.Device) != 32 {
			return nil, store.ErrInvalid
		}
		return nil, db.Ban(ctx, login, hex.EncodeToString(a.Account), a.Device)
	case "/admin/room/kick":
		var a struct {
			Room  string `cbor:"room"`
			Entry string `cbor:"entry_id"`
		}
		if err = httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		places, err := db.Places(ctx, a.Room)
		if err != nil {
			return nil, err
		}
		for _, p := range places {
			if p.Entry == a.Entry {
				return nil, db.RemoveAdmission(ctx, login, store.Member{ID: p.Account, LoginID: p.Login}, a.Room, a.Entry)
			}
		}
		return nil, store.ErrNotFound
	case "/admin/room/create":
		var a struct {
			Name string `cbor:"name"`
		}
		if err = httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		return db.CreateRoom(ctx, login, a.Name)
	case "/admin/room/rename":
		var a struct {
			Room string `cbor:"room"`
			Name string `cbor:"name"`
		}
		if err = httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		return db.RenameRoom(ctx, login, a.Room, a.Name)
	case "/admin/room/description":
		var a struct {
			Room        string `cbor:"room"`
			Description string `cbor:"description"`
		}
		if err = httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		return db.SetRoomDescription(ctx, login, a.Room, a.Description)
	case "/admin/room/password":
		var a struct {
			Room     string `cbor:"room"`
			Password string `cbor:"password"`
		}
		if err = httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		return db.SetRoomPassword(ctx, login, a.Room, a.Password)
	case "/admin/room/delete", "/admin/room/clear-password":
		var a struct {
			Room string `cbor:"room"`
		}
		if err = httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		if path == "/admin/room/delete" {
			return nil, db.DeleteRoom(ctx, login, a.Room)
		}
		return db.ClearRoomPassword(ctx, login, a.Room)
	case "/admin/maintenance":
		var a struct {
			Revision int64 `cbor:"revision"`
			Minutes  int   `cbor:"minutes"`
		}
		if err = httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		return db.SetMaintenance(ctx, login, a.Revision, a.Minutes)
	}
	return nil, store.ErrNotFound
}
