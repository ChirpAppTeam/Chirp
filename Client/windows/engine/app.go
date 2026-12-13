//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"sort"
	"strings"
	"sync/atomic"
	"time"
)

// The control loop is the sole owner of account selection, enrollment,
// login, confirmations and room transitions. Network readers publish immutable
// projections. The audio path can always mute without waiting for a slow RPC.
type application struct {
	log             *clientLog
	clock           *networkClock
	dir, cache      string
	protect         protection
	transport       func() *http.Transport
	media           func() roomMedia
	notify          eventSink
	v               *vault
	site, proposal  *site
	t               *tunnel
	l               *login
	enroll          *enrollment
	plan            *roomPlan
	sas             *ceremony
	admin           *adminIntent
	resume          *continuity
	room            atomic.Pointer[admission]
	sequence        int64
	attemptedLaunch bool
}
type continuity struct {
	account, device string
	previous        []byte
	next            int64
	attempts        int
	expired         bool
}

func newApplication(dir string, p protection, notify eventSink) *application {
	e := &application{dir: dir, clock: newNetworkClock(), cache: filepath.Join(dir, "Transfers"), protect: p, notify: notify, transport: outerTransport, media: func() roomMedia { return newRTC() }}
	e.v, _ = loadVault(dir, p)
	if cleanTransfers(e.cache) != nil {
		notify("warning", obj{"error": cacheFailed})
	}
	return e
}

func (e *application) state() obj {
	// This component is single-writer. The UI may receive a timed event
	// while resuming an earlier task on its dispatcher.
	e.sequence++
	if e.v == nil {
		return obj{"corrupt": true, "sequence": e.sequence}
	}
	v := e.v
	db := v.snapshot()
	out := obj{"sequence": e.sequence, "clock": e.clock.read().view(), "locked": db == nil, "hello": len(v.wrapped) > 0}
	if db == nil {
		return out
	}
	if db.Launch != nil {
		out["restore"] = db.Launch.Enabled
		if d := db.lastIdentity(); d != nil && e.site == nil && e.l == nil {
			row := d.summary()
			row["scope"] = db.Last.scope()
			row["origin"] = db.Last.Origin
			out["lastLogin"] = row
		}
	}
	sites := []obj{}
	for scope, s := range db.Sites {
		row := s.view()
		row["scope"] = scope
		row["last"] = db.Last != nil && db.Last.same(s)
		sites = append(sites, row)
	}
	sort.Slice(sites, func(i, j int) bool {
		if sites[i]["last"] != sites[j]["last"] {
			return sites[i]["last"] == true
		}
		return sites[i]["origin"].(string) < sites[j]["origin"].(string)
	})
	out["sites"] = sites
	if e.site != nil {
		s := *e.site
		out["site"] = s.view()
		out["scope"] = s.scope()
		out["accounts"] = db.choices(s)
		out["pickup"] = db.Pickup[s.scope()] != nil
		if attempt, ok := db.Attempts[s.scope()]; ok {
			out["pairAttempt"] = attempt.view(db.Accounts[s.slot(attempt.Account)])
		}
	}
	if e.l != nil {
		out["me"] = e.l.identityView()
		out["lobby"] = e.l.lobbyView()
		out["directory"] = e.l.friendsView()
	}
	if v := e.resume; v != nil {
		out["reconnecting"] = !v.expired
		out["expired"] = v.expired
		out["attempts"] = v.attempts
	}
	return out
}
func (e *application) open(ctx context.Context, s site) error {
	if e.t != nil && e.t.site.same(s) && e.t.h2.CanTakeNewRequest() {
		return nil
	}
	if e.l != nil || e.sas != nil {
		return busy
	}
	e.closeTunnel()
	floor, err := e.v.snapshot().floor(s)
	if err != nil {
		return err
	}
	t, err := dial(ctx, s, floor, e.transport())
	if err != nil {
		return err
	}
	if err = e.v.remember(s, t.gen); err != nil {
		t.close()
		return err
	}
	t.log = e.log
	t.clock = e.clock
	e.t = t
	return nil
}
func (e *application) closeTunnel() {
	if e.t != nil {
		e.t.close()
		e.t = nil
	}
}
func (e *application) dropContinuity() {
	if e.resume != nil {
		clear(e.resume.previous)
		e.resume = nil
	}
}
func (e *application) abandonEnrollment() {
	if en := e.enroll; en != nil {
		en.device.wipe()
		clear(en.backup)
		e.enroll = nil
	}
}
func (e *application) forgetPlan() {
	if e.plan != nil {
		clear(e.plan.password)
		e.plan = nil
	}
}
func (e *application) disconnect(ctx context.Context, logout bool) {
	e.cancelSAS()
	e.admin.cancel()
	e.admin = nil
	e.forgetPlan()
	e.abandonEnrollment()
	e.leave(ctx)
	if l := e.l; l != nil {
		l.cancel(context.Canceled)
		if logout {
			_ = l.t.post(ctx, "/logout", nil, nil)
		}
		l.wg.Wait()
		clear(l.marker)
		e.l = nil
	}
	e.closeTunnel()
}
func (e *application) lock(ctx context.Context) error {
	e.dropContinuity()
	e.disconnect(ctx, true)
	e.site = nil
	e.proposal = nil
	if e.v != nil {
		e.v.wipe()
	}
	var err error
	e.v, err = loadVault(e.dir, e.protect)
	return err
}
func (e *application) erase(ctx context.Context) error {
	e.disconnect(ctx, true)
	e.dropContinuity()
	e.site = nil
	e.proposal = nil
	if e.v != nil {
		e.v.wipe()
	}
	e.v = nil
	file := filepath.Join(e.dir, "identities.v6")
	if err := os.Remove(file); err != nil && !os.IsNotExist(err) {
		return storeError
	}
	if err := cleanTransfers(e.cache); err != nil {
		return err
	}
	var err error
	e.v, err = loadVault(e.dir, e.protect)
	return err
}

