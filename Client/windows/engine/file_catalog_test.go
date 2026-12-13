//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"os"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func transferFixture(t *testing.T, own bool) (*library, *transfer, store.Attachment) {
	t.Helper()
	r := &admission{l: &login{t: &tunnel{}}, room: "friends", entry: hx(id()), ctx: t.Context(), notify: func(string, any) {}}
	f := newLibrary(r, t.TempDir())
	d := &descriptor{ID: hx(id()[:16]), Room: r.room, Name: "message.png", Key: id(), Size: 19, Digest: digest(id())}
	item, e := f.addLocked(d, &activeRound{members: make([]store.Place, 2)}, own)
	check(t, e)
	item.paused = true // isolate catalog application from the automatic scheduler
	item.attempted, item.cached = own, own
	now := time.Now().Unix()
	a := store.Attachment{ID: d.ID, RoomID: r.room, TransferID: hx(id()), Size: d.ciphertextSize(), Digest: hx(d.Digest),
		State: store.AttachmentReserved, Revision: 1, UpdatedAt: now, ExpiresAt: now + 300}
	if own {
		a.Delivery = &store.DeliverySummary{Pending: 1}
	}
	return f, item, a
}

func TestAttachmentCatalogOrdering(t *testing.T) {
	f, item, a := transferFixture(t, true)
	list := func(rev uint64, rows ...store.Attachment) fileCatalog {
		return fileCatalog{Revision: rev, Files: append([]store.Attachment{}, rows...)}
	}
	initial := f.beginReadLocked("")
	atReserve := f.beginReadLocked(a.ID)
	check(t, f.finishReadLocked(atReserve, list(1, a)))
	check(t, f.finishReadLocked(initial, list(1)))
	if item.hidden || item.state.Delivery == nil {
		t.Fatal("slow empty catalog discarded new reservation")
	}
	old := f.beginReadLocked("")
	stale := f.beginReadLocked(a.ID)
	denied := f.beginReadLocked(a.ID)
	f.hideDeniedLocked(denied, &serviceError{status: 404, code: noFile})
	check(t, f.finishReadLocked(old, list(2, a)))
	check(t, f.finishReadLocked(stale, list(2, a)))
	if !item.hidden || item.state.Delivery != nil || f.infoLocked(item)["expires"] != int64(0) {
		t.Fatal("stale list or detail resurrected hidden delivery report")
	}
	check(t, f.finishReadLocked(f.beginReadLocked(""), list(3, a)))
	refresh := f.beginReadLocked("")
	a.State, a.Uploaded, a.Revision = store.AttachmentUploading, 1, 2
	check(t, f.finishReadLocked(f.beginReadLocked(""), list(4, a)))
	check(t, f.finishReadLocked(refresh, list(3)))
	if item.hidden || item.state.Revision != 2 || item.state.Delivery == nil {
		t.Fatal("older list displaced current report")
	}
	staleClear := f.beginReadLocked("")
	f.epoch++
	if !errors.Is(f.finishReadLocked(staleClear, list(8)), noFile) || item.hidden {
		t.Fatal("read crossed cache lifetime")
	}
	write := a
	write.Delivery = nil
	next, err := item.nextState(write, false)
	check(t, err)
	if next.Delivery == nil {
		t.Fatal("same-revision write overwrote read")
	}
	write.Revision++
	write.State, write.CompletedAt = store.AttachmentCompleted, a.UpdatedAt
	next, err = item.nextState(write, false)
	check(t, err)
	if next.Delivery != nil {
		t.Fatal("stale delivery survived write at higher revision")
	}
	f.applyFileLocked(item, next, 0)
	regressed := a
	regressed.Revision = write.Revision + 1
	if _, err = item.nextState(regressed, true); err == nil {
		t.Fatal("completed upload rolled back")
	}
	write.Revision++
	write.State = store.AttachmentExpired
	write.Delivery = &store.DeliverySummary{Skipped: 1}
	check(t, f.finishReadLocked(f.beginReadLocked(""), list(10, write)))
	if item.discarded || !item.cached {
		t.Fatal("valid completed local copy lost on expiry")
	}
}

