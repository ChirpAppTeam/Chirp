//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"context"
	"time"
)

type roomPlan struct {
	token, room, entry, name, attempt string
	password                          []byte
	until                             int64
}

// Check the lobby fields shown to the user. After leaving, only reserve may
// decide capacity: an event may still count the previous place for this login.
func (p *roomPlan) validate(l *login, checkSpace bool) error {
	if err := l.requireCurrent(); err != nil {
		return err
	}
	if ticks() >= p.until {
		return failure("CONFIRMATION_EXPIRED")
	}
	s := l.lobby.Load()
	if s == nil {
		return noRoom
	}
	if s.Maintenance.Active {
		return failure("MAINTENANCE")
	}
	for _, room := range s.Rooms {
		if room.RoomID != p.room {
			continue
		}
		if room.DisplayName != p.name || room.PasswordRequired != (len(p.password) != 0) {
			return failure("ROOM_CHANGED")
		}
		if checkSpace && !room.HasPlace && len(room.Members)+room.WaitingCount >= room.MaxMembers {
			return failure("ROOM_FULL")
		}
		return nil
	}
	return failure("ROOM_CHANGED")
}

func (e *application) preflight(ctx context.Context, a arguments) (any, error) {
	e.forgetPlan()
	if e.sas != nil {
		return nil, busy
	}
	if unhex(a.Attempt, 16) == nil || len(a.Password) > 512 {
		return nil, invalid
	}
	r := e.room.Load()
	if r == nil && a.Entry != "" || r != nil && (a.Entry != r.entry || a.Room == r.room || r.ctx.Err() != nil || r.viewData()["formal"] != true) {
		return nil, noRoom
	}
	p := &roomPlan{token: hx(id()), room: a.Room, entry: a.Entry, name: a.Name, attempt: a.Attempt, password: []byte(a.Password), until: ticks() + 60000}
	defer func() {
		if e.plan != p {
			clear(p.password)
		}
	}()
	if err := p.validate(e.l, r != nil); err != nil {
		return nil, err
	}
	if _, err := e.l.preflight(ctx, a.Room, a.Password, false); err != nil {
		return nil, err
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if r != nil && r.ctx.Err() != nil {
		return nil, noRoom
	}
	if err := p.validate(e.l, r != nil); err != nil {
		return nil, err
	}
	e.plan = p
	return obj{"id": p.token, "switching": r != nil, "room": p.room, "entry": p.entry, "deadline": p.until}, nil
}

func (e *application) enter(ctx context.Context, a arguments) (any, error) {
	p := e.plan
	if p == nil || p.token != a.ID || p.attempt != a.Attempt || ticks() >= p.until || e.sas != nil {
		return nil, failure("CONFIRMATION_EXPIRED")
	}
	e.plan = nil
	defer clear(p.password)
	old := e.room.Load()
	if old == nil && p.entry != "" || old != nil && (old.entry != p.entry || old.ctx.Err() != nil) {
		return nil, noRoom
	}
	if err := p.validate(e.l, old != nil); err != nil {
		return nil, err
	}
	if old != nil {
		// A failed second preflight leaves the existing call intact.
		if _, err := e.l.preflight(ctx, p.room, string(p.password), false); err != nil {
			return nil, err
		}
		if ctx.Err() != nil || old.ctx.Err() != nil {
			return nil, noRoom
		}
		if err := p.validate(e.l, true); err != nil {
			return nil, err
		}
		if err := e.leave(ctx); err != nil {
			return nil, failure("ROOM_RELEASE_UNCONFIRMED")
		}
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if err := p.validate(e.l, false); err != nil {
		return nil, err
	}
	// Once a reserve is sent we need its receipt even if Cancel arrives.
	// The transport bounds the write and response independently of the UI.
	entry, err := e.l.preflight(context.WithoutCancel(ctx), p.room, string(p.password), true)
	if err != nil {
		return nil, err
	}
	r := e.l.admission(p.room, entry, e.media(), e.notify)
	err = ctx.Err()
	if err == nil {
		err = p.validate(e.l, false)
	}
	if err != nil {
		r.stop(context.Canceled)
		clean, stop := context.WithTimeout(context.Background(), 5*time.Second)
		defer stop()
		if releaseErr := r.release(clean); releaseErr != nil {
			e.notify("warning", obj{"error": "ROOM_RELEASE_UNCONFIRMED"})
			return nil, failure("ROOM_RELEASE_UNCONFIRMED")
		}
		return nil, err
	}
	r.files = newLibrary(r, e.cache)
	e.room.Store(r)
	r.publish()
	r.start()
	return obj{"entry": entry, "room": p.room}, nil
}
func (e *application) leave(ctx context.Context) error {
	e.forgetPlan()
	r := e.room.Swap(nil)
	if r == nil {
		return nil
	}
	reason := ""
	if r.ctx.Err() != nil && context.Cause(r.ctx) != context.Canceled {
		reason = errorCode(context.Cause(r.ctx))
	}
	r.stop(context.Canceled)
	if c := e.sas; c != nil && c.x.room != nil && c.x.room.r == r {
		c.cancel()
		result := <-c.done
		if result.err == nil {
			result.err = verificationEnded
		}
		e.nextSAS(result)
	}
	// Do not let an in-flight room snapshot arrive after its terminal event.
	r.render.Lock()
	e.notify("left", obj{"entry": r.entry, "reason": reason})
	r.render.Unlock()
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	err := r.leave(ctx)
	if err != nil && e.l != nil && e.l.ctx.Err() == nil {
		e.notify("warning", obj{"error": "ROOM_RELEASE_UNCONFIRMED"})
	}
	return err
}
func (e *application) callCommand(ctx context.Context, op string, a arguments) (any, error) {
	r := e.room.Load()
	if r == nil || a.Entry != r.entry {
		return nil, noRoom
	}
	files := r.files.(*library)
	switch op {
	case "leave":
		return nil, e.leave(ctx)
	case "chat":
		return nil, r.sendText(ctx, a)
	case "retryAudio":
		if r.media == nil {
			return nil, mediaFailure
		}
		r.gate.Lock()
		defer r.gate.Unlock()
		if !r.allowed() || !r.listen || r.interrupted || a.Group != r.live.name || a.ID == r.entry ||
			find(r.live.members, a.ID) == nil || a.Track == "" {
			return nil, noPermit
		}
		return nil, r.media.retry(a.ID, a.Group, a.Track)
	case "cache":
		return files.summary(), nil
	case "clearCache":
		return nil, files.clearCache(ctx, false)
	case "sendFile":
		id, err := files.send(a.Path, a.Mime, a.Audience, a.Epoch, a.Maintenance, a.Data)
		return obj{"id": id}, err
	case "fileAction":
		return nil, files.control(ctx, a.ID, a.Action)
	case "preview":
		return files.preview(ctx, a.ID, a.Index, a.Thumb)
	case "saveFile":
		name, err := files.save(ctx, a.ID, a.Path)
		return obj{"name": name}, err
	case "delivery":
		if err := files.refreshCatalog(ctx, a.ID); err != nil {
			return nil, err
		}
		files.mu.Lock()
		defer files.mu.Unlock()
		if item := files.items[a.ID]; item != nil {
			return files.infoLocked(item), nil
		}
		return nil, noFile
	}
	return nil, invalid
}
