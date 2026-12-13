//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestAttachmentBeforePublication(t *testing.T) {
	g := gateway(t)
	a, _ := g.register(t, "Robin", nil)
	b, _ := g.register(t, "Finch", a)
	verifyFriends(t, a, b)
	x := enterTest(t, a)
	x.liveRound(t, 1)
	y := enterTest(t, b)
	y.liveRound(t, 2)
	x.liveRound(t, 2)
	f := x.files.(*library)
	source := filepath.Join(t.TempDir(), "queue.bin")
	check(t, os.WriteFile(source, []byte("held during an earlier message"), 0600))
	// Hold only the ordered send chain, exactly as an unrelated text
	// submission awaiting its response would. Both files reach reserve.
	x.sender.Lock()
	defer x.sender.Unlock()
	reserve := func() string {
		t.Helper()
		id, err := f.send(source, "", x.viewData()["audience"].(string), 1, a.lobby.Load().Maintenance.Revision, nil)
		check(t, err)
		waitTransfer(t, f, id, func(item *transfer) bool {
			return item.state.State == store.AttachmentReserved && !item.sent
		})
		return id
	}
	cancelled := reserve()
	ctx, stop := context.WithTimeout(t.Context(), 3*time.Second)
	defer stop()
	check(t, f.control(ctx, cancelled, "cancel"))
	released := func(item *transfer) bool {
		return !item.running && !item.sent && item.released && !item.needsCancel && item.state.State == store.AttachmentCancelled
	}
	waitTransfer(t, f, cancelled, released)
	changed := reserve()
	check(t, y.leave(t.Context()))
	x.liveRound(t, 1)
	waitTransfer(t, f, changed, released)
	if err := f.control(t.Context(), changed, "resume"); !errors.Is(err, noFile) {
		t.Fatal("a new roster could retry an unpublished upload", err)
	}
	select {
	case <-y.chat:
		t.Fatal("unpublished file reached a recipient")
	default:
	}
}

