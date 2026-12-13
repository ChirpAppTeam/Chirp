//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"errors"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func localPath(path string) bool {
	return filepath.IsAbs(path) && filepath.Clean(path) == path && (runtime.GOOS != "windows" || len(filepath.VolumeName(path)) == 2)
}
func (f *library) send(path, mime, audience string, epoch uint64, maintenance int64, thumbnail []byte) (string, error) {
	f.life.RLock()
	defer f.life.RUnlock()
	r := f.r
	r.gate.Lock()
	a := r.live
	allowed := r.chatReady() && hx(a.audience) == audience && len(a.members) > 1
	r.gate.Unlock()
	if !allowed {
		return "", noPermit
	}
	if w := r.l.lobby.Load().Maintenance; w.Active || w.Revision != maintenance {
		return "", failure("MAINTENANCE")
	}
	if !localPath(path) {
		return "", fileInvalid
	}
	info, e := os.Lstat(path)
	if e != nil || !info.Mode().IsRegular() {
		return "", fileInvalid
	}
	source, e := os.Open(path)
	if e != nil {
		return "", noFile
	}
	queued := false
	d := &descriptor{Version: 6, SID: r.l.t.site.SID, Session: a.session, Room: r.room, Sender: r.entry, Roster: a.audience, ID: hx(id()[:16]), Name: info.Name(), Size: info.Size(), MIME: mime, Key: id(), Digest: make([]byte, 48)}
	defer func() {
		if !queued {
			source.Close()
			clear(d.Key)
		}
	}()
	if stat, e := source.Stat(); e != nil || !os.SameFile(info, stat) || stat.Size() != d.Size {
		return "", fileInvalid
	}
	if !d.image() || d.Size > maxImage {
		d.MIME = "application/octet-stream"
		thumbnail = nil
	}
	if !d.valid() {
		return "", fileInvalid
	}
	if len(thumbnail) > 0 {
		d.Thumbnail, e = d.thumbnail(thumbnail, true, r.l.t.log)
		if e != nil {
			return "", e
		}
	}
	row := r.messageView(a, r.entry, "")
	f.mu.Lock()
	defer f.mu.Unlock()
	if epoch != f.epoch {
		return "", noFile
	}
	if w := r.l.lobby.Load().Maintenance; w.Active || w.Revision != maintenance {
		return "", failure("MAINTENANCE")
	}
	pending := 0
	for _, item := range f.items {
		if !item.own {
			continue
		}
		if item.running {
			return "", fileBusy
		}
		if !item.state.State.Terminal() && item.state.CompletedAt == 0 && item.phase != "cancelled" && item.phase != "missed" {
			pending++
		}
	}
	if pending >= 16 {
		return "", fileQuota
	}
	item, e := f.addLocked(d, a, true)
	if e != nil {
		return "", e
	}
	item.phase, item.selection = "encrypting", maintenance
	row["file"] = f.infoLocked(item)
	r.notify("chat", row)
	if e = f.launchLocked(item, false, source); e != nil {
		item.revoke()
		delete(f.items, d.ID)
		f.quota -= d.ciphertextSize()
		return "", e
	}
	queued = true
	return d.ID, nil
}

