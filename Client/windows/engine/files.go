//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// A cache is scoped to one admission. File keys live in memory. Only
// authenticated ciphertext is retained across a pause in this process.
type library struct {
	r                                      *admission
	dir                                    string
	life                                   sync.RWMutex
	mu                                     sync.Mutex
	items                                  map[string]*transfer
	quota                                  int64
	clearing, closed                       bool
	events                                 sync.Once
	changes                                chan struct{}
	streams, jobs                          sync.WaitGroup
	up, down                               bucket
	epoch, sequence, lastCatalog, lastList uint64
}
type transfer struct {
	d                                              *descriptor
	own                                            bool
	count                                          int
	path                                           string
	state                                          store.Attachment
	cached, attempted, sent, reported, needsCancel bool
	publicationUnknown                             bool
	paused, running, automatic                     bool
	phase, problem                                 string
	progress, rate, lastEvent                      int64
	revision, lastRead                             uint64
	hidden, discarded, released                    bool
	selection                                      int64
	local                                          context.Context
	revoke                                         context.CancelFunc
	cancel                                         context.CancelFunc
	done                                           chan struct{}
}

func newLibrary(r *admission, base string) *library {
	return &library{r: r, dir: filepath.Join(base, r.entry), items: map[string]*transfer{}, changes: make(chan struct{}, 1), epoch: 1}
}
func cleanTransfers(base string) error {
	if e := os.MkdirAll(base, 0700); e != nil {
		return cacheFailed
	}
	files, e := os.ReadDir(base)
	if e != nil {
		return cacheFailed
	}
	for _, v := range files {
		if key(v.Name()) != nil && v.IsDir() {
			if e = os.RemoveAll(filepath.Join(base, v.Name())); e != nil {
				return cacheFailed
			}
		}
	}
	return nil
}
func (f *library) refresh() {
	select {
	case f.changes <- struct{}{}:
	default:
	}
}
func (f *library) activated() {
	f.events.Do(func() {
		f.streams.Go(f.poll)
		f.streams.Go(func() {
			ctx := f.r.ctx
			for ctx.Err() == nil {
				_ = readEvents(ctx, f.r.l.t, "/files/events", f.r.address(), func(event struct {
					Revision uint64 `cbor:"revision"`
				}) error {
					f.refresh()
					return nil
				})
				if waitFor(ctx, 3*time.Second) != nil {
					return
				}
			}
		})
	})
	f.refresh()
}
func (f *library) poll() {
	ctx := f.r.ctx
	ticker := time.NewTicker(10 * time.Second)
	defer ticker.Stop()
	for ctx.Err() == nil {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		case <-f.changes:
		}
		if waitFor(ctx, 150*time.Millisecond) != nil {
			return
		}
		f.mu.Lock()
		needed := !f.clearing && len(f.items) > 0
		f.mu.Unlock()
		if needed {
			_ = f.refreshCatalog(ctx, "")
		}
	}
}
func (f *library) infoLocked(item *transfer) obj {
	d := item.d
	expires := item.state.ExpiresAt
	if item.hidden {
		expires = 0
	}
	return obj{"entry": f.r.entry, "id": d.ID, "epoch": f.epoch, "name": saveName(d.Name), "image": d.image(), "thumbnail": !item.discarded && d.Thumbnail != nil,
		"size": d.Size, "total": d.ciphertextSize(), "progress": item.progress, "owner": item.own, "cached": item.cached && !item.discarded, "posted": item.sent,
		"state": item.state.State, "expires": expires, "hidden": item.hidden, "delivery": item.state.Delivery, "phase": item.phase, "problem": item.problem,
		"running": item.running, "paused": item.paused, "needsCancel": item.needsCancel, "reported": item.reported, "rate": item.rate, "revision": item.revision}
}
func (f *library) emitLocked(item *transfer) {
	if f.clearing || f.r.ctx.Err() != nil || f.items[item.d.ID] != item {
		return
	}
	item.revision++
	item.lastEvent = ticks()
	f.r.notify("file", f.infoLocked(item))
}
func (f *library) progress(item *transfer, n int64) {
	f.mu.Lock()
	defer f.mu.Unlock()
	item.progress = n
	if ticks()-item.lastEvent >= 120 {
		f.emitLocked(item)
	}
}
func (f *library) summary() obj {
	f.mu.Lock()
	defer f.mu.Unlock()
	count, active := 0, 0
	var written int64
	for _, item := range f.items {
		if item.released {
			continue
		}
		count++
		if item.running {
			active++
		}
		if stat, err := os.Lstat(item.path); err == nil && stat.Mode().IsRegular() {
			written += stat.Size()
		}
	}
	return obj{"reserved": f.quota, "written": written, "active": active, "count": count, "epoch": f.epoch}
}

