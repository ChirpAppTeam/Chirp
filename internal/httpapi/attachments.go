package httpapi

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha512"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpresponse"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/logging"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// The current deployment has exactly one API process. Bound parallel chunk IO,
// serialize writes to the same object, and exclude GC from in-flight IO. Never
// hold a SQLite write transaction across disk/network IO.
type AttachmentStorage struct {
	db        *store.Store
	logger    *slog.Logger
	root      *os.Root
	mu        sync.Mutex
	inUse     map[string]attachmentUse
	transfers chan struct{}
	chunkIdle time.Duration
	feed      *attachmentFeed
	tickets   map[string]chunkTicket
	ticketKey [48]byte
}

func NewAttachmentStorage(db *store.Store, logger *slog.Logger, directory string, protectedPaths ...string) (*AttachmentStorage, error) {
	if !filepath.IsAbs(directory) {
		return nil, errors.New("attachment storage must be an absolute directory")
	}
	if err := os.MkdirAll(directory, 0700); err != nil {
		return nil, err
	}
	info, err := os.Lstat(directory)
	if err != nil {
		return nil, err
	}
	if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		return nil, errors.New("attachment storage must be a private directory")
	}
	// GC owns this entire tree. Reject database overlap before changing any
	// transfer state or removing files, including aliases through parent links.
	resolved, err := filepath.EvalSymlinks(directory)
	if err != nil {
		return nil, err
	}
	for _, path := range append([]string{db.Path()}, protectedPaths...) {
		protected, err := filepath.EvalSymlinks(path)
		if err != nil {
			return nil, err
		}
		relative, err := filepath.Rel(resolved, protected)
		if err != nil {
			return nil, err
		}
		if relative != ".." && !strings.HasPrefix(relative, ".."+string(filepath.Separator)) {
			return nil, errors.New("attachment storage must not contain application databases or signing keys")
		}
	}
	if err = os.Chmod(directory, 0700); err != nil {
		return nil, err
	}
	root, err := os.OpenRoot(directory)
	if err != nil {
		return nil, err
	}
	f := &AttachmentStorage{
		db: db, logger: logger.With("module", "attachments"), root: root,
		inUse: make(map[string]attachmentUse), transfers: make(chan struct{}, 16),
		chunkIdle: 15 * time.Second, feed: newAttachmentFeed(), tickets: make(map[string]chunkTicket),
	}
	rand.Read(f.ticketKey[:])
	return f, nil
}

// Call after requests have drained and the attachment monitor has stopped.
func (f *AttachmentStorage) Close() error {
	return f.root.Close()
}

func (f *AttachmentStorage) Monitor(ctx context.Context) {
	cleanup := logging.FailureTracker{Logger: f.logger, Event: "attachments.cleanup"}
	reconcile := logging.FailureTracker{Logger: f.logger, Event: "attachments.reconcile"}
	// Runtime recovery has committed. Orphan removal can be retried safely.
	cleanup.Observe(ctx, f.reap(ctx))
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	gc := time.NewTicker(time.Minute)
	defer gc.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case now := <-gc.C:
			f.mu.Lock()
			for k, ticket := range f.tickets {
				if ticket.expires <= now.Unix() {
					delete(f.tickets, k)
				}
			}
			f.mu.Unlock()
			f.feed.pruneRooms(now)
			cleanup.Observe(ctx, f.reap(ctx))
		case <-ticker.C:
			checkCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
			reconcile.Observe(ctx, f.reconcile(checkCtx))
			cancel()
		}
	}
}

func (f *AttachmentStorage) reap(ctx context.Context) error {
	// Even if one transition fails, retry independent orphan removals.
	reconcileErr := f.reconcile(ctx)
	return errors.Join(reconcileErr, f.sweep(ctx))
}

func (f *AttachmentStorage) sweep(ctx context.Context) error {
	removed, err := f.db.ReapAttachments(ctx)
	if err != nil {
		return err
	}
	f.feed.notifyRooms(removed)
	ids, err := f.db.AttachmentIDs(ctx)
	if err != nil {
		return err
	}
	directory, err := f.root.Open(".")
	if err != nil {
		return err
	}
	defer directory.Close()
	entries, err := directory.ReadDir(-1)
	if err != nil {
		return err
	}
	var failures []error
	candidates := 0
	for _, entry := range entries {
		if ids[entry.Name()] {
			continue
		}
		if err := ctx.Err(); err != nil {
			return errors.Join(append(failures, err)...)
		}
		candidates++
		if err := f.discard(ctx, entry.Name()); err != nil {
			failures = append(failures, err)
		}
	}
	if len(removed) > 0 || candidates > 0 {
		f.logger.Info("Attachment cache swept", "event", "attachment.reclaimed", "expired_attachments", len(removed), "cleanup_candidates", candidates)
	}
	return errors.Join(failures...)
}