func (f *library) encrypt(ctx context.Context, item *transfer, source *os.File) error {
	output, e := os.OpenFile(item.path, os.O_CREATE|os.O_WRONLY|os.O_EXCL, 0600)
	if e != nil {
		return cacheFailed
	}
	hash, e := item.d.transform(ctx, source, output, true, f.r.l.t.log)
	if e == nil {
		e = output.Sync()
	}
	closeErr := output.Close()
	if e != nil || closeErr != nil {
		os.Remove(item.path)
		return cacheFailed
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if ctx.Err() != nil || item.discarded {
		_ = os.Remove(item.path)
		return noFile
	}
	item.d.Digest = hash
	item.cached = true
	item.phase = "reserving"
	f.emitLocked(item)
	return nil
}
func (f *library) reserve(ctx context.Context, item *transfer) (fileReport, error) {
	var v fileReport
	d := item.d
	for attempt := 0; attempt < 2; attempt++ {
		if item.attempted {
			found, e := f.report(ctx, item)
			if e == nil {
				return found, nil
			}
			if !status(e, 404) {
				return v, e
			}
		} else if f.r.l.lobby.Load().Maintenance.Active {
			return v, failure("MAINTENANCE")
		}
		round, e := f.waitRound(ctx, d)
		if e != nil {
			return v, e
		}
		var t ticket
		f.mu.Lock()
		if ctx.Err() != nil || item.discarded {
			f.mu.Unlock()
			return v, noFile
		}
		if w := f.r.l.lobby.Load().Maintenance; !item.attempted && (w.Active || w.Revision != item.selection) {
			f.mu.Unlock()
			return v, failure("MAINTENANCE")
		}
		item.attempted = true
		f.mu.Unlock()
		e = f.request(ctx, "reserve", fileRequest{ID: d.ID, Round: round, Size: d.ciphertextSize(), Digest: hx(d.Digest)}, &t)
		if e != nil {
			if transient(e) && attempt == 0 {
				continue
			}
			return v, e
		}
		if !t.valid() {
			return v, fileInvalid
		}
		v, e = f.report(ctx, item)
		if e != nil {
			return v, e
		}
		if v.File.TransferID != t.Transfer || v.File.ExpiresAt != t.Expires {
			return v, fileConflict
		}
		v.firstPut = &t
		return v, nil
	}
	return v, fileBusy
}

func (f *library) publishFile(ctx context.Context, item *transfer) error {
	d := item.d
	wire := pack(d)
	defer clear(wire)
	for {
		round, e := f.waitRound(ctx, d)
		if e != nil {
			if errors.Is(e, failure("RECIPIENTS_CHANGED")) {
				f.cancelReservation(item, e)
			}
			return e
		}
		e = f.r.sendMessage(ctx, round, chatFile, wire)
		if e == nil {
			break
		}
		// Only the explicit local pre-seal refusal is safe to repeat.
		// Even a server error with a similar code could follow a commit.
		if e != noPermit {
			f.cancelReservation(item, nil)
			return e
		}
		if e = waitFor(ctx, 50*time.Millisecond); e != nil {
			return e
		}
	}
	f.mu.Lock()
	item.sent = true
	item.phase = "uploading"
	f.emitLocked(item)
	f.mu.Unlock()
	return nil
}

// After publication the recipients can already see the transfer. Advertise
// a retryable interruption to them, or end a permanently failed upload.
// An explicit user pause or cancellation has its own control request.
func (f *library) failPublishedUpload(ctx context.Context, item *transfer, err error) {
	if !transient(err) {
		f.cancelReservation(item, nil)
		return
	}
	ctx, cancel := context.WithTimeout(ctx, 4*time.Second)
	defer cancel()
	_ = f.modify(ctx, item, "pause")
}

// A nil rejection means the descriptor was (or might have been) submitted.
// In that case only an affirmative server decision can resolve cancellation.
func (f *library) cancelReservation(item *transfer, rejection error) {
	f.mu.Lock()
	if item.discarded || item.settleUpload() {
		f.mu.Unlock()
		return
	}
	item.needsCancel = true
	item.publicationUnknown = !item.sent && rejection == nil
	f.mu.Unlock()
	ctx, cancel := context.WithTimeout(f.r.ctx, 4*time.Second)
	defer cancel()
	err := f.modify(ctx, item, "cancel")
	f.mu.Lock()
	defer f.mu.Unlock()
	if item.settleUpload() {
		return
	}
	// A denied reserve can leave no server record. It is safe to release
	// local bytes only because no key was submitted for this attempt.
	if rejection != nil && status(err, 404) {
		item.needsCancel = false
		item.phase, item.problem = "missed", errorCode(rejection)
		f.discardLocked(item)
	}
}
func (f *library) upload(ctx context.Context, item *transfer) error {
	file, e := os.Open(item.path)
	if e != nil {
		return cacheFailed
	}
	defer file.Close()
	if _, e = item.d.transform(ctx, file, io.Discard, false, f.r.l.t.log); e != nil {
		return e
	}
	var rep fileReport
	if !item.sent {
		rep, e = f.reserve(ctx, item)
		if e != nil {
			// A non-retryable rejection must not keep an unannounced
			// reservation alive or let a later audience retry it.
			if item.attempted && ctx.Err() == nil && e != noPermit && !transient(e) {
				f.cancelReservation(item, e)
			}
			return e
		}
		if rep.File.Uploaded != 0 || rep.File.CompletedAt != 0 || rep.File.State.Terminal() {
			return fileConflict
		}
		publish, stop := context.WithDeadline(ctx, time.Unix(rep.File.ExpiresAt, 0))
		e = f.publishFile(publish, item)
		stop()
		if e != nil {
			return e
		}
	} else {
		rep, e = f.report(ctx, item)
		if e != nil {
			return e
		}
	}
	a := rep.File
	if a.State == store.AttachmentCancelled || a.State == store.AttachmentExpired {
		return fileExpired
	}
	data := make([]byte, store.AttachmentChunkBytes)
	for i := int64(0); i < a.ChunkCount(); i++ {
		if e = ctx.Err(); e != nil {
			return e
		}
		b := data[:a.ChunkSize(i)]
		if _, e = file.ReadAt(b, i*store.AttachmentChunkBytes); e != nil {
			return cacheFailed
		}
		if i < a.Uploaded {
			if rep.Digests[i] != hx(digest(b)) {
				return fileConflict
			}
		} else if e = f.sendPart(ctx, item, a, i, 0, b, rep.firstPut); e != nil {
			return e
		}
		rep.firstPut = nil
		f.progress(item, min(a.Size, (i+1)*store.AttachmentChunkBytes))
	}
	if a.CompletedAt != 0 {
		return nil
	}
	return f.modify(ctx, item, "complete")
}

func (f *library) download(ctx context.Context, item *transfer) error {
	rep, e := f.report(ctx, item)
	if e != nil {
		return e
	}
	a := rep.File
	if a.State != store.AttachmentCompleted {
		return noFile
	}
	file, e := os.OpenFile(item.path, os.O_CREATE|os.O_RDWR, 0600)
	if e != nil {
		return cacheFailed
	}
	defer file.Close()
	stat, e := file.Stat()
	if e != nil || !stat.Mode().IsRegular() {
		return cacheFailed
	}
	existing := min(stat.Size(), a.Size)
	data := make([]byte, store.AttachmentChunkBytes)
	for i := int64(0); i < a.ChunkCount(); i++ {
		pos := i * store.AttachmentChunkBytes
		size := a.ChunkSize(i)
		full := data[:size]
		have := min(size, max(0, existing-pos))
		if have != size {
			have -= have % (64 << 10)
		}
		if have > 0 {
			if _, e = file.ReadAt(full[:have], pos); e != nil {
				return cacheFailed
			}
			if have == size && hx(digest(full)) != rep.Digests[i] {
				have = 0
				existing = pos
			}
		}
		for have < size {
			if e = ctx.Err(); e != nil {
				return e
			}
			part := int64(128 << 10)
			if f.speed() != fastFileRate {
				part = 64 << 10
			}
			b := full[have:min(size, have+part)]
			if e = f.sendPart(ctx, item, a, i, have, b, nil); e != nil {
				return e
			}
			if _, e = file.WriteAt(b, pos+have); e != nil {
				return cacheFailed
			}
			have += int64(len(b))
			f.progress(item, pos+have)
		}
		if hx(digest(full)) != rep.Digests[i] {
			_ = file.Truncate(pos)
			return fileConflict
		}
	}
	if file.Truncate(a.Size) != nil || file.Sync() != nil {
		return cacheFailed
	}
	if _, e = item.d.transform(ctx, file, io.Discard, false, f.r.l.t.log); e != nil {
		return e
	}
	f.mu.Lock()
	if ctx.Err() != nil || item.discarded {
		f.mu.Unlock()
		return noFile
	}
	item.cached = true
	item.progress = a.Size
	item.phase = "confirming"
	f.emitLocked(item)
	// The ciphertext and all tags have been verified. A delayed receipt
	// must not hold the only automatic slot or an open cache file.
	f.scheduleLocked()
	f.mu.Unlock()
	return nil
}

func (f *library) receipt(ctx context.Context, item *transfer) error {
	f.mu.Lock()
	expires := item.state.ExpiresAt
	f.mu.Unlock()
	return retryReceipt(ctx, expires, func(attempt context.Context) error {
		err := f.modify(attempt, item, "received")
		f.mu.Lock()
		defer f.mu.Unlock()
		if err == nil {
			item.reported = true
		} else if transient(err) && item.phase != "receiptPending" {
			item.phase = "receiptPending"
			f.emitLocked(item)
		}
		return err
	})
}

// /files/received is idempotent for this original, verified admission. Do
// not request any more ciphertext when only the acknowledgement was lost.
func retryReceipt(ctx context.Context, expires int64, send func(context.Context) error) error {
	ctx, cancel := context.WithDeadline(ctx, time.Unix(expires, 0))
	defer cancel()
	for ctx.Err() == nil {
		if err := send(ctx); err == nil || !transient(err) {
			return err
		}
		if err := waitFor(ctx, 2*time.Second); err != nil {
			return err
		}
	}
	return ctx.Err()
}

// Keep preview responses small so even a large image does not monopolize
// the pipe carrying call state and voice frames. No file key leaves Go.
func (f *library) preview(ctx context.Context, id string, index int64, thumb bool) (obj, error) {
	f.life.RLock()
	defer f.life.RUnlock()
	f.mu.Lock()
	item := f.items[id]
	if item == nil || item.discarded || f.closed || !item.d.image() || !item.cached && !thumb {
		f.mu.Unlock()
		return nil, noFile
	}
	d := *item.d
	d.Key = append([]byte(nil), d.Key...)
	defer clear(d.Key)
	f.mu.Unlock()
	if ctx.Err() != nil || item.local.Err() != nil {
		return nil, noRoom
	}
	if thumb {
		plain, e := d.thumbnail(d.Thumbnail, false, f.r.l.t.log)
		if e != nil {
			return nil, e
		}
		return obj{"data": plain, "done": true}, nil
	}
	if index < 0 || index >= d.records() {
		return nil, fileInvalid
	}
	file, e := os.Open(item.path)
	if e != nil {
		return nil, cacheFailed
	}
	defer file.Close()
	buf := make([]byte, d.recordLength(index)+16)
	if _, e = file.ReadAt(buf, index*(recordSize+16)); e != nil {
		return nil, cacheFailed
	}
	block, e := aes.NewCipher(d.Key)
	if e != nil {
		return nil, fileInvalid
	}
	g, e := cipher.NewGCM(block)
	if e != nil {
		return nil, fileInvalid
	}
	plain, e := d.openRecord(g, index, buf)
	if e != nil {
		return nil, e
	}
	return obj{"data": plain, "done": index+1 == d.records()}, nil
}
func (f *library) save(ctx context.Context, id, dir string) (string, error) {
	f.life.RLock()
	defer f.life.RUnlock()
	f.mu.Lock()
	item := f.items[id]
	if item == nil || item.discarded || !item.cached || f.closed {
		f.mu.Unlock()
		return "", noFile
	}
	d := *item.d
	d.Key = append([]byte(nil), d.Key...)
	defer clear(d.Key)
	f.mu.Unlock()
	if !localPath(dir) {
		return "", writeFailed
	}
	file, e := os.Open(item.path)
	if e != nil {
		return "", cacheFailed
	}
	defer file.Close()
	return d.export(ctx, item.local, file, dir, f.r.l.t.log)
}

func (d *descriptor) export(ctx, room context.Context, source io.Reader, dir string, log *clientLog) (string, error) {
	if ctx.Err() != nil || room.Err() != nil {
		return "", noRoom
	}
	// A revocation can arrive on the room stream during an export.
	// Stop decoding at the next record, even if the UI is still awaiting its reply.
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	detach := context.AfterFunc(room, cancel)
	defer detach()
	tmp, e := os.CreateTemp(dir, ".chirp-*.tmp")
	if e != nil {
		return "", writeFailed
	}
	defer os.Remove(tmp.Name())
	// Never write decrypted content to a volume that cannot retain its origin.
	if e = markDownload(tmp.Name()); e != nil {
		tmp.Close()
		return "", markFailed
	}
	_, e = d.transform(ctx, source, tmp, false, log)
	if e == nil && tmp.Sync() != nil {
		e = writeFailed
	}
	closed := tmp.Close()
	if ctx.Err() != nil || room.Err() != nil {
		return "", noRoom
	}
	if closed != nil || errors.Is(e, writeFailed) {
		return "", writeFailed
	}
	if e != nil {
		return "", cacheFailed
	}
	name := saveName(d.Name)
	if e = publishDownload(tmp.Name(), filepath.Join(dir, name)); e != nil {
		if errors.Is(e, os.ErrExist) {
			return "", failure("FILE_ALREADY_EXISTS")
		}
		return "", writeFailed
	}
	return name, nil
}