func (e *application) selected(a arguments) (*device, error) {
	if e.site == nil || key(a.Account) == nil || key(a.Device) == nil {
		return nil, invalid
	}
	acc := e.v.snapshot().Accounts[e.site.slot(key(a.Account))]
	if acc != nil {
		for _, d := range []*device{acc.Active, acc.Pending} {
			if d != nil && hx(d.ID) == a.Device && hx(d.fingerprint()) == a.Fingerprint && hx(d.Account) == a.Account && d.Request == a.Request {
				return d, nil
			}
		}
	}
	return nil, changed
}
func (e *application) stage(ctx context.Context, approved identityReplacement) (obj, error) {
	if e.enroll == nil || e.site == nil || !e.site.same(e.enroll.site) {
		return nil, invalid
	}
	d := e.enroll.device
	if err := e.v.stage(*e.site, d, approved); err != nil {
		return nil, err
	}
	saved := e.v.snapshot().Accounts[e.site.slot(d.Account)].Pending
	e.abandonEnrollment()
	// Persist before attempting the request. A lost response leaves the
	// exact same certificate, request ID and name available for inspection.
	if err := e.open(ctx, *e.site); err != nil {
		return nil, err
	}
	return e.submitApplication(ctx, saved)
}

func (e *application) submitApplication(ctx context.Context, d *device) (obj, error) {
	r, err := e.t.receipt(ctx, d, true)
	if err == nil {
		return requestView(r), nil
	}
	// A timeout, a missing receipt and a rejected application are distinct.
	// Only the form validator can authorize editing an unsent registration.
	if d.Kind == "register" && status(err, http.StatusBadRequest) &&
		(errors.Is(err, invalid) || errors.Is(err, failure("RESERVED_NICKNAME"))) {
		if saveErr := e.v.update(func(db *database) error {
			v := db.slot(*e.site, d.Account).Pending
			if v == nil || v.Request != d.Request || v.Name != d.Name {
				return changed
			}
			v.Correctable = true
			return nil
		}); saveErr != nil {
			return nil, saveErr
		}
	}
	return nil, err
}
func (e *application) applicationStatus(ctx context.Context, op string, a arguments) (obj, error) {
	d, err := e.selected(a)
	if err != nil {
		return nil, err
	}
	if d.Request == "" || a.Request != d.Request {
		return nil, invalid
	}
	if err = e.open(ctx, *e.site); err != nil {
		return nil, err
	}
	r, err := e.t.receipt(ctx, d, false)
	missing := missingApplication(err)
	if op == "requestAgain" {
		if err != nil && !missing {
			return nil, err
		}
		if !missing && r.State != "rejected" {
			return requestView(r), nil
		}
		// Always retry an ambiguous delivery byte-for-byte. An administrator's
		// rejection ends a request, so resubmission needs a fresh ID.
		name := strings.TrimSpace(a.Name)
		if d.Kind == "register" && name == "" {
			name = d.Name
		}
		if d.Kind == "register" && !validName(name) || d.Kind == "recover" && name != "" {
			return nil, invalid
		}
		correcting := missing && d.Correctable
		if correcting && name == d.Name || !correcting && name != d.Name {
			return nil, invalid
		}
		if !missing || d.Correctable {
			err = e.v.update(func(db *database) error {
				v := db.slot(*e.site, d.Account).Pending
				if v == nil || v.Request != a.Request {
					return changed
				}
				if !missing {
					v.Request = hx(id())
				}
				v.Correctable = false
				v.Name = name
				return nil
			})
			if err != nil {
				return nil, err
			}
			d = e.v.snapshot().Accounts[e.site.slot(d.Account)].Pending
		}
		return e.submitApplication(ctx, d)
	}
	if missing {
		return nil, failure("APPLICATION_NOT_RECEIVED")
	}
	if err != nil {
		return nil, err
	}
	return requestView(r), nil
}
func missingApplication(err error) bool {
	return status(err, http.StatusNotFound) && errors.Is(err, failure("NOT_FOUND"))
}