func (s *Server) attachmentChunk(w http.ResponseWriter, r *http.Request, m store.Member, entry, room, id string, index int64) {
	f := s.attachments
	// Independent recipients can download in parallel, with a fixed memory/IO
	// budget. A slow transfer must not monopolize the whole room's file service.
	select {
	case f.transfers <- struct{}{}:
		defer func() { <-f.transfers }()
	default:
		s.attachmentBusy(w)
		return
	}

	if !store.ValidAttachmentID(id) {
		s.attachmentError(w, r, store.ErrNotFound)
		return
	}
	access := readFile
	if r.Method == http.MethodPut {
		access = writeFile
	}
	held := f.acquire(id, access)
	if held {
		defer f.release(id, access)
	}
	a, err := s.store.Attachment(r.Context(), m, room, entry, id)
	if err != nil {
		s.attachmentError(w, r, err)
		return
	}
	if a.State.Terminal() {
		s.attachmentTerminal(w, a.State)
		return
	}
	if access == writeFile && a.Owner != store.AdmissionIdentity(m, entry) {
		s.attachmentError(w, r, store.ErrNotFound)
		return
	}
	if !held {
		s.attachmentBusy(w)
		return
	}

	length := a.ChunkSize(index)
	if length == 0 {
		s.attachmentError(w, r, store.ErrAttachmentInvalid)
		return
	}
	name := fmt.Sprintf("%s/ciphertext", a.ID)
	if r.Method == http.MethodGet {
		if !f.feed.online(store.AdmissionIdentity(m, entry)) {
			s.attachmentError(w, r, store.ErrNotFound)
			return
		}
		if a.State != store.AttachmentCompleted {
			httpresponse.Error(w, 409, "ATTACHMENT_PENDING", "附件尚未上传完成")
			return
		}
		file, err := f.root.Open(name)
		if err != nil {
			s.internalError(w, r, "attachment.open_download", err)
			return
		}
		defer file.Close()
		if err := checkCiphertextSize(file, a.Size); err != nil {
			s.internalError(w, r, "attachment.stat_download", err)
			return
		}
		first, last, status := attachmentChunkRange(r.Header.Get("Range"), length)
		var contentRange string
		switch status {
		case http.StatusRequestedRangeNotSatisfiable:
			w.Header().Set("Content-Range", fmt.Sprintf("bytes */%d", length))
			httpresponse.Error(w, status, "ATTACHMENT_INVALID", "附件块范围无效")
			return
		case http.StatusPartialContent:
			contentRange = fmt.Sprintf("bytes %d-%d/%d", first, last, length)
		}
		reader := io.NewSectionReader(file, index*store.AttachmentChunkBytes+first, last-first+1)
		s.writeAttachmentChunk(w, r, m, entry, a, reader, contentRange)
		return
	}
	if r.ContentLength != length || r.Header.Get("Content-Type") != "application/octet-stream" {
		s.attachmentError(w, r, store.ErrAttachmentInvalid)
		return
	}
	if index > a.Uploaded {
		s.attachmentError(w, r, store.ErrAttachmentConflict)
		return
	}
	checkUpload := func() error {
		current, err := s.store.Attachment(r.Context(), m, room, entry, id)
		if err != nil {
			return err
		}
		if current.State.Terminal() {
			return store.ErrAttachmentConflict
		}
		return nil
	}
	body := &attachmentUploadBody{
		ctx: r.Context(), idle: f.chunkIdle, check: checkUpload,
		Reader: http.MaxBytesReader(w, r.Body, length), controller: http.NewResponseController(w),
	}
	offset := index * store.AttachmentChunkBytes
	// A retry can only acknowledge exactly the same immutable ciphertext.
	if index < a.Uploaded {
		file, err := f.root.Open(name)
		if err != nil {
			s.internalError(w, r, "attachment.open_retry", err)
			return
		}
		defer file.Close()
		oldHash, newHash := sha512.New384(), sha512.New384()
		if _, err := io.CopyN(oldHash, io.NewSectionReader(file, offset, length), length); err != nil {
			s.internalError(w, r, "attachment.read_retry", err)
			return
		}
		if err := copyUpload(newHash, body, length); err != nil {
			s.attachmentError(w, r, err)
			return
		}
		if !bytes.Equal(oldHash.Sum(nil), newHash.Sum(nil)) {
			s.attachmentError(w, r, store.ErrAttachmentConflict)
			return
		}
		w.WriteHeader(http.StatusNoContent)
		return
	}
	flags := os.O_RDWR
	if offset == 0 {
		flags |= os.O_CREATE
	}
	file, err := f.root.OpenFile(name, flags, 0600)
	if err != nil {
		s.internalError(w, r, "attachment.open_upload", err)
		return
	}
	digest, err := writeUpload(file, body, offset, length)
	if err != nil {
		s.attachmentError(w, r, err)
		return
	}
	// Recheck after reading: leaving/logging out while a chunk arrives must fail.
	current, err := s.store.Attachment(r.Context(), m, a.RoomID, entry, a.ID)
	if err != nil {
		s.attachmentError(w, r, err)
		return
	}
	if current.State.Terminal() {
		s.attachmentTerminal(w, current.State)
		return
	}
	// A commit error can be ambiguous. Leave the synced tail intact. A retry
	// either compares committed bytes or replaces the uncommitted tail.
	changed, err := s.store.AdvanceAttachment(r.Context(), a, digest)
	if err != nil {
		s.attachmentError(w, r, err)
		return
	}
	// Local jobs already report byte progress. Notify other recipients only
	// when upload state changes, never once per network block and full catalog.
	if changed {
		f.feed.notify(a.RoomID)
	}
	w.WriteHeader(204)
}