// A cancelled, missed or never-published file cannot consume a key or
// reserved bytes for the whole call. Revoke new opens immediately, but
// leave the worker's immutable descriptor intact until it finishes.
func (f *library) discardLocked(item *transfer) {
	if item.released {
		return
	}
	item.discarded = true
	if item.revoke != nil {
		item.revoke()
	}
	if item.running {
		item.cancel()
		return
	}
	item.released = true
	item.cached = false
	f.quota -= item.d.ciphertextSize()
	clear(item.d.Key)
	item.d.Key = nil
	item.d.Thumbnail = nil
	if item.path != "" {
		if err := os.Remove(item.path); err != nil && !errors.Is(err, os.ErrNotExist) {
			item.problem = string(cacheFailed)
		}
	}
}

func (f *library) maintenance() {
	f.mu.Lock()
	defer f.mu.Unlock()
	for _, item := range f.items {
		if item.own && !item.attempted && !item.discarded {
			item.phase, item.problem = "cancelled", "MAINTENANCE"
			f.discardLocked(item)
			f.emitLocked(item)
		}
	}
}
func (f *library) addLocked(d *descriptor, a *activeRound, own bool) (*transfer, error) {
	if f.clearing || f.closed || f.r.ctx.Err() != nil {
		return nil, noFile
	}
	if f.items[d.ID] != nil {
		return nil, fileConflict
	}
	if f.quota+d.ciphertextSize() > store.AttachmentRoomQuota || len(f.items) >= 1000 {
		return nil, fileQuota
	}
	if os.MkdirAll(f.dir, 0700) != nil {
		return nil, cacheFailed
	}
	item := &transfer{d: d, own: own, count: len(a.members) - 1, path: filepath.Join(f.dir, d.ID), phase: "waiting", sent: !own, rate: fastFileRate}
	item.local, item.revoke = context.WithCancel(f.r.ctx)
	f.items[d.ID] = item
	f.quota += d.ciphertextSize()
	return item, nil
}
func (f *library) received(a *activeRound, sender string, data []byte) error {
	d := new(descriptor)
	if unpack(data, d) != nil || !d.valid() || !d.matches(f.r, a, sender) {
		clear(d.Key)
		return fileInvalid
	}
	if d.Thumbnail != nil {
		thumb, e := d.thumbnail(d.Thumbnail, false, f.r.l.t.log)
		clear(thumb)
		if e != nil {
			clear(d.Key)
			return e
		}
	}
	row := f.r.messageView(a, sender, "")
	f.mu.Lock()
	defer f.mu.Unlock()
	item, e := f.addLocked(d, a, false)
	if e != nil {
		clear(d.Key)
		if errors.Is(e, fileConflict) {
			return fileInvalid
		}
		row["file"] = obj{"entry": f.r.entry, "epoch": f.epoch, "id": d.ID, "name": saveName(d.Name), "size": d.Size, "phase": "missed", "problem": errorCode(e)}
	} else {
		row["file"] = f.infoLocked(item)
	}
	f.r.notify("chat", row)
	f.refresh()
	return nil
}

func (item *transfer) occupiesSlot() bool {
	return item.running && (item.own || !item.cached)
}