func (e *application) forgetPending(ctx context.Context, a arguments) error {
	d, err := e.selected(a)
	if err != nil {
		return err
	}
	// A backup cannot activate a new account. Keep its sole device until
	// the site's receipt proves that no first activation is outstanding.
	if d.Kind == "register" {
		if err = e.open(ctx, *e.site); err != nil {
			return err
		}
		r, lookup := e.t.receipt(ctx, d, false)
		if lookup != nil && !missingApplication(lookup) {
			return lookup
		}
		if lookup == nil && r.State != "rejected" {
			return failure("ACTIVATION_REQUIRED")
		}
	}
	return e.v.update(func(db *database) error {
		slot := db.slot(*e.site, d.Account)
		if slot.Pending == nil || !bytes.Equal(slot.Pending.ID, d.ID) || slot.Pending.Request != a.Request || hx(slot.Pending.fingerprint()) != a.Fingerprint {
			return changed
		}
		slot.Pending.wipe()
		slot.Pending = nil
		return nil
	})
}
func (e *application) login(ctx context.Context, d *device, condition loginCondition) error {
	if err := e.clock.require(); err != nil {
		return err
	}
	if e.l != nil || e.sas != nil || e.site == nil || e.enroll != nil {
		return busy
	}
	if err := e.open(ctx, *e.site); err != nil {
		return err
	}
	l, err := e.t.signIn(ctx, e.v, d, condition)
	if err != nil {
		e.closeTunnel()
		return err
	}
	l.automatic = condition.idle || len(condition.previous) > 0
	e.l = l
	e.dropContinuity()
	l.watch(func(kind string, value any) {
		if l.ctx.Err() != nil {
			return
		}
		if kind == "lobby" {
			value = l.lobbyView()
		}
		e.notify(kind, value)
	})
	return nil
}
func (e *application) loginEnded() {
	l := e.l
	cause := context.Cause(l.ctx)
	// Only reconnect when the previous authenticated login can be proven.
	// Never carry over an admission, an approval, a room password or a draft.
	if transient(cause) && len(l.marker) == 32 {
		e.resume = &continuity{account: hx(l.own.Account), device: hx(l.own.ID), previous: bytes.Clone(l.marker), next: ticks() + 1000}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	e.disconnect(ctx, false)
	v := e.state()
	v["reason"] = errorCode(cause)
	e.notify("session", v)
}
func (e *application) reconnect(ctx context.Context, idle bool) error {
	v := e.resume
	if v == nil || v.expired != idle || e.l != nil || e.site == nil {
		return invalid
	}
	a := e.v.snapshot().Accounts[e.site.slot(key(v.account))]
	if a == nil || a.Active == nil || hx(a.Active.ID) != v.device {
		e.dropContinuity()
		return changed
	}
	cond := loginCondition{previous: v.previous}
	if idle {
		cond = loginCondition{idle: true}
	}
	err := e.login(ctx, a.Active, cond)
	if err == nil {
		return nil
	}
	var forgotten *forgottenLogin
	if !idle && errors.As(err, &forgotten) && len(e.v.wrapped) > 0 {
		clear(v.previous)
		v.previous = nil
		v.expired = true
	} else if !idle && transient(err) && v.attempts < 6 {
		v.attempts++
		v.next = ticks() + min(15000, int64(1000)<<v.attempts)
	} else {
		e.dropContinuity()
	}
	return err
}
func (e *application) review(fp string) error {
	l := e.l
	if unhex(fp, 48) == nil {
		return invalid
	}
	return e.v.update(func(db *database) error {
		a := db.slot(l.t.site, l.own.Account)
		i := slices.Index(a.Review, fp)
		if i < 0 {
			return changed
		}
		a.Review = slices.Delete(a.Review, i, i+1)
		return nil
	})
}
