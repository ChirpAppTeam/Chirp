package httpapi

import (
	"context"
	"crypto/sha512"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"sync"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpresponse"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type attachmentRevision struct {
	revision uint64
	changed  chan struct{}
	watchers int
}
type attachmentFeed struct {
	mu           sync.Mutex
	started      time.Time
	floor        uint64
	rooms        map[string]*attachmentRevision
	streams      map[string]uint64
	nextStream   uint64
	disconnected map[string]time.Time
}

const attachmentDisconnectGrace = 6 * time.Second

func newAttachmentFeed() *attachmentFeed {
	return &attachmentFeed{started: time.Now(), floor: 1, rooms: map[string]*attachmentRevision{}, streams: map[string]uint64{}, disconnected: map[string]time.Time{}}
}

func (f *attachmentFeed) roomLocked(room string) *attachmentRevision {
	r := f.rooms[room]
	if r == nil {
		r = &attachmentRevision{revision: f.floor, changed: make(chan struct{})}
		f.rooms[room] = r
	}
	return r
}

// Keep the channel attached to its room for the lifetime of the file event stream.
func (f *attachmentFeed) watchRoom(room string) func() {
	f.mu.Lock()
	r := f.roomLocked(room)
	r.watchers++
	f.mu.Unlock()
	return func() {
		f.mu.Lock()
		defer f.mu.Unlock()
		r.watchers--
	}
}

// A time-based floor keeps revisions monotonic after eviction without exposing
// how many changes other rooms have made. A very busy room can outpace the
// floor and is retained until a later sweep can safely forget its revision.
func (f *attachmentFeed) pruneRooms(now time.Time) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if elapsed := now.Sub(f.started).Microseconds(); elapsed > 0 {
		f.floor = max(f.floor, uint64(elapsed)+1)
	}
	for room, r := range f.rooms {
		if r.watchers == 0 && r.revision < f.floor {
			delete(f.rooms, room)
		}
	}
}

func (f *attachmentFeed) snapshot(room string) (uint64, <-chan struct{}) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if r := f.rooms[room]; r != nil {
		return r.revision, r.changed
	}
	return f.floor, nil
}

// Catalog requests can fail authorization. Reading their revision must not
// allocate a persistent feed for an arbitrary room supplied by the requester.
func (f *attachmentFeed) currentRevision(room string) uint64 {
	revision, _ := f.snapshot(room)
	return revision
}

func (f *attachmentFeed) notify(room string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	r := f.roomLocked(room)
	r.revision++
	close(r.changed)
	r.changed = make(chan struct{})
}

func (f *attachmentFeed) notifyRooms(rooms []string) {
	seen := make(map[string]bool, len(rooms))
	for _, room := range rooms {
		if !seen[room] {
			f.notify(room)
			seen[room] = true
		}
	}
}

func (f *attachmentFeed) registerLocked(identity string) func() {
	// A late disconnect must not take a replacement stream offline.
	f.nextStream++
	stream := f.nextStream
	f.streams[identity] = stream
	delete(f.disconnected, identity)
	return func() {
		f.mu.Lock()
		defer f.mu.Unlock()
		if f.streams[identity] == stream {
			delete(f.streams, identity)
			f.disconnected[identity] = time.Now()
		}
	}
}

func (f *attachmentFeed) onlineLocked(identity string) bool {
	if _, ok := f.streams[identity]; ok {
		return true
	}
	when, ok := f.disconnected[identity]
	return ok && time.Since(when) < attachmentDisconnectGrace
}

func (f *attachmentFeed) online(identity string) bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.onlineLocked(identity)
}

// Serialize reconnect with expiry and audience capture. A connection returning
// after the grace period cannot reclaim pending deliveries from its old entry.
func (f *AttachmentStorage) connect(ctx context.Context, identity string) (func(), error) {
	f.feed.mu.Lock()
	var changed []store.Attachment
	if when, ok := f.feed.disconnected[identity]; ok && time.Since(when) >= attachmentDisconnectGrace {
		var err error
		changed, err = f.db.SkipAttachmentRecipients(ctx, []string{identity})
		if err != nil {
			f.feed.mu.Unlock()
			return nil, err
		}
	}
	unregister := f.feed.registerLocked(identity)
	f.feed.mu.Unlock()
	if err := f.applyDeliveryChanges(ctx, changed); err != nil {
		unregister()
		return nil, err
	}
	return unregister, nil
}

func (f *AttachmentStorage) removeAccount(ctx context.Context, work *store.AccountDeletion) error {
	// Invalidate unused downloads on all logins, including tickets issued
	// while another device held the account's previous login.
	f.mu.Lock()
	for token, ticket := range f.tickets {
		if ticket.member.ID == work.MemberID {
			delete(f.tickets, token)
		}
	}
	f.mu.Unlock()
	return f.applyDeliveryChanges(ctx, work.Transfers)
}

func (f *AttachmentStorage) applyDeliveryChanges(ctx context.Context, changed []store.Attachment) error {
	rooms := make([]string, 0, len(changed))
	for _, a := range changed {
		rooms = append(rooms, a.RoomID)
	}
	// Publish every committed transition before attempting fallible disk cleanup.
	f.feed.notifyRooms(rooms)
	var failures []error
	for _, a := range changed {
		if a.State.Terminal() {
			f.mu.Lock()
			for k, ticket := range f.tickets {
				if ticket.transfer == a.TransferID {
					delete(f.tickets, k)
				}
			}
			f.mu.Unlock()
			if err := f.discard(ctx, a.ID); err != nil {
				failures = append(failures, err)
			}
		}
	}
	return errors.Join(failures...)
}

func (f *AttachmentStorage) reconcile(ctx context.Context) error {
	f.feed.mu.Lock()
	var offline []string
	for identity, when := range f.feed.disconnected {
		if time.Since(when) >= attachmentDisconnectGrace {
			offline = append(offline, identity)
		}
	}
	dropped, err := f.db.SkipAttachmentRecipients(ctx, offline)
	if err == nil {
		for _, identity := range offline {
			delete(f.feed.disconnected, identity)
		}
	}
	f.feed.mu.Unlock()
	if err != nil {
		return err
	}
	changed, err := f.db.ReconcileAttachments(ctx)
	return errors.Join(err, f.applyDeliveryChanges(ctx, append(dropped, changed...)))
}

func (f *AttachmentStorage) verify(ctx context.Context, a store.Attachment) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	file, err := f.root.Open(a.ID + "/ciphertext")
	if err != nil {
		return err
	}
	defer file.Close()
	if err := checkCiphertextSize(file, a.Size); err != nil {
		return err
	}
	digest := sha512.New384()
	buffer := make([]byte, 32*1024)
	var total int64
	for {
		if err := ctx.Err(); err != nil {
			return err
		}
		n, err := file.Read(buffer)
		total += int64(n)
		if total > a.Size {
			return errCiphertextSize
		}
		digest.Write(buffer[:n])
		if err == io.EOF {
			break
		}
		if err != nil {
			return err
		}
	}
	if total != a.Size {
		return errCiphertextSize
	}
	if hex.EncodeToString(digest.Sum(nil)) != a.Digest {
		return store.ErrAttachmentConflict
	}
	return nil
}

func (s *Server) attachmentTerminal(w http.ResponseWriter, state store.AttachmentState) {
	if state == store.AttachmentCancelled {
		httpresponse.Error(w, 410, "ATTACHMENT_CANCELLED", "发送者已取消未完成附件")
		return
	}
	httpresponse.Error(w, 410, "ATTACHMENT_EXPIRED", "附件已过期")
}
