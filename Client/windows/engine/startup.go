//go:build windows || (darwin && cgo && chirp_native)

package main

import "context"

// A launch preference lives inside the protected profile and identifies one
// exact promoted device. No continuity marker or login proof goes to disk.
type launchChoice struct {
	Slot, Device string
	Enabled      bool
}

func (db *database) lastIdentity() *device {
	last, choice := db.Last, db.Launch
	if last == nil || choice == nil || !db.Sites[last.scope()].same(*last) || db.Pickup[last.scope()] != nil {
		return nil
	}
	if _, pending := db.Attempts[last.scope()]; pending {
		return nil
	}
	if generation, err := db.floor(*last); err != nil || generation == 0 {
		return nil
	}
	acc := db.Accounts[choice.Slot]
	if acc == nil || acc.Active == nil || acc.Pending != nil {
		return nil
	}
	d := acc.Active
	if last.slot(d.Account) != choice.Slot || choice.Device != hx(d.ID) || d.Request != "" {
		return nil
	}
	return d
}
func (v *vault) changeLaunch(d *device, enabled bool) error {
	return v.update(func(db *database) error {
		choice := db.Launch
		if d != nil && (choice == nil || choice.Device != hx(d.ID) || db.Last == nil || db.Last.slot(d.Account) != choice.Slot) {
			return changed
		}
		if choice == nil || choice.Enabled == enabled {
			return unchanged
		}
		choice.Enabled = enabled
		return nil
	})
}
func (e *application) resumeSaved(ctx context.Context, a arguments) (obj, error) {
	if e.site != nil || e.enroll != nil || e.l != nil || e.sas != nil || e.resume != nil {
		return nil, busy
	}
	db := e.v.snapshot()
	d := db.lastIdentity()
	if d == nil || a.Scope != db.Last.scope() || hx(d.Account) != a.Account ||
		hx(d.ID) != a.Device || hx(d.fingerprint()) != a.Fingerprint || (a.Enabled && !db.Launch.Enabled) {
		return nil, changed
	}
	if a.Enabled {
		if e.attemptedLaunch {
			return nil, changed
		}
		e.attemptedLaunch = true
	}
	e.proposal = nil
	saved := *db.Last
	e.site = &saved
	// A cold launch has no in-memory continuity marker. Even a verified
	// local user must not take over another device without a separate prompt.
	if err := e.login(ctx, d, loginCondition{idle: true}); err != nil {
		e.site = nil
		e.closeTunnel()
		return nil, err
	}
	return e.state(), nil
}
