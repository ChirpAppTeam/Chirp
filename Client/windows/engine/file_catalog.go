//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"context"
	"errors"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// A complete list, a single-item read and write replies can finish in any
// order. The catalog revision belongs to the room. Each attachment has its
// own revision and the local cache has a separate lifetime.
type catalogRead struct {
	id              string
	epoch, sequence uint64
	known           map[string]uint64
}

func (f *library) beginReadLocked(id string) catalogRead {
	f.sequence++
	read := catalogRead{id: id, epoch: f.epoch, sequence: f.sequence}
	if id == "" {
		read.known = make(map[string]uint64, len(f.items))
		for key, item := range f.items {
			read.known[key] = item.state.Revision
		}
	}
	return read
}

func validRemoteFile(a store.Attachment, room string) bool {
	if a.RoomID != room || !store.ValidAttachmentID(a.ID) || key(a.TransferID) == nil ||
		!store.ValidCiphertextDigest(a.Digest) || a.Size < 16 || a.Size > store.MaxAttachmentBytes ||
		a.Revision == 0 || a.UpdatedAt <= 0 || a.CompletedAt < 0 || a.ExpiresAt <= 0 || a.ExpiresAt > 253402300799 ||
		a.Uploaded < 0 || a.Uploaded > a.ChunkCount() {
		return false
	}
	if s := a.Delivery; s != nil {
		if s.Pending < 0 || s.Received < 0 || s.Skipped < 0 || s.Pending > 9 || s.Received > 9 || s.Skipped > 9 ||
			s.Pending+s.Received+s.Skipped > 9 || a.State.Terminal() && s.Pending != 0 {
			return false
		}
	}
	switch a.State {
	case store.AttachmentReserved:
		return a.CompletedAt == 0 && a.Uploaded == 0
	case store.AttachmentUploading, store.AttachmentPaused, store.AttachmentCancelled:
		return a.CompletedAt == 0
	case store.AttachmentCompleted, store.AttachmentDelivered:
		return a.CompletedAt > 0 && a.Uploaded == a.ChunkCount()
	case store.AttachmentExpired:
		return a.CompletedAt == 0 || a.Uploaded == a.ChunkCount()
	}
	return false
}

// A write never supplies delivery totals. Keep a read of the very same
// revision, but never carry old counts into a later revision.
func (item *transfer) nextState(a store.Attachment, read bool) (store.Attachment, error) {
	d, prior := item.d, item.state
	if !validRemoteFile(a, d.Room) || a.ID != d.ID || a.Size != d.ciphertextSize() || a.Digest != hx(d.Digest) ||
		prior.TransferID != "" && (a.TransferID != prior.TransferID || a.ExpiresAt != prior.ExpiresAt) {
		return prior, fileConflict
	}
	if s := a.Delivery; s != nil {
		if !item.own || !read || s.Pending+s.Received+s.Skipped != item.count {
			return prior, fileConflict
		}
	} else if item.own && read {
		return prior, fileInvalid
	}
	if a.Revision < prior.Revision {
		return prior, nil
	}
	if a.Uploaded < prior.Uploaded || prior.CompletedAt > 0 && a.CompletedAt != prior.CompletedAt ||
		prior.State.Terminal() && a.State != prior.State {
		return prior, fileConflict
	}
	if prior.Revision == a.Revision {
		// The service can project expiry before its cleanup transaction.
		if a.Uploaded != prior.Uploaded || a.CompletedAt != prior.CompletedAt ||
			a.State != prior.State && a.State != store.AttachmentExpired {
			return prior, fileConflict
		}
		if !read && a.State == prior.State {
			a.Delivery = prior.Delivery
		}
	}
	return a, nil
}

// A completed upload can win a cancellation race, including when neither
// write reply arrived. Its verified local copy remains available on expiry.
func (item *transfer) settleUpload() bool {
	if !item.own || !item.state.State.Terminal() && item.state.CompletedAt == 0 {
		return false
	}
	item.needsCancel, item.paused, item.problem = false, false, ""
	switch {
	case item.state.CompletedAt > 0:
		item.phase, item.progress = "ready", item.state.Size
	case item.state.State == store.AttachmentCancelled:
		item.phase = "cancelled"
	default:
		item.phase = "missed"
	}
	return true
}

