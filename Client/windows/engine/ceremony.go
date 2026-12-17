//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"strings"
	"time"
)

type ceremony struct {
	x      *verification
	stage  string
	cancel context.CancelFunc
	done   chan outcome
}
type outcome struct {
	value obj
	err   error
}

func (c *ceremony) run(stage string, fn func(context.Context) (obj, error)) {
	parent := context.Background()
	if c.x.login != nil {
		parent = c.x.login.ctx
	}
	if c.x.room != nil {
		parent = c.x.room.ctx
	}
	ctx, cancel := context.WithTimeout(parent, time.Duration(max(0, c.x.until-ticks()))*time.Millisecond)
	done := make(chan outcome, 1)
	c.stage, c.cancel, c.done = stage, cancel, done
	go func() {
		defer cancel()
		result, err := fn(ctx)
		done <- outcome{result, err}
	}()
}
func (e *application) cancelSAS() {
	if c := e.sas; c != nil {
		e.sas = nil
		c.cancel()
		result := <-c.done
		e.finishSAS(c.x, c.stage != "confirming" || result.err != nil, c.x.event("cancelled", nil))
	}
}

func (x *verification) event(stage string, view obj) obj {
	if view == nil {
		view = obj{}
	}
	view["stage"], view["id"], view["purpose"] = stage, hx(x.id), x.purpose
	view["source"], view["saved"] = x.purpose, x.saved
	if x.room != nil {
		x.room.describe(view)
	}
	return view
}

// Preserve the local decision even if a leave or cancel races the watch.
// A mismatch ends only this exchange and never writes to the trust book.
func (e *application) finishSAS(x *verification, cancel bool, view obj) {
	if x.room != nil && x.room.release() {
		cancel = true
		view = x.event("failed", obj{"error": "SAS_MISMATCH"})
	}
	x.end(cancel)
	e.notify("verification", view)
}

func (e *application) startSAS(ctx context.Context, a arguments) (obj, error) {
	if e.sas != nil || e.site == nil || e.resume != nil || e.enroll != nil {
		return nil, busy
	}
	var x *verification
	var err error
	l := e.l
	if a.Verification != "" && (a.Link != "" || a.Action == "candidate" || a.Action == "issuer") {
		return nil, invalid
	}
	switch a.Action {
	case "candidate":
		if err = e.clock.require(); err != nil {
			return nil, err
		}
		if l != nil {
			return nil, invalid
		}
		if err = e.open(ctx, *e.site); err != nil {
			return nil, err
		}
		x, err = e.t.startDevice(ctx, e.v)
	case "issuer":
		if l == nil {
			return nil, noLogin
		}
		x, err = l.joinDevice(ctx, strings.TrimSpace(a.Link))
	case "friend", "accept", "decline":
		if l == nil {
			return nil, noLogin
		}
		if a.Link != "" || a.Verification == "" {
			return nil, verificationEnded
		}
		want := friend{Account: key(a.Account), ID: key(a.Device), Hash: unhex(a.Fingerprint, 48)}
		if want.Account == nil || want.ID == nil || want.Hash == nil {
			return nil, invalid
		}
		room, lookupErr := e.room.Load().verificationFor(want, a.Verification)
		if lookupErr != nil || room.r.l != l || !room.site.same(*e.site) {
			return nil, verificationEnded
		}
		if a.Action == "friend" {
			if a.ID != "" {
				return nil, invalid
			}
			x, err = room.startFriend(ctx, nil)
			if status(err, 409) && errors.Is(err, failure("SAS_PEER_BUSY")) {
				invite, check := room.findInvitation(ctx)
				if check != nil {
					return nil, check
				}
				// Offer a unique crossed invitation, never auto-join or
				// silently retry an invitation to a busy device.
				if invite == nil {
					return obj{"busy": true}, nil
				}
				incoming := l.invitationView(*invite)
				if incoming == nil {
					return nil, verificationEnded
				}
				return obj{"incoming": incoming}, nil
			}
		} else {
			if key(a.ID) == nil {
				return nil, invalid
			}
			v, lookupErr := room.findInvitation(ctx)
			if lookupErr != nil {
				return nil, lookupErr
			}
			if v == nil || hx(v.ID) != a.ID || l.invitationView(*v) == nil {
				return nil, verificationEnded
			}
			if a.Action == "decline" {
				return obj{}, l.t.post(ctx, "/sas/decline", obj{"id": v.ID}, nil)
			}
			x, err = room.startFriend(ctx, v.ID)
		}
	default:
		return nil, invalid
	}
	if err != nil {
		return nil, err
	}
	c := &ceremony{x: x}
	e.sas = c
	view := x.event("exchanging", obj{"deadline": x.until})
	if x.purpose == "friend" {
		view["accepted"] = x.initial != nil
	}
	if x.purpose == "candidate" {
		view["qr"], view["fingerprint"] = x.qr, hx(digest(x.candidate))
	}
	c.run("exchanging", func(ctx context.Context) (obj, error) { return nil, x.exchange(ctx) })
	return view, nil
}

