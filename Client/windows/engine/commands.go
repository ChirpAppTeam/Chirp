//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"context"
	"crypto/subtle"
	"strings"
	"time"
)

type command struct {
	ID   int64
	Op   string
	Args arguments
}
type arguments struct {
	Session, Result                                                                                      string
	RosterRevision, EventID                                                                              uint64
	Devices                                                                                              []forgetDevice
	Token                                                                                                string
	Confirmed                                                                                            bool
	Attempt, Track                                                                                       string
	Verification                                                                                         string
	ID, Action, Name, Scope, Link, Code, Account, Device, Fingerprint, Request, Replace, Label, Previous string
	Room, Password, Entry, Group, Audience, Text, Path, Mime, Revision, ReplacePending                   string
	Data, Packet, Secret                                                                                 []byte
	Epoch                                                                                                uint64
	Index, Maintenance                                                                                   int64
	AudioLevel                                                                                           byte
	Enabled, Thumb                                                                                       bool
	Form                                                                                                 adminForm
}

func (a *arguments) wipe() { clear(a.Data); clear(a.Secret); clear(a.Packet) }
func (e *application) command(ctx context.Context, c command) (value any, err error) {
	if op, ok := logActions[c.Op]; ok {
		finish := e.log.measure(op)
		defer func() { finish(err) }()
	}
	a := c.Args
	switch c.Op {
	case "logs":
		return e.logging(ctx, a)
	case "retryClock":
		e.clock.manual()
		return nil, nil
	case "state":
		return e.state(), nil
	case "erase":
		if a.Action != "erase-all-local-identities" {
			return nil, denied
		}
		// A late confirmation cannot erase an account which has since
		// signed in, resumed, started pairing or entered a room.
		if e.l != nil || e.resume != nil || e.sas != nil || e.room.Load() != nil {
			return nil, busy
		}
		if err := e.erase(ctx); err != nil {
			return nil, err
		}
		return e.state(), nil
	case "logout", "lock":
		e.attemptedLaunch = true
		var saveErr error
		if c.Op == "logout" && e.v != nil && e.v.snapshot() != nil {
			saveErr = e.v.changeLaunch(nil, false)
		}
		if err := e.lock(ctx); err != nil {
			return nil, err
		}
		if saveErr != nil {
			return nil, saveErr
		}
		return e.state(), nil
	case "shutdown":
		e.disconnect(ctx, true)
		e.dropContinuity()
		return nil, nil
	}
	if e.v == nil {
		return nil, storeError
	}
	switch c.Op {
	case "helloBox":
		if len(e.v.wrapped) != 256 {
			return nil, invalid
		}
		return obj{"data": e.v.wrapped}, nil
	case "unlock":
		if err := e.v.unlock(a.Secret); err != nil {
			return nil, err
		}
		return e.state(), nil
	}
	db := e.v.snapshot()
	if db == nil {
		return nil, failure("HELLO_KEY_UNAVAILABLE")
	}
	if l := e.l; l != nil && c.Op != "stopReconnect" && c.Op != "cancelSAS" && c.Op != "leave" {
		if err := l.requireCurrent(); err != nil {
			return nil, err
		}
		// Session termination must also interrupt a slow UI request. The
		// leave path uses its own deadline to retrieve the release receipt.
		request, cancel := context.WithCancel(ctx)
		stop := context.AfterFunc(l.ctx, cancel)
		defer stop()
		defer cancel()
		ctx = request
	}
	switch c.Op {
	case "prepareHello":
		b, err := e.v.prepareHello(a.Data)
		return obj{"data": b}, err
	case "setHello":
		if err := e.v.setHello(a.Secret, a.Enabled); err != nil {
			return nil, err
		}
		return e.state(), nil
	case "stopReconnect":
		// A user may have clicked Back just as the background sign-in
		// succeeded. Do not leave a hidden authenticated login in that case.
		if e.l != nil && e.l.automatic {
			e.disconnect(ctx, true)
		}
		e.dropContinuity()
		return e.state(), nil
	case "checkHello", "resumeIdle":
		if len(a.Secret) != 32 || subtle.ConstantTimeCompare(a.Secret, e.v.secret) != 1 {
			return nil, denied
		}
		if c.Op == "checkHello" {
			return nil, nil
		}
		if err := e.reconnect(ctx, true); err != nil {
			return nil, err
		}
		return e.state(), nil
	case "cancelSAS":
		if e.sas == nil || hx(e.sas.x.id) != a.ID || a.Verification != "" && (e.sas.x.room == nil || a.Verification != e.sas.x.room.token) {
			return nil, failure("VERIFICATION_ENDED")
		}
		e.cancelSAS()
		return nil, nil
	case "startSAS":
		return e.startSAS(ctx, a)
	case "confirmSAS":
		return nil, e.confirmSAS(a)
	}
	if e.l != nil {
		if e.l.ctx.Err() != nil {
			return nil, noLogin
		}
		return e.online(ctx, c.Op, a)
	}
	if e.sas != nil || e.resume != nil {
		return nil, busy
	}
	switch c.Op {
	case "resumeSaved":
		return e.resumeSaved(ctx, a)
	case "inspect":
		e.attemptedLaunch = true
		s, err := parseSite(a.Link)
		if err != nil {
			return nil, err
		}
		if _, err := db.floor(s); err != nil {
			return nil, err
		}
		e.proposal = &s
		v := s.view()
		v["scope"] = s.scope()
		return v, nil
	case "connect":
		e.attemptedLaunch = true
		if e.enroll != nil {
			return nil, busy
		}
		s, known := db.Sites[a.Scope]
		if !known {
			if e.proposal == nil || e.proposal.scope() != a.Scope {
				return nil, changed
			}
			s = *e.proposal
		}
		if s.scope() != a.Scope {
			return nil, changed
		}
		if err := e.open(ctx, s); err != nil {
			return nil, err
		}
		e.site = &s
		e.proposal = nil
		return e.state(), nil
	case "disconnect":
		e.disconnect(ctx, false)
		e.site = nil
		e.proposal = nil
		return e.state(), nil
	}
	if e.site == nil {
		return nil, noLogin
	}
	switch c.Op {
	case "prepareIdentity":
		if e.enroll != nil || a.Action != "register" && a.Action != "recover" {
			return nil, invalid
		}
		if err := e.open(ctx, *e.site); err != nil {
			return nil, err
		}
		en, err := e.t.enroll(a.Name, a.Secret, a.Data, a.Action == "recover")
		if err != nil {
			return nil, err
		}
		out := en.device.summary()
		replacing, err := db.Accounts[e.site.slot(en.device.Account)].replacement()
		if err != nil {
			en.device.wipe()
			clear(en.backup)
			return nil, err
		}
		out["replace"], out["replacePending"] = replacing.Active, replacing.Pending
		e.enroll = en
		if en.backup != nil {
			out["data"] = en.backup
		}
		return out, nil
	case "readBack":
		if e.enroll == nil || a.Request != e.enroll.device.Request || e.t == nil {
			return nil, invalid
		}
		return nil, e.enroll.readBack(e.t, a.Secret, a.Data)
	case "cancelIdentity":
		e.abandonEnrollment()
		return nil, nil
	case "submitIdentity":
		if e.enroll == nil || a.Request != e.enroll.device.Request {
			return nil, invalid
		}
		return e.stage(ctx, identityReplacement{a.Replace, a.ReplacePending})
	case "requestStatus", "requestAgain":
		return e.applicationStatus(ctx, c.Op, a)
	case "discardPending":
		if err := e.forgetPending(ctx, a); err != nil {
			return nil, err
		}
		return e.state(), nil
	case "pickup":
		if e.enroll != nil {
			return nil, busy
		}
		if err := e.clock.require(); err != nil {
			return nil, err
		}
		if err := e.open(ctx, *e.site); err != nil {
			return nil, err
		}
		d, err := e.t.collect(ctx, e.v)
		if err != nil {
			return nil, err
		}
		d.wipe()
		return e.state(), nil
	case "dismissPairing":
		if err := e.v.update(func(db *database) error {
			k := e.site.scope()
			attempt, ok := db.Attempts[k]
			if !ok || db.Pickup[k] != nil || hx(attempt.Account) != a.Account || hx(attempt.Device) != a.Device {
				return changed
			}
			delete(db.Attempts, k)
			return nil
		}); err != nil {
			return nil, err
		}
		return e.state(), nil
	case "discardPickup":
		err := e.v.update(func(db *database) error {
			k := e.site.scope()
			attempt := db.Attempts[k]
			if db.Pickup[k] == nil || hx(attempt.Account) != a.Account || hx(attempt.Device) != a.Device {
				return changed
			}
			db.Pickup[k].wipe()
			delete(db.Pickup, k)
			return nil
		})
		if err != nil {
			return nil, err
		}
		return e.state(), nil
	case "login":
		d, err := e.selected(a)
		if err != nil {
			return nil, err
		}
		if err = e.login(ctx, d, loginCondition{remember: &a.Enabled}); err != nil {
			return nil, err
		}
		return e.state(), nil
	}
	return nil, invalid
}
func (e *application) online(ctx context.Context, op string, a arguments) (any, error) {
	l := e.l
	switch op {
	case "setLaunch":
		if err := e.v.changeLaunch(l.own, a.Enabled); err != nil {
			return nil, err
		}
		return e.state(), nil
	case "refresh":
		if err := l.refresh(ctx); err != nil {
			return nil, err
		}
		return e.state(), nil
	case "profile":
		return l.editProfile(ctx, a.Action, a.Name, a.Data)
	case "avatar":
		return l.avatar(ctx, a.Account, a.Revision)
	case "devices":
		rows, err := l.devices(ctx, false)
		return obj{"items": rows, "me": l.identityView()}, err
	case "revoke":
		if err := l.revoke(ctx, a.Device, a.Fingerprint); err != nil {
			return nil, err
		}
		return nil, nil
	case "review":
		if err := e.review(a.Fingerprint); err != nil {
			return nil, err
		}
		return l.identityView(), nil
	case "trustUsage", "previewForget", "forgetSeen":
		out, err := e.trustCommand(ctx, op, a)
		if l.ctx.Err() == nil {
			e.notify("friends", l.friendsView())
			e.notify("identity", l.identityView())
		}
		return out, err
	case "friend":
		if err := l.changeFriend(ctx, a); err != nil {
			if l.ctx.Err() == nil {
				e.notify("friends", l.friendsView())
			}
			return nil, err
		}
		return l.friendsView(), nil
	case "inspectPeer":
		raw := strings.TrimSpace(a.Link)
		q, err := parseCode(raw, "pair", "sid", "origin", "session", "hash")
		if err != nil || !e.site.check(q) || un64(q.Get("session"), 32) == nil || un64(q.Get("hash"), 48) == nil {
			return nil, changed
		}
		return obj{"purpose": "issuer", "fingerprint": hx(un64(q.Get("hash"), 48))}, nil
	case "admin":
		return l.admin(ctx)
	case "challenge":
		data, err := a.Form.body()
		if err != nil {
			return nil, err
		}
		e.admin.cancel()
		e.admin = nil
		intent, err := l.prepare(ctx, a.Form.Action, data)
		if err != nil {
			return nil, err
		}
		e.admin = intent
		return obj{"id": intent.id, "action": a.Form.Action, "digest": hx(digest(intent.body)), "deadline": intent.until}, nil
	case "commit", "cancelChallenge":
		if e.admin == nil || e.admin.id != a.ID {
			return nil, failure("CONFIRMATION_EXPIRED")
		}
		intent := e.admin
		e.admin = nil
		if op == "cancelChallenge" {
			intent.cancel()
			return nil, nil
		}
		return nil, l.commit(ctx, intent)
	case "preflight":
		return e.preflight(ctx, a)
	case "cancelPlan":
		if e.plan != nil && e.plan.token == a.ID {
			e.forgetPlan()
		}
		return nil, nil
	case "enter":
		return e.enter(ctx, a)
	}
	return e.callCommand(ctx, op, a)
}