func (f *library) applyFileLocked(item *transfer, a store.Attachment, sequence uint64) {
	prior := item.state
	hidden := item.hidden
	if sequence != 0 {
		item.lastRead = max(item.lastRead, sequence)
		item.hidden = false
	}
	item.state = a
	item.settleUpload()
	if a.State == store.AttachmentCancelled || a.State == store.AttachmentExpired && (!item.cached || a.CompletedAt == 0) ||
		a.State == store.AttachmentDelivered && !item.cached {
		f.discardLocked(item)
	}
	if hidden != item.hidden || prior.Revision != a.Revision || prior.State != a.State ||
		(prior.Delivery == nil) != (a.Delivery == nil) || prior.Delivery != nil && a.Delivery != nil && *prior.Delivery != *a.Delivery {
		f.emitLocked(item)
	}
}

func (f *library) forgetReportLocked(item *transfer, sequence uint64) {
	if sequence < item.lastRead {
		return
	}
	// Fence every read that had already begun when visibility ended.
	f.sequence++
	item.lastRead = f.sequence
	item.hidden = true
	item.state.Delivery = nil
	if !item.own && !item.cached {
		item.phase = "missed"
		f.discardLocked(item)
	}
	f.emitLocked(item)
}

func (f *library) finishReadLocked(read catalogRead, catalog fileCatalog) error {
	if f.clearing || f.closed || read.epoch != f.epoch {
		return noFile
	}
	if catalog.Revision == 0 || catalog.Files == nil || len(catalog.Files) > 256 ||
		read.id != "" && (len(catalog.Files) != 1 || catalog.Files[0].ID != read.id) {
		return fileInvalid
	}
	if read.id == "" && (catalog.Revision < f.lastCatalog ||
		catalog.Revision == f.lastCatalog && read.sequence < f.lastList) {
		return nil
	}
	seen := make(map[string]bool, len(catalog.Files))
	type change struct {
		item *transfer
		file store.Attachment
	}
	changes := make([]change, 0, len(catalog.Files))
	for _, a := range catalog.Files {
		if seen[a.ID] || !validRemoteFile(a, f.r.room) {
			return fileInvalid
		}
		seen[a.ID] = true
		item := f.items[a.ID]
		if item == nil || item.own && !item.attempted || read.sequence < item.lastRead || a.Revision < item.state.Revision {
			continue
		}
		next, err := item.nextState(a, true)
		if err != nil {
			return err
		}
		changes = append(changes, change{item, next})
	}
	// Never expose a partially accepted catalog.
	for _, c := range changes {
		f.applyFileLocked(c.item, c.file, read.sequence)
	}
	if read.id == "" {
		f.lastCatalog, f.lastList = catalog.Revision, read.sequence
		for id, revision := range read.known {
			item := f.items[id]
			if seen[id] || revision == 0 || item == nil || item.hidden || item.state.Revision != revision {
				continue
			}
			f.forgetReportLocked(item, read.sequence)
		}
	}
	f.scheduleLocked()
	return nil
}

func (f *library) hideDeniedLocked(read catalogRead, err error) {
	if f.clearing || f.closed || read.epoch != f.epoch || read.id == "" ||
		!(status(err, 401) || status(err, 403) || status(err, 404) || status(err, 410) || errors.Is(err, fileConflict)) {
		return
	}
	if item := f.items[read.id]; item != nil && item.state.Revision != 0 {
		f.forgetReportLocked(item, read.sequence)
	}
}

func (f *library) catalog(ctx context.Context, id string) ([]store.Attachment, error) {
	f.mu.Lock()
	read := f.beginReadLocked(id)
	f.mu.Unlock()
	var catalog fileCatalog
	err := f.request(ctx, "catalog", fileRequest{ID: id}, &catalog)
	f.mu.Lock()
	defer f.mu.Unlock()
	if err != nil {
		f.hideDeniedLocked(read, err)
		return nil, err
	}
	if err = f.finishReadLocked(read, catalog); err != nil {
		return nil, err
	}
	return catalog.Files, nil
}

// Pausing for an ordered switch must not publish to a different audience.
// Once a descriptor has been sent, later chunks remain bound to that
// original transfer and do not require the old members to stay in the room.
func (f *library) waitRound(ctx context.Context, d *descriptor) (string, error) {
	// Publication is bounded by the reservation's expiry. While the same
	// audience and permit are valid, allow the media track to rebind.
	_, bounded := ctx.Deadline()
	for {
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		r := f.r
		r.gate.Lock()
		live := r.live
		matches := d.matches(r, live, r.entry)
		ok := matches && r.chatReady()
		wait := matches && r.authorizedRound() && (r.grant == 0 || r.suspended && r.replacing != nil ||
			bounded && !r.suspended && ticks() < r.grant)
		r.gate.Unlock()
		if ok {
			return live.name, nil
		}
		if !matches {
			return "", failure("RECIPIENTS_CHANGED")
		}
		if !wait {
			return "", noPermit
		}
		if e := waitFor(ctx, 50*time.Millisecond); e != nil {
			return "", e
		}
	}
}