var (
	errCiphertextSize = errors.New("ciphertext size disagrees with committed progress")
	errUploadTimeout  = errors.New("upload body read timed out")
)

func checkCiphertextSize(file *os.File, size int64) error {
	info, err := file.Stat()
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() || info.Size() != size {
		return errCiphertextSize
	}
	return nil
}

type uploadFile interface {
	io.WriteSeeker
	io.Closer
	Stat() (os.FileInfo, error)
	Truncate(int64) error
	Sync() error
}

// Only remove bytes beyond committed progress. Truncate would silently fill
// a missing prefix with zeros if the file were shorter than offset.
func trimUpload(file uploadFile, offset int64) error {
	info, err := file.Stat()
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() || info.Size() < offset {
		return errCiphertextSize
	}
	if info.Size() > offset {
		return file.Truncate(offset)
	}
	return nil
}

func copyUpload(dst io.Writer, src io.Reader, length int64) error {
	n, err := io.Copy(dst, src)
	if err != nil {
		return err
	}
	if n != length {
		return store.ErrAttachmentInvalid
	}
	return nil
}

func writeUpload(file uploadFile, body io.Reader, offset, length int64) (digest string, err error) {
	defer func() {
		if closeErr := file.Close(); closeErr != nil {
			digest = ""
			err = closeErr
		}
	}()
	if err := trimUpload(file, offset); err != nil {
		return "", err
	}
	if _, err := file.Seek(offset, io.SeekStart); err != nil {
		return "", err
	}
	hash := sha512.New384()
	if err = copyUpload(io.MultiWriter(file, hash), body, length); err == nil {
		err = file.Sync()
	}
	if err != nil {
		// Use this same open file. A failed rollback is a storage error even
		// when the original request ended with an invalid body.
		if rollbackErr := trimUpload(file, offset); rollbackErr != nil {
			return "", rollbackErr
		}
		return "", err
	}
	return hex.EncodeToString(hash.Sum(nil)), nil
}

// Offsets in a single byte range refer to this chunk, including a short final chunk.
func attachmentChunkRange(header string, size int64) (first, last int64, status int) {
	unit, spec, ok := strings.Cut(header, "=")
	if !ok || !strings.EqualFold(unit, "bytes") || strings.Contains(spec, ",") {
		return 0, size - 1, http.StatusOK
	}
	start, end, ok := strings.Cut(spec, "-")
	if !ok {
		return 0, 0, http.StatusRequestedRangeNotSatisfiable
	}
	if start == "" {
		suffix, err := strconv.ParseUint(end, 10, 63)
		if err != nil || suffix == 0 {
			return 0, 0, http.StatusRequestedRangeNotSatisfiable
		}
		return size - min(int64(suffix), size), size - 1, http.StatusPartialContent
	}
	offset, err := strconv.ParseUint(start, 10, 63)
	if err != nil || int64(offset) >= size {
		return 0, 0, http.StatusRequestedRangeNotSatisfiable
	}
	last = size - 1
	if end != "" {
		limit, err := strconv.ParseUint(end, 10, 63)
		if err != nil || limit < offset {
			return 0, 0, http.StatusRequestedRangeNotSatisfiable
		}
		last = min(int64(limit), last)
	}
	return int64(offset), last, http.StatusPartialContent
}