// Processed on the reader so microphone stop, lock and interruption never
// queue behind contact refreshes, file IO or an administrator confirmation.
func (e *application) immediate(c command) (bool, error) {
	a := c.Args
	r := e.room.Load()
	switch c.Op {
	case "mismatchSAS":
		finish := e.log.measure(logActions[c.Op])
		err := r.reportMismatch(a)
		finish(err)
		return true, err
	case "securityAudioAck":
		if r == nil {
			return true, noRoom
		}
		return true, r.securityAck(a)
	case "leave":
		if r != nil && r.entry == a.Entry {
			_ = r.intent("", "interrupt", true)
		}
		return false, nil
	case "shutdown", "logout", "lock":
		if r != nil {
			r.stop(context.Canceled)
		}
		return false, nil
	case "voice":
		if r != nil && c.ID == 0 && a.Group != "" {
			if m, ok := r.media.(*rtc); ok {
				m.send(r, a.Group, a.Packet, a.AudioLevel)
			}
		}
		return true, nil
	case "mute", "listening", "interrupt":
		if r == nil || r.entry != a.Entry {
			return true, noRoom
		}
		finish := e.log.measure(logActions[c.Op])
		err := r.intent(a.Group, c.Op, a.Enabled)
		finish(err)
		if err == nil {
			r.publish()
			r.wakePermit()
		}
		return true, err
	}
	return false, nil
}
func (e *application) tick(ctx context.Context) {
	if e.admin != nil && ticks() >= e.admin.until {
		e.admin.cancel()
		e.admin = nil
	}
	if e.plan != nil && ticks() >= e.plan.until {
		e.forgetPlan()
	}
	if c := e.resume; c != nil && !c.expired && ticks() >= c.next && e.clock.require() == nil {
		call, cancel := context.WithTimeout(ctx, 30*time.Second)
		err := e.reconnect(call, false)
		cancel()
		if ctx.Err() != nil {
			return
		}
		out := e.state()
		if err != nil {
			out["reason"] = errorCode(err)
		}
		e.notify("session", out)
	}
}
