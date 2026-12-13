//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestFileInterruptScope(t *testing.T) {
	e := &application{}
	r := &admission{ctx: t.Context(), entry: "entry", l: &login{t: &tunnel{}}}
	f := newLibrary(r, t.TempDir())
	r.files = f
	e.room.Store(r)
	a := arguments{Action: "cancel", Entry: r.entry, ID: "file"}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	item := &transfer{own: true, running: true, cancel: cancel}
	f.items[a.ID] = item
	for _, other := range []arguments{
		{Entry: "old", ID: a.ID},
		{Entry: r.entry, ID: "other"},
		{Entry: r.entry, ID: a.ID, Epoch: f.epoch + 1},
	} {
		e.interruptFilePreparation(other)
		if ctx.Err() != nil || item.discarded || item.needsCancel {
			t.Fatal("cancel crossed a room, file or cache lifetime")
		}
	}
	item.sent = true
	if done, err := e.interruptFilePreparation(a); done || err != nil || ctx.Err() != nil {
		t.Fatal("published item must use normal cancellation")
	}
	item.sent, item.own = false, false
	if done, err := e.interruptFilePreparation(a); done || err != nil || ctx.Err() != nil {
		t.Fatal("cancel interrupted a receiving job")
	}
	item.own = true
	if done, err := e.interruptFilePreparation(a); !done || err != nil ||
		!errors.Is(ctx.Err(), context.Canceled) || !item.discarded || item.phase != "cancelled" || item.needsCancel {
		t.Fatal("local preparation did not end before reservation")
	}
}

func TestFileCancelBehindChatCommand(t *testing.T) {
	g := gateway(t)
	app := activeApp(t, g, nil, "Robin")
	peer, _ := g.register(t, "Finch", app.l)
	verifyFriends(t, app.l, peer)
	x := enterTest(t, app.l)
	app.room.Store(x.admission)
	x.liveRound(t, 1)
	y := enterTest(t, peer)
	y.liveRound(t, 2)
	round := x.liveRound(t, 2)
	audience := x.viewData()["audience"].(string)
	f := x.files.(*library)
	path := filepath.Join(t.TempDir(), "held.bin")
	check(t, os.WriteFile(path, []byte("cancel while waiting for text"), 0600))

	ctx, stop := context.WithTimeout(t.Context(), 15*time.Second)
	in, send := io.Pipe()
	recv, out := io.Pipe()
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer in.Close()
		defer out.Close()
		app.serve(ctx, in, &writer{dst: out, stop: stop})
	}()
	defer func() { stop(); send.Close(); recv.Close(); <-done }()

	// Block the first command on the send chain. The second command cannot
	// run on the main loop until the first has returned.
	x.sender.Lock()
	unlock := sync.OnceFunc(x.sender.Unlock)
	defer unlock()
	id, err := f.send(path, "", audience, 1, app.l.lobby.Load().Maintenance.Revision, nil)
	check(t, err)
	waitTransfer(t, f, id, func(v *transfer) bool { return v.state.State == store.AttachmentReserved && !v.sent })
	f.mu.Lock()
	job := f.items[id].done
	f.mu.Unlock()
	input := json.NewEncoder(send)
	check(t, input.Encode(obj{"id": 1, "op": "chat", "args": obj{
		"entry": x.entry, "group": round, "audience": audience, "text": "still sent",
	}}))
	check(t, input.Encode(obj{"id": 2, "op": "fileAction", "args": obj{
		"entry": x.entry, "id": id, "action": "cancel",
	}}))
	select {
	case <-job:
	case <-time.After(2 * time.Second):
		t.Fatal("file cancellation queued behind the blocked chat command")
	}
	f.mu.Lock()
	held := f.items[id].needsCancel && !f.items[id].sent && !f.items[id].released
	f.mu.Unlock()
	if !held {
		t.Fatal("file published or discarded without the server decision")
	}
	unlock()
	decoder := json.NewDecoder(recv)
	for _, id := range []float64{1, 2} {
		var reply obj
		check(t, decoder.Decode(&reply))
		if reply["id"] != id || reply["error"] != nil {
			t.Fatal("ordered command failed", reply)
		}
	}
	waitTransfer(t, f, id, func(v *transfer) bool {
		return v.released && !v.needsCancel && !v.sent && v.state.State == store.AttachmentCancelled
	})
	y.message(t, "still sent", 1)
	received := y.files.(*library)
	received.mu.Lock()
	defer received.mu.Unlock()
	if received.items[id] != nil {
		t.Fatal("recipient received a cancelled descriptor")
	}
}