func TestAttachmentCatalogIntegrity(t *testing.T) {
	f, item, a := transferFixture(t, true)
	for i, mutate := range []func(*store.Attachment){
		func(x *store.Attachment) { x.RoomID = "other" },
		func(x *store.Attachment) { x.ExpiresAt = 253402300800 },
		func(x *store.Attachment) { x.Uploaded = 1 },
		func(x *store.Attachment) { x.CompletedAt = -1 },
		func(x *store.Attachment) { x.Revision = 0 },
		func(x *store.Attachment) { x.State = store.AttachmentCompleted },
		func(x *store.Attachment) { x.State = store.AttachmentCancelled },
		func(x *store.Attachment) { x.Delivery = &store.DeliverySummary{Pending: 2} },
		func(x *store.Attachment) { x.Delivery = nil },
		func(x *store.Attachment) { x.Digest = hx(digest(id())) },
	} {
		v := a
		mutate(&v)
		if f.finishReadLocked(f.beginReadLocked(""), fileCatalog{1, []store.Attachment{v}}) == nil || item.state.Revision != 0 {
			t.Fatalf("invalid report %d committed", i)
		}
	}
	for _, bad := range []fileCatalog{{0, []store.Attachment{a}}, {2, nil}, {2, []store.Attachment{a, a}}} {
		if f.finishReadLocked(f.beginReadLocked(""), bad) == nil || item.state.Revision != 0 {
			t.Fatal("partial catalog acceptance")
		}
	}
	if f.finishReadLocked(f.beginReadLocked(hx(id()[:16])), fileCatalog{1, []store.Attachment{a}}) == nil {
		t.Fatal("wrong single-item result")
	}
}

func TestAttachmentReleasesCache(t *testing.T) {
	f, item, a := transferFixture(t, false)
	secret := item.d.Key
	check(t, os.WriteFile(item.path, []byte("ciphertext"), 0600))
	check(t, f.finishReadLocked(f.beginReadLocked(""), fileCatalog{1, []store.Attachment{a}}))
	check(t, f.finishReadLocked(f.beginReadLocked(""), fileCatalog{2, []store.Attachment{}}))
	if !item.released || !item.hidden || item.phase != "missed" || item.local.Err() == nil ||
		!bytes.Equal(secret, make([]byte, 32)) || f.quota != 0 {
		t.Fatal("lost access retained key, file job or reservation")
	}
	if _, err := os.Stat(item.path); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("ciphertext retained after key release")
	}
	f.discardLocked(item)
	if f.quota != 0 {
		t.Fatal("double quota release")
	}

	f, item, _ = transferFixture(t, true)
	item.attempted = false
	item.running = true
	ctx, stop := context.WithCancel(item.local)
	item.cancel = stop
	f.maintenance()
	if ctx.Err() == nil || item.released || item.problem != "MAINTENANCE" || item.local.Err() == nil {
		t.Fatal("in-flight preparation not stopped at maintenance")
	}
	item.running = false
	f.discardLocked(item)
	if !item.released || f.quota != 0 {
		t.Fatal("worker exit leaked quota")
	}

	f, item, _ = transferFixture(t, true)
	f.maintenance()
	if item.released || item.discarded || item.local.Err() != nil {
		t.Fatal("maintenance interrupted prior reservation")
	}
}

func TestAttachmentCancellationResolvedByCatalog(t *testing.T) {
	for _, final := range []store.AttachmentState{store.AttachmentCompleted, store.AttachmentDelivered, store.AttachmentCancelled, store.AttachmentExpired} {
		t.Run(string(final), func(t *testing.T) {
			f, item, a := transferFixture(t, true)
			item.phase, item.needsCancel, item.problem = "cancelPending", true, string(offline)
			a.State = final
			a.Delivery = &store.DeliverySummary{Skipped: 1}
			uploaded := final == store.AttachmentCompleted || final == store.AttachmentDelivered
			if uploaded {
				a.Uploaded, a.CompletedAt = a.ChunkCount(), a.UpdatedAt
			}
			check(t, f.finishReadLocked(f.beginReadLocked(""), fileCatalog{1, []store.Attachment{a}}))
			if item.needsCancel || item.problem != "" || item.paused || item.phase == "cancelPending" {
				t.Fatal("catalog resolution did not settle an unconfirmed cancellation")
			}
			if uploaded {
				if item.phase != "ready" || item.progress != a.Size || !item.cached || item.released {
					t.Fatal("completed upload was treated as cancelled")
				}
			} else if !item.released || item.cached || f.quota != 0 {
				t.Fatal("unpublished file retained after cancellation or expiry")
			}
			if err := f.control(t.Context(), a.ID, "resume"); !errors.Is(err, noFile) {
				t.Fatal("resolved upload remained retryable", err)
			}
		})
	}
}