func (f *library) scheduleLocked() {
	if f.closed || f.clearing || f.r.ctx.Err() != nil {
		return
	}
	n := 0
	var first *transfer
	for _, item := range f.items {
		if item.own || item.discarded {
			continue
		}
		if item.occupiesSlot() {
			n++
			if item.automatic {
				return
			}
		} else if !item.paused && !item.cached && item.phase == "waiting" && item.state.State == store.AttachmentCompleted {
			if first == nil || first.state.UpdatedAt > item.state.UpdatedAt {
				first = item
			}
		}
	}
	if first != nil && n < 2 {
		_ = f.launchLocked(first, true, nil)
	}
}
func (f *library) launchLocked(item *transfer, automatic bool, source *os.File) error {
	if f.closed || f.clearing || f.r.ctx.Err() != nil || item.running || item.discarded {
		return fileBusy
	}
	n := 0
	for _, other := range f.items {
		if other.occupiesSlot() && item.own == other.own {
			n++
		}
	}
	if item.own && n > 0 || !item.own && !item.cached && n > 1 {
		return fileBusy
	}
	ctx, cancel := context.WithCancel(item.local)
	done := make(chan struct{})
	item.cancel, item.done = cancel, done
	item.running, item.automatic, item.paused = true, automatic, false
	item.problem = ""
	item.phase = "downloading"
	if !item.own && item.cached {
		item.phase = "confirming"
	}
	if item.own {
		item.phase = "uploading"
	}
	if source != nil {
		item.phase = "encrypting"
	}
	f.emitLocked(item)
	f.jobs.Go(func() {
		defer cancel()
		var e error
		op := logOp{"attachment", "download"}
		if item.own {
			op.name = "upload"
		}
		finish := f.r.l.t.log.measure(op)
		defer func() { finish(e) }()
		if item.own {
			if source != nil {
				e = f.encrypt(ctx, item, source)
				source.Close()
			}
			if e == nil {
				e = f.upload(ctx, item)
				if e != nil && item.sent && ctx.Err() == nil {
					f.failPublishedUpload(ctx, item, e)
				}
			}
		} else {
			if !item.cached {
				e = f.download(ctx, item)
			}
			if e == nil {
				e = f.receipt(ctx, item)
			}
		}
		f.mu.Lock()
		defer f.mu.Unlock()
		item.running = false
		if item.discarded {
			f.discardLocked(item)
			f.emitLocked(item)
			close(done)
			f.scheduleLocked()
			return
		}
		item.phase = "ready"
		if e != nil {
			if item.paused {
				item.phase = "paused"
			} else {
				item.problem = errorCode(e)
				item.phase = "failed"
				if item.needsCancel {
					item.phase = "cancelPending"
				}
				if item.own && !item.cached {
					item.phase = "missed"
				}
				if !item.own && item.cached {
					item.phase = "receiptPending"
				}
			}
		}
		if e != nil && item.own && !item.attempted {
			item.phase = "missed"
			f.discardLocked(item)
		}
		item.settleUpload()
		if f.items[item.d.ID] == item {
			f.emitLocked(item)
		}
		close(done)
		f.scheduleLocked()
	})
	return nil
}

// Report a control once, using only the direction and phase known locally.
// A retry of a verified download sends a receipt and fetches no more bytes.
func (item *transfer) controlEvent(action string) logOp {
	switch action {
	case "resume":
		if item.own {
			return logOp{"attachment", "retryUpload"}
		}
		if item.cached {
			return logOp{"attachment", "retryReceipt"}
		}
		return logOp{"attachment", "retryDownload"}
	case "pause":
		if item.own {
			return logOp{"attachment", "pauseUpload"}
		}
		return logOp{"attachment", "pauseDownload"}
	case "cancel":
		if item.own && !item.sent && !item.publicationUnknown {
			return logOp{"attachment", "cancelPreparation"}
		}
		if item.own {
			return logOp{"attachment", "cancelUpload"}
		}
	}
	return logOp{}
}

