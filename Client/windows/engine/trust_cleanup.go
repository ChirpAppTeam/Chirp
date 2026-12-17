//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"maps"
	"slices"
)

type forgetDevice struct {
	Device      string `json:"device"`
	Fingerprint string `json:"fingerprint"`
}
type forgetPreview struct {
	token    string
	version  int64
	selected []forgetDevice
}

// Commands run on the desktop actor. Read the room's immutable target and
// briefly snapshot the live roster, never the actor-owned candidate pointer.
func (e *application) protectedDevices() map[string]bool {
	busy := map[string]bool{hx(e.l.own.ID): true}
	if r := e.l.active.Load(); r != nil {
		if s := r.view.Load(); s != nil {
			for _, p := range s.Members {
				busy[hx(p.Device)] = true
			}
			for _, p := range s.Waiting {
				if slices.Contains(s.Target, p.Entry) {
					busy[hx(p.Device)] = true
				}
			}
		}
		r.gate.Lock()
		if r.live != nil {
			for _, p := range r.live.members {
				busy[hx(p.Device)] = true
			}
		}
		r.gate.Unlock()
	}
	if c := e.sas; c != nil && c.x.room != nil {
		busy[hx(c.x.room.other.ID)] = true
	}
	return busy
}

func (e *application) forgettable() map[string]trustRecord {
	l := e.l
	busy := e.protectedDevices()
	d := l.auth.Load()
	db := l.v.snapshot()
	out := make(map[string]trustRecord)
	for k, r := range d.book.devices {
		if r.State != seenDevice || busy[k] || bytes.Equal(r.Account, l.own.Account) {
			continue
		}
		h := db.History[l.t.site.slot(r.Account)]
		p, result := d.eligibility(hx(r.Account), r.ID)
		if h.Banned || h.Revoked[k] || result != "eligible" || !r.matches(p.friend) {
			continue
		}
		out[k] = r
	}
	return out
}

func (e *application) forgetSelection(b trustBook, selection []forgetDevice) (map[string]trustRecord, []string, error) {
	if len(selection) == 0 || len(selection) > len(b.devices) {
		return nil, nil, invalid
	}
	next := maps.Clone(b.devices)
	eligible := e.forgettable()
	roots := make(map[string]bool)
	for _, f := range selection {
		r, ok := eligible[f.Device]
		if !ok || f.Fingerprint != hx(r.Hash) || !sameRecord(next[f.Device], r) {
			return nil, nil, trustChanged
		}
		delete(next, f.Device)
		roots[hx(r.Account)] = true
	}
	for _, r := range next {
		delete(roots, hx(r.Account))
	}
	lost := slices.Sorted(maps.Keys(roots))
	if lost == nil {
		lost = []string{}
	}
	return next, lost, nil
}
func (e *application) trustCommand(ctx context.Context, op string, a arguments) (obj, error) {
	l := e.l
	l.refreshMu.Lock()
	defer l.refreshMu.Unlock()
	if op == "forgetSeen" {
		p := l.preview
		l.preview = nil
		if !a.Confirmed || p == nil || p.token != a.Token || len(a.Devices) != 0 {
			return nil, trustChanged
		}
		_, err := l.changeTrust(ctx, trustEdit{forget: true, apply: func(b trustBook, next map[string]trustRecord) error {
			if b.version != p.version {
				return trustChanged
			}
			_, _, err := e.forgetSelection(b, p.selected)
			if err != nil {
				return err
			}
			for _, target := range p.selected {
				delete(next, target.Device)
			}
			return nil
		}, check: func() error {
			busy := e.protectedDevices()
			for _, target := range p.selected {
				if busy[target.Device] {
					return trustChanged
				}
			}
			return nil
		}})
		if err != nil {
			return nil, err
		}
		return obj{}, nil
	}
	l.preview = nil
	b, err := l.loadTrust(ctx)
	if err != nil {
		return nil, err
	}
	devices := []obj{}
	for _, r := range orderedRecords(e.forgettable()) {
		devices = append(devices, obj{"account": hx(r.Account), "name": l.profile(hx(r.Account)).DisplayName, "device": hx(r.ID), "fingerprint": hx(r.Hash)})
	}
	out := obj{"used": b.used, "limit": trustLimit, "devices": devices}
	if op == "previewForget" {
		next, roots, err := e.forgetSelection(b, a.Devices)
		if err != nil {
			return nil, err
		}
		plain, err := encodeTrust(l.own.Account, next)
		if err != nil {
			return nil, err
		}
		defer clear(plain)
		p := &forgetPreview{token: hx(id()), version: b.version, selected: slices.Clone(a.Devices)}
		l.preview = p
		out["token"], out["version"], out["releasedBytes"], out["forgottenRoots"] = p.token, b.version, b.used-len(plain), roots
	}
	return out, nil
}
