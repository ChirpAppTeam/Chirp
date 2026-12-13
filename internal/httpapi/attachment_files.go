package httpapi

import (
	"context"
	"fmt"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/logging"
)

type fileAccess uint8

const (
	readFile fileAccess = iota
	writeFile
	createFile
)

// Entries exist only while a request or cleanup owns this ID. The mutex
// protects the registry, never a database call, filesystem operation or client.
type attachmentUse struct {
	users     int
	writer    bool
	exclusive bool
	discard   bool
}

func (f *AttachmentStorage) acquire(id string, access fileAccess) bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	u := f.inUse[id]
	if u.exclusive || u.discard || (access == createFile && u.users != 0) || (access == writeFile && u.writer) {
		return false
	}
	u.users++
	u.exclusive = access == createFile
	u.writer = u.writer || access == writeFile
	f.inUse[id] = u
	return true
}

func (f *AttachmentStorage) release(id string, access fileAccess) {
	f.mu.Lock()
	u := f.inUse[id]
	u.users--
	if access == writeFile {
		u.writer = false
	}
	switch {
	case u.users != 0:
		f.inUse[id] = u
	case u.discard:
		// Keep the ID reserved until the last file handle is closed and
		// cleanup finishes. In particular, cancellation never waits for IO.
		f.inUse[id] = attachmentUse{exclusive: true}
	default:
		delete(f.inUse, id)
	}
	f.mu.Unlock()
	if u.users == 0 && u.discard {
		// The last request may already be disconnected. The periodic sweep
		// retries failed removals, including after the tombstone expires.
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		if err := f.removeInactive(ctx, id); err != nil {
			f.logger.Warn("Deferred attachment cleanup failed", "event", "attachment.cleanup_pending", "error_kind", logging.ErrorKind(err))
		}
	}
}

func (f *AttachmentStorage) discard(ctx context.Context, id string) error {
	f.mu.Lock()
	u, busy := f.inUse[id]
	if busy {
		u.discard = true
		f.inUse[id] = u
		f.mu.Unlock()
		return nil
	}
	f.inUse[id] = attachmentUse{exclusive: true}
	f.mu.Unlock()
	return f.removeInactive(ctx, id)
}

// The directory scan and terminal notifications are hints. A newer creation
// may already have reused this ID. Check the current row under exclusive use.
func (f *AttachmentStorage) removeInactive(ctx context.Context, id string) error {
	for {
		active, err := f.db.AttachmentActive(ctx, id)
		if err == nil && !active {
			if removeErr := f.root.RemoveAll(id); removeErr != nil {
				err = fmt.Errorf("remove inactive attachment: %w", removeErr)
			}
		}
		f.mu.Lock()
		// The current row may have retired while we checked an older hint.
		// Keep the reservation and check the new notification before releasing.
		if err == nil && active && f.inUse[id].discard {
			f.inUse[id] = attachmentUse{exclusive: true}
			f.mu.Unlock()
			continue
		}
		delete(f.inUse, id)
		f.mu.Unlock()
		return err
	}
}