func (s *Server) writeAttachmentChunk(w http.ResponseWriter, r *http.Request, m store.Member, entry string, a store.Attachment, reader *io.SectionReader, contentRange string) {

	identity := store.AdmissionIdentity(m, entry)
	length := reader.Size()
	buffer := make([]byte, 64*1024)
	controller := http.NewResponseController(w)
	for remaining := length; remaining > 0; {
		block := buffer[:min(int64(len(buffer)), remaining)]
		if _, err := io.ReadFull(reader, block); err != nil {
			s.logFailure(r.Context(), "attachment.read_download", err)
			if remaining == length && r.Context().Err() == nil {
				http.Error(w, "INTERNAL", http.StatusInternalServerError)
			}
			return
		}
		// Check after disk I/O. Only bytes already handed to the transport can
		// outlive this decision, and the next write always starts a fresh check.
		allowed, err := s.store.AttachmentDownloadAllowed(r.Context(), m, a.RoomID, entry, a.ID)
		if err != nil || !allowed || !s.attachments.feed.online(identity) {
			if err != nil && remaining != length {
				s.logFailure(r.Context(), "attachment.check_download", err)
			}
			if remaining == length && r.Context().Err() == nil {
				if err == nil {
					err = store.ErrNotFound
				}
				s.attachmentError(w, r, err)
			}
			return
		}
		if remaining == length {
			w.Header().Set("Accept-Ranges", "bytes")
			w.Header().Set("Content-Type", "application/octet-stream")
			w.Header().Set("Content-Length", strconv.FormatInt(length, 10))
			w.Header().Set("X-Content-Type-Options", "nosniff")
			if contentRange != "" {
				w.Header().Set("Content-Range", contentRange)
				w.WriteHeader(http.StatusPartialContent)
			}
		}
		_ = controller.SetWriteDeadline(time.Now().Add(s.attachments.chunkIdle))
		n, err := w.Write(block)
		if err != nil || n != len(block) {
			return
		}
		remaining -= int64(n)
	}
}

// Refresh an idle deadline as bytes arrive rather than timing out a slow but
// progressing 1 MiB request against the ordinary API's total read deadline.
type attachmentUploadBody struct {
	ctx   context.Context
	idle  time.Duration
	check func() error
	io.Reader
	controller *http.ResponseController
}

func (b *attachmentUploadBody) Read(p []byte) (int, error) {
	deadline := time.Now().Add(b.idle)
	_ = b.controller.SetReadDeadline(deadline)
	// The ordinary response deadline also starts before the body is read.
	// Leave five seconds for the receipt even when the read deadline fires.
	_ = b.controller.SetWriteDeadline(deadline.Add(5 * time.Second))
	if err := b.ctx.Err(); err != nil {
		return 0, err
	}
	n, err := b.Reader.Read(p[:min(len(p), 64<<10)])
	// interruptIO also expires a blocked read on cancellation. net/http
	// cancels the context on a genuine idle timeout too, but only at expiry.
	if b.ctx.Err() != nil && time.Now().Before(deadline) {
		return 0, b.ctx.Err()
	}
	if err != nil && err != io.EOF {
		if os.IsTimeout(err) || errors.Is(err, context.DeadlineExceeded) {
			return 0, errUploadTimeout
		}
		return 0, store.ErrAttachmentInvalid
	}
	if n > 0 {
		if check := b.check(); check != nil {
			return 0, check
		}
	}
	return n, err
}

func (s *Server) attachmentError(w http.ResponseWriter, r *http.Request, err error) {
	switch {
	case errors.Is(err, errUploadTimeout):
		http.Error(w, "UPLOAD_TIMEOUT", http.StatusRequestTimeout)
	case r.Context().Err() != nil:
		return
	case errors.Is(err, store.ErrMaintenance):
		http.Error(w, "MAINTENANCE", http.StatusServiceUnavailable)
	case errors.Is(err, store.ErrNotFound), errors.Is(err, store.ErrAdmissionChanged):
		httpresponse.Error(w, 404, "ATTACHMENT_UNAVAILABLE", "附件已失效或不属于本次入房")
	case errors.Is(err, store.ErrAttachmentInvalid):
		httpresponse.Error(w, 400, "ATTACHMENT_INVALID", "附件信息或分块无效")
	case errors.Is(err, store.ErrAttachmentQuota):
		httpresponse.Error(w, 413, "ATTACHMENT_QUOTA", "附件大小或存储配额已达上限")
	case errors.Is(err, store.ErrAttachmentConflict):
		httpresponse.Error(w, 409, "ATTACHMENT_CONFLICT", "附件上传状态已改变")
	default:
		s.internalError(w, r, "attachment.chunk", err)
	}
}

func (s *Server) attachmentBusy(w http.ResponseWriter) {
	w.Header().Set("Retry-After", "1")
	httpresponse.Error(w, 429, "ATTACHMENT_BUSY", "附件传输繁忙，请稍后重试")
}