func (e *application) confirmSAS(a arguments) error {
	c := e.sas
	if c == nil || hx(c.x.id) != a.ID || c.stage != "compare" {
		return invalid
	}
	x := c.x
	if x.room != nil && x.room.token != a.Verification || x.room == nil && a.Verification != "" {
		return verificationEnded
	}
	if err := x.checkRoom(); err != nil && err != roomChanging {
		return err
	}
	if x.purpose != "friend" {
		if err := e.clock.require(); err != nil {
			return err
		}
	}
	label := strings.TrimSpace(a.Label)
	if a.Code != x.code || a.Replace != x.replacing || a.ReplacePending != x.replacingPending {
		return changed
	}
	if x.purpose == "friend" && !validLabel(label) {
		return failure("INVALID_LABEL")
	}
	if !x.room.compare(0) {
		return verificationEnded
	}
	c.cancel()
	result := <-c.done
	if result.err != nil && !errors.Is(result.err, context.Canceled) {
		e.nextSAS(result)
		return verificationEnded
	}
	c.run("confirming", func(ctx context.Context) (obj, error) {
		return x.confirm(ctx, a.Code, label, a.Replace)
	})
	return nil
}
func (e *application) nextSAS(result outcome) {
	c := e.sas
	x := c.x
	if result.err == nil {
		if err := x.checkRoom(); err != nil && err != roomChanging {
			result.err = err
		}
	}
	if result.err == nil && c.stage == "exchanging" && ticks() < x.until && x.room.compare(x.until) {
		view := x.event("compare", x.compareView())
		view["deadline"] = x.until
		c.run("compare", func(ctx context.Context) (obj, error) { _, err := x.next(ctx, "watch"); return nil, err })
		e.notify("verification", view)
		return
	}
	e.sas = nil
	ok := result.err == nil && c.stage == "confirming"
	data := x.event("complete", obj{"result": result.value})
	if !ok {
		data["stage"] = "failed"
		if ticks() >= x.until {
			data["error"] = "VERIFICATION_EXPIRED"
		} else if result.err == nil || errors.Is(result.err, context.Canceled) {
			data["error"] = "VERIFICATION_ENDED"
		} else {
			data["error"] = errorCode(result.err)
		}
	}
	e.finishSAS(x, !ok, data)
	if e.l != nil {
		e.notify("friends", e.l.friendsView())
		e.notify("identity", e.l.identityView())
	} else {
		e.notify("session", e.state())
	}
}
func (l *login) changeFriend(ctx context.Context, a arguments) error {
	if a.Action != "rename" && a.Action != "remove" {
		return invalid
	}
	for _, v := range l.auth.Load().friends {
		if bytes.Equal(v.Account, key(a.Account)) && hx(v.ID) == a.Device && hx(v.Hash) == a.Fingerprint && (a.Action == "remove" || v.Label == a.Previous) {
			return l.editFriend(ctx, a.Action, v, a.Label)
		}
	}
	return changed
}
