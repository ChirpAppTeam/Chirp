//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"context"
	"sync/atomic"
	"testing"
	"time"
)

func TestMicrophoneSwitchFailure(t *testing.T) {
	ctx := t.Context()
	f := gateway(t)
	a, _ := f.register(t, "Alpine", nil)
	create, err := a.prepare(ctx, "room/create", obj{"name": "Coast"})
	check(t, err)
	check(t, a.commit(ctx, create))
	panel, err := a.admin(ctx)
	check(t, err)
	var target string
	for _, row := range panel["rooms"].([]obj) {
		if row["name"] == "Coast" {
			target = row["room"].(string)
		}
	}
	var fail, switching atomic.Bool
	var reserved atomic.Int32
	before := func(ctx context.Context, path string, _ []byte) (int, []byte) {
		if !switching.Load() {
			return 0, nil
		}
		switch path {
		case "/room/preflight":
			if fail.Load() {
				return 403, pack("DENIED")
			}
		case "/room/leave":
			<-ctx.Done()
			return 503, pack("BUSY")
		case "/room/reserve":
			reserved.Add(1)
		}
		return 0, nil
	}
	relayRoom(t, a, before, nil)
	a.watch(func(string, any) {})
	t.Cleanup(func() { a.cancel(context.Canceled); a.wg.Wait() })
	x := enterTest(t, a)
	group := x.liveRound(t, 1)
	app := sasClient(t, x).app
	check(t, x.intent(group, "mute", false))
	switching.Store(true)
	plan := previewRoom(t, app, target, x.entry)
	fail.Store(true)
	_, err = app.enter(ctx, plan)
	if errorCode(err) != "DENIED" || app.room.Load() != x.admission {
		t.Fatal("failed recheck lost the original call", err)
	}
	send := func() bool { return x.sealVoice(group, []byte{0xf8, 0xff, 0xfe}, func([]byte) {}) }
	if !send() {
		t.Fatal("recheck muted the original room")
	}
	fail.Store(false)
	plan = previewRoom(t, app, target, x.entry)
	start := time.Now()
	_, err = app.enter(ctx, plan)
	if errorCode(err) != "ROOM_RELEASE_UNCONFIRMED" || app.room.Load() != nil {
		t.Fatal("unconfirmed switch published a room", err)
	}
	if reserved.Load() != 0 || send() {
		t.Fatal("reserved the target or sent after losing the original place")
	}
	t.Logf("release timeout %v, zero target reservations, old sender stopped", time.Since(start))
}
