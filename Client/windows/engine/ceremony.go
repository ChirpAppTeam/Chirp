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
		parent = c.x.room.room.ctx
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
		c.x.end(c.stage != "confirming" || result.err != nil)
		e.notify("verification", obj{"id": hx(c.x.id), "stage": "cancelled", "purpose": c.x.purpose})
	}
}

func target(a arguments) (friend, error) {
	var v friend
	if a.Account != "" {
		v.Account = key(a.Account)
		if v.Account == nil {
			return v, invalid
		}
	}
	if a.Device != "" {
		v.ID = key(a.Device)
		if v.ID == nil {
			return v, invalid
		}
	}
	if a.Fingerprint != "" {
		v.Hash = unhex(a.Fingerprint, 48)
		if v.Hash == nil {
			return v, invalid
		}
	}
	return v, nil
}

func (e *application) startSAS(ctx context.Context, a arguments) (obj, error) {
	if e.sas != nil || e.site == nil || e.resume != nil || e.enroll != nil {
		return nil, busy
	}
	var x *verification
	var binding *roomVerification
	var err error
	l := e.l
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
		want, parseErr := target(a)
		if parseErr != nil {
			return nil, parseErr
		}
		if a.Link != "" {
			want, parseErr = l.t.site.verifyLink(strings.TrimSpace(a.Link))
			if parseErr != nil {
				return nil, parseErr
			}
		}
		binding = e.room.Load().verificationTarget(want)
		if a.Verification != "" && (binding == nil || a.Verification != binding.token()) {
			return nil, failure("VERIFICATION_ENDED")
		}
		if binding != nil {
			want = binding.peer
		}
		if a.Action == "friend" {
			if want.Account == nil {
				return nil, invalid
			}
			x, err = l.startFriend(ctx, want, nil)
			if status(err, 409) && errors.Is(err, failure("SAS_PEER_BUSY")) {
				matches, check := l.matchingInvitations(ctx, "", want)
				if check != nil {
					return nil, check
				}
				if err := binding.check(); err != nil {
					return nil, err
				}
				// Offer a unique crossed invitation, never auto-join or
				// silently retry an invitation to a busy device.
				if len(matches) != 1 {
					return obj{"conflict": len(matches)}, nil
				}
				incoming := l.invitationView(matches[0])
				if binding != nil {
					incoming["verification"] = binding.token()
				}
				return obj{"incoming": incoming}, nil
			}
		} else {
			if key(a.ID) == nil || want.Account == nil || want.ID == nil || want.Hash == nil {
				return nil, invalid
			}
			v, e := l.invitation(ctx, a.ID, want)
			if e != nil {
				return nil, e
			}
			if err := binding.check(); err != nil {
				return nil, err
			}
			if a.Action == "decline" {
				return obj{}, l.t.post(ctx, "/sas/decline", obj{"id": v.ID}, nil)
			}
			x, err = l.startFriend(ctx, want, v.ID)
		}
	default:
		return nil, invalid
	}
	if err != nil {
		return nil, err
	}
	if err = binding.check(); err != nil {
		x.end(true)
		return nil, err
	}
	x.room = binding
	c := &ceremony{x: x}
	e.sas = c
	c.run("exchanging", func(ctx context.Context) (obj, error) { return nil, x.exchange(ctx) })
	view := obj{"stage": "exchanging", "id": hx(x.id), "purpose": x.purpose, "qr": x.qr, "deadline": x.until}
	if binding != nil {
		view["entry"] = binding.room.entry
		view["verification"] = binding.token()
	}
	if x.purpose == "friend" {
		view["account"] = hx(x.expected.Account)
		view["accepted"] = x.initial != nil
	}
	if x.purpose == "candidate" {
		view["fingerprint"] = hx(digest(x.candidate))
	}
	return view, nil
}

func (e *application) confirmSAS(a arguments) error {
	c := e.sas
	if c == nil || hx(c.x.id) != a.ID || c.stage != "compare" {
		return invalid
	}
	x := c.x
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
	if err := x.room.check(); err != nil {
		e.cancelSAS()
		return err
	}
	c.cancel()
	result := <-c.done
	if result.err != nil && !errors.Is(result.err, context.Canceled) {
		e.sas = nil
		x.end(true)
		e.notify("verification", obj{"id": a.ID, "stage": "failed", "error": errorCode(result.err), "purpose": x.purpose})
		return failure("VERIFICATION_ENDED")
	}
	// A general exchange can become relevant to a waiting request while
	// the users are comparing. Never replace an existing room binding.
	if x.room == nil && x.purpose == "friend" {
		x.room = e.room.Load().verificationTarget(x.other)
	}
	c.run("confirming", func(ctx context.Context) (obj, error) {
		if x.room != nil {
			if !x.room.peer.same(x.other) {
				return nil, changed
			}
			if err := x.room.saveTrust(ctx, a.ID, false); err != nil {
				return nil, err
			}
		}
		data, err := x.confirm(ctx, a.Code, label, a.Replace)
		if err == nil && x.purpose == "friend" {
			if x.room != nil {
				err = x.room.saveTrust(ctx, a.ID, true)
			}
			if err == nil {
				err = x.login.refreshTrust(ctx)
			}
		}
		return data, err
	})
	return nil
}
func (e *application) nextSAS(result outcome) {
	c := e.sas
	x := c.x
	if result.err == nil && c.stage == "exchanging" {
		result.err = x.room.check()
	}
	if result.err == nil && c.stage == "exchanging" && ticks() < x.until {
		view := x.compareView()
		view["stage"] = "compare"
		view["deadline"] = x.until
		c.run("compare", func(ctx context.Context) (obj, error) { _, err := x.next(ctx, "watch"); return nil, err })
		e.notify("verification", view)
		return
	}
	e.sas = nil
	ok := result.err == nil && c.stage == "confirming"
	x.end(!ok)
	data := obj{"id": hx(x.id), "purpose": x.purpose, "stage": "complete", "result": result.value}
	if !ok {
		data["stage"] = "failed"
		if result.err == nil || (ticks() >= x.until && errors.Is(result.err, context.DeadlineExceeded)) {
			data["error"] = "VERIFICATION_ENDED"
		} else {
			data["error"] = errorCode(result.err)
		}
	}
	e.notify("verification", data)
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