func waitTransfer(t *testing.T, f *library, id string, match func(*transfer) bool) {
	t.Helper()
	end := time.Now().Add(12 * time.Second)
	for {
		f.mu.Lock()
		item := f.items[id]
		ok := item != nil && match(item)
		if !ok && time.Now().After(end) {
			phase, problem := "absent", ""
			if item != nil {
				phase, problem = item.phase, item.problem
			}
			f.mu.Unlock()
			t.Fatalf("transfer didn't reach expected state: %s %s", phase, problem)
		}
		f.mu.Unlock()
		if ok {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
}
func TestAttachmentDelivery(t *testing.T) {
	ctx := t.Context()
	g := gateway(t)
	a, _ := g.register(t, "Robin", nil)
	b, _ := g.register(t, "Sparrow", a)
	verifyFriends(t, a, b)
	x := enterTest(t, a)
	x.liveRound(t, 1)
	y := enterTest(t, b)
	y.liveRound(t, 2)
	x.liveRound(t, 2)
	u, d := x.files.(*library), y.files.(*library)
	current := x.viewData()["audience"].(string)
	file := filepath.Join(t.TempDir(), "测试.png")
	data := bytes.Repeat([]byte{0x6f}, (1<<20)+13)
	thumb := []byte("in-memory thumbnail fixture")
	check(t, os.WriteFile(file, data, 0600))
	if _, e := u.send(file, "image/png", hx(id()), 1, u.r.l.lobby.Load().Maintenance.Revision, thumb); !errors.Is(e, noPermit) {
		t.Fatal("changed audience")
	}
	u.up.mu.Lock()
	u.up.next = ticks() + 1000
	u.up.mu.Unlock()
	transferID, e := u.send(file, "image/png", current, 1, u.r.l.lobby.Load().Maintenance.Revision, thumb)
	check(t, e)
	waitTransfer(t, u, transferID, func(v *transfer) bool { return v.sent })
	waitTransfer(t, d, transferID, func(v *transfer) bool { return !v.cached })
	check(t, u.control(ctx, transferID, "pause"))
	check(t, d.control(ctx, transferID, "pause"))
	preview, e := d.preview(ctx, transferID, 0, true)
	check(t, e)
	if !bytes.Equal(preview["data"].([]byte), thumb) {
		t.Fatal("thumbnail mismatch")
	}
	check(t, os.Remove(file)) // retry cannot re-read or re-encrypt the source
	check(t, u.control(ctx, transferID, "resume"))
	waitTransfer(t, u, transferID, func(v *transfer) bool { return v.phase == "ready" && v.state.CompletedAt != 0 })
	_, e = d.catalog(ctx, transferID)
	check(t, e)
	waitTransfer(t, d, transferID, func(v *transfer) bool { return v.paused && !v.running })
	check(t, d.control(ctx, transferID, "resume"))
	waitTransfer(t, d, transferID, func(v *transfer) bool { return v.cached && v.reported && !v.running })
	_, e = u.catalog(ctx, transferID)
	check(t, e)
	waitTransfer(t, u, transferID, func(v *transfer) bool {
		return v.state.Delivery != nil && v.state.Delivery.Received == 1 && v.state.Delivery.Pending == 0 && v.state.Delivery.Skipped == 0
	})
	tail, e := d.preview(ctx, transferID, 4, false)
	check(t, e)
	if tail["done"] != true || !bytes.Equal(tail["data"].([]byte), data[1<<20:]) {
		t.Fatal("wrong image tail")
	}
	dir := t.TempDir()
	if _, e = d.save(ctx, transferID, filepath.Join(dir, "absent")); !errors.Is(e, writeFailed) {
		t.Fatal("destination error misreported as damaged cache", e)
	}
	interrupted, cancel := context.WithCancel(ctx)
	cancel()
	if _, e = d.save(interrupted, transferID, dir); !errors.Is(e, noRoom) {
		t.Fatal("cancelled export released plaintext", e)
	}
	entries, e := os.ReadDir(dir)
	check(t, e)
	if len(entries) != 0 {
		t.Fatal("cancelled or failed export left files")
	}
	name, e := d.save(ctx, transferID, dir)
	check(t, e)
	saved, e := os.ReadFile(filepath.Join(dir, name))
	check(t, e)
	if !bytes.Equal(data, saved) {
		t.Fatal("download not identical")
	}
	if _, e = d.save(ctx, transferID, dir); !errors.Is(e, failure("FILE_ALREADY_EXISTS")) {
		t.Fatal("did not refuse duplicate export", e)
	}
	entries, e = os.ReadDir(dir)
	check(t, e)
	if len(entries) != 1 || entries[0].Name() != name {
		t.Fatal("duplicate export left temporary files")
	}
	check(t, d.clearCache(ctx, false))
	if _, e = d.preview(ctx, transferID, 0, true); e == nil {
		t.Fatal("cleared key retained")
	}
	if _, e = os.Stat(d.dir); !os.IsNotExist(e) {
		t.Fatal("cache leaked")
	}
	check(t, os.WriteFile(file, nil, 0600))
	if _, e = d.send(file, "", current, 1, d.r.l.lobby.Load().Maintenance.Revision, nil); e == nil {
		t.Fatal("stale picker")
	}
	empty, e := d.send(file, "", current, 2, d.r.l.lobby.Load().Maintenance.Revision, nil)
	check(t, e)
	waitTransfer(t, u, empty, func(v *transfer) bool { return v.cached && v.reported && v.d.ciphertextSize() == 16 })
	cancelled, e := d.send(file, "", current, 2, d.r.l.lobby.Load().Maintenance.Revision, nil)
	check(t, e)
	check(t, d.control(ctx, cancelled, "cancel"))
	check(t, y.leave(ctx))
	if _, e = os.Stat(d.dir); !os.IsNotExist(e) {
		t.Fatal("cache survived leave")
	}
}