func (f *library) control(ctx context.Context, id, action string) (err error) {
	f.life.Lock()
	defer f.life.Unlock()
	f.mu.Lock()
	item := f.items[id]
	if item == nil || f.closed || f.clearing || item.discarded {
		f.mu.Unlock()
		return noFile
	}
	finish := f.r.l.t.log.measure(item.controlEvent(action))
	defer func() { finish(err) }()
	if action == "resume" {
		defer f.mu.Unlock()
		if item.needsCancel || item.phase == "cancelled" || item.phase == "missed" || item.own && (!item.cached || item.state.CompletedAt != 0) || !item.own && item.reported || item.state.State.Terminal() {
			return noFile
		}
		// While the sender is still uploading, resume the waiting job.
		// Requesting a GET ticket now would fail even on a healthy link.
		if !item.own && !item.cached && !item.running && item.state.State != store.AttachmentCompleted {
			item.phase, item.problem, item.paused = "waiting", "", false
			f.emitLocked(item)
			f.refresh()
			return nil
		}
		return f.launchLocked(item, false, nil)
	}
	if item.phase == "cancelled" || item.phase == "missed" && !item.needsCancel || action != "pause" && action != "cancel" || !item.own && action == "cancel" || action == "pause" && (item.needsCancel || item.own && !item.sent || !item.own && item.cached) {
		f.mu.Unlock()
		return invalid
	}
	item.paused = true
	if item.running {
		item.cancel()
		done := item.done
		f.mu.Unlock()
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-done:
		}
		f.mu.Lock()
	}
	if !item.own {
		if !item.cached {
			item.phase = "paused"
		}
		f.emitLocked(item)
		f.mu.Unlock()
		return nil
	}
	attempted := item.attempted
	if action == "cancel" {
		item.needsCancel = true
	}
	f.mu.Unlock()
	var e error
	if attempted {
		e = f.modify(ctx, item, action)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	// The ordered catalog may already have resolved an ambiguous pause or
	// cancellation. Do not overwrite that decision with a late error.
	if item.settleUpload() {
		f.emitLocked(item)
		return nil
	}
	if e != nil && !(action == "cancel" && !item.sent && !item.publicationUnknown && status(e, 404)) {
		item.problem = errorCode(e)
		if item.needsCancel {
			item.phase = "cancelPending"
		} else {
			item.phase = "paused"
		}
		f.emitLocked(item)
		return e
	}
	item.problem = ""
	item.needsCancel = false
	if action == "cancel" {
		item.phase = "cancelled"
		item.paused = false
		f.discardLocked(item)
	} else {
		item.phase = "paused"
	}
	f.emitLocked(item)
	return nil
}

func (f *library) clearCache(ctx context.Context, closing bool) error {
	f.life.Lock()
	defer f.life.Unlock()
	f.mu.Lock()
	f.clearing = true
	f.closed = closing
	f.epoch++
	for _, item := range f.items {
		if item.running {
			item.cancel()
		}
	}
	f.mu.Unlock()
	f.jobs.Wait()
	f.mu.Lock()
	old := f.items
	f.items = map[string]*transfer{}
	f.quota = 0
	f.lastCatalog, f.lastList = 0, 0
	f.mu.Unlock()
	// Clear locally even when the server is no longer reachable. A released
	// admission causes incomplete server uploads to be cancelled independently.
	for _, item := range old {
		if item.revoke != nil {
			item.revoke()
		}
		clear(item.d.Key)
	}
	e := os.RemoveAll(f.dir)
	f.mu.Lock()
	if !closing && f.r.ctx.Err() == nil {
		f.r.notify("cacheCleared", obj{"entry": f.r.entry, "epoch": f.epoch})
	}
	f.clearing = false
	f.mu.Unlock()
	if !closing {
		stop, cancel := context.WithTimeout(ctx, 3*time.Second)
		defer cancel()
		for _, item := range old {
			if item.own && item.attempted && item.state.CompletedAt == 0 && !item.state.State.Terminal() && stop.Err() == nil {
				var a store.Attachment
				_ = f.request(stop, "cancel", fileRequest{ID: item.d.ID}, &a)
			}
		}
	}
	if e != nil && !errors.Is(e, os.ErrNotExist) {
		return cacheFailed
	}
	return nil
}
func (f *library) close() {
	f.streams.Wait()
	_ = f.clearCache(f.r.ctx, true)
}
