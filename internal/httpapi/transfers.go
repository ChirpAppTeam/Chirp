package httpapi

import (
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha512"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type transferRequest struct {
	Room   string `cbor:"room"`
	Entry  string `cbor:"entry_id"`
	ID     string `cbor:"id,omitempty"`
	Round  string `cbor:"round,omitempty"`
	Size   int64  `cbor:"size,omitempty"`
	Digest string `cbor:"sha384,omitempty"`
	Method string `cbor:"method,omitempty"`
	Index  int64  `cbor:"index,omitempty"`
	Range  string `cbor:"range,omitempty"`
}

type chunkTicket struct {
	transfer, room, entry, id, method, byteRange string
	member                                       store.Member
	index, expires                               int64
}

func (s *Server) transfer(ctx context.Context, m store.Member, op string, wire []byte) (any, error) {
	var q transferRequest
	if err := httprequest.Decode(wire, &q); err != nil {
		return nil, err
	}
	f := s.attachments
	if op == "catalog" {
		if !store.ValidRoomID(q.Room) || !store.ValidEntryID(q.Entry) || (q.ID != "" && !store.ValidAttachmentID(q.ID)) {
			return nil, store.ErrAttachmentInvalid
		}
		rev := f.feed.currentRevision(q.Room)
		files, err := s.store.AttachmentCatalog(ctx, m, q.Room, q.Entry, q.ID)
		if err != nil {
			return nil, err
		}
		return map[string]any{"revision": rev, "files": files}, nil
	}
	if !store.ValidAttachmentID(q.ID) {
		return nil, store.ErrAttachmentInvalid
	}
	if op == "reserve" {
		if !f.acquire(q.ID, createFile) {
			return nil, store.ErrConflict
		}
		defer f.release(q.ID, createFile)
		f.feed.mu.Lock()
		a, err := s.groups.ReserveAttachment(ctx, m, q.Room, q.Entry, q.Round, q.ID, q.Size, q.Digest, f.feed.onlineLocked)
		f.feed.mu.Unlock()
		if err != nil {
			return nil, err
		}
		if !a.State.Terminal() {
			if err = f.root.Mkdir(a.ID, 0700); err != nil && !errors.Is(err, os.ErrExist) {
				return nil, err
			}
		}
		f.feed.notify(q.Room)
		if a.State.Terminal() {
			return nil, store.ErrAttachmentConflict
		}
		return f.grant(m, q.Entry, a, "PUT", a.Uploaded, "")
	}
	a, err := s.store.Attachment(ctx, m, q.Room, q.Entry, q.ID)
	if err != nil {
		return nil, err
	}
	owner := a.Owner == store.AdmissionIdentity(m, q.Entry)
	switch op {
	case "ticket":
		if (q.Method == "PUT" && (!owner || a.CompletedAt != 0 || q.Index > a.Uploaded)) || (q.Method == "GET" && a.State != store.AttachmentCompleted) || a.State.Terminal() {
			return nil, store.ErrDenied
		}
		return f.grant(m, q.Entry, a, q.Method, q.Index, q.Range)
	case "state":
		list, err := s.store.AttachmentCatalog(ctx, m, q.Room, q.Entry, q.ID)
		if err != nil {
			return nil, err
		}
		report := list[0]
		digests, err := s.store.AttachmentDigests(ctx, report)
		if err != nil {
			return nil, err
		}
		if err = s.store.CheckAttachmentReport(ctx, m, q.Entry, report); err != nil {
			return nil, err
		}
		return map[string]any{"file": report, "chunk_sha384": digests}, nil
	case "received":
		a, _, err = s.store.ReceiveAttachment(ctx, m, q.Room, q.Entry, q.ID, q.Digest)
	case "complete", "pause", "cancel":
		if !owner {
			return nil, store.ErrDenied
		}
		state := store.AttachmentCancelled
		if op == "complete" {
			state = store.AttachmentCompleted
			if !f.acquire(a.ID, writeFile) {
				return nil, store.ErrConflict
			}
			defer f.release(a.ID, writeFile)
			if a.CompletedAt == 0 {
				if a.Uploaded != a.ChunkCount() {
					return nil, store.ErrAttachmentConflict
				}
				if err := f.verify(ctx, a); err != nil {
					return nil, err
				}
			}
		} else if op == "pause" {
			state = store.AttachmentPaused
		}
		a, err = s.store.SetAttachmentState(ctx, m, q.Room, q.Entry, q.ID, state)
	default:
		return nil, store.ErrNotFound
	}
	if err != nil {
		return nil, err
	}
	err = f.applyDeliveryChanges(ctx, []store.Attachment{a})
	return a, err
}

func (f *AttachmentStorage) grant(m store.Member, entry string, a store.Attachment, method string, index int64, byteRange string) (any, error) {
	size := a.ChunkSize(index)
	if size == 0 || len(byteRange) > 64 || method != "GET" && method != "PUT" || method == "PUT" && byteRange != "" {
		return nil, store.ErrAttachmentInvalid
	}
	if byteRange != "" {
		if _, _, code := attachmentChunkRange(byteRange, size); code != 206 {
			return nil, store.ErrAttachmentInvalid
		}
	}
	var nonce [32]byte
	rand.Read(nonce[:])
	data, err := httprequest.Encode([]any{nonce[:], a.TransferID, m.LoginID, entry, method, index, byteRange, a.ExpiresAt})
	if err != nil {
		return nil, err
	}
	mac := hmac.New(sha512.New384, f.ticketKey[:])
	mac.Write(data)
	token := base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
	f.mu.Lock()
	defer f.mu.Unlock()
	t := chunkTicket{a.TransferID, a.RoomID, entry, a.ID, method, byteRange, m, index, a.ExpiresAt}
	for k, v := range f.tickets {
		if v.expires <= time.Now().Unix() || v.transfer == t.transfer && v.entry == entry && v.index == index && v.method == method {
			delete(f.tickets, k)
		}
	}
	if len(f.tickets) >= 4096 {
		return nil, store.ErrAttachmentQuota
	}
	f.tickets[token] = t
	return map[string]any{"transfer_id": a.TransferID, "token": token, "expires_at": a.ExpiresAt}, nil
}

// Only opaque random capabilities cross this boundary. Never copy public
// headers into an inner request or use them to select a room or an entry.
func (s *Server) Chunk(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	path := strings.Split(strings.TrimPrefix(r.URL.Path, "/v6/transfers/"), "/")
	if len(path) != 3 || len(path[0]) != 64 || path[1] != "chunks" || r.URL.RawPath != "" || r.URL.RawQuery != "" || r.URL.ForceQuery {
		http.NotFound(w, r)
		return
	}
	b, err := hex.DecodeString(path[0])
	if err != nil || hex.EncodeToString(b) != path[0] {
		http.NotFound(w, r)
		return
	}
	index, err := strconv.ParseInt(path[2], 10, 64)
	if err != nil || index < 0 || strconv.FormatInt(index, 10) != path[2] || r.Method != "GET" && r.Method != "PUT" {
		http.NotFound(w, r)
		return
	}
	token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	if !ok || len(token) != 64 || len(r.Header.Values("Authorization")) != 1 || len(r.Header.Values("Range")) > 1 || r.Header.Get("If-Range") != "" {
		http.NotFound(w, r)
		return
	}
	f := s.attachments
	f.mu.Lock()
	t, ok := f.tickets[token]
	ok = ok && t.transfer == path[0] && t.index == index && t.method == r.Method && t.byteRange == r.Header.Get("Range") && t.expires > time.Now().Unix()
	if ok {
		delete(f.tickets, token)
	}
	f.mu.Unlock()
	if !ok {
		http.NotFound(w, r)
		return
	}
	ctx, cancel, err := s.store.WatchSession(r.Context(), t.member, t.room, t.entry)
	if err != nil {
		s.attachmentError(w, r, err)
		return
	}
	defer cancel()
	// A PUT body timeout also cancels net/http's request context. Keep the
	// response writable for its small timeout receipt.
	defer interruptIO(ctx, w, r.Method == http.MethodGet)()
	s.attachmentChunk(w, r.WithContext(ctx), t.member, t.entry, t.room, t.id, index)
}

func (t *Tunnel) fileEvents(w http.ResponseWriter, r *http.Request, login string, session context.Context, wire []byte) {
	s := t.server
	var q roomAccess
	if httprequest.Decode(wire, &q) != nil || !store.ValidRoomID(q.Room) || !store.ValidEntryID(q.Entry) || q.Password != "" {
		w.WriteHeader(400)
		return
	}
	if session == nil || session.Err() != nil || !time.Now().Before(s.keys.Certificate.Leaf.NotAfter) || s.store.CurrentGeneration(r.Context(), s.keys.Instance.Generation) != nil {
		w.WriteHeader(403)
		return
	}
	m, err := s.store.Current(r.Context(), login)
	if err != nil {
		w.WriteHeader(403)
		return
	}
	ctx, cancel, err := s.store.WatchSession(r.Context(), m, q.Room, q.Entry)
	if err != nil {
		w.WriteHeader(403)
		return
	}
	defer cancel()
	defer interruptStream(ctx, w)()
	unwatch := s.attachments.feed.watchRoom(q.Room)
	defer unwatch()
	if !startEvents(w) {
		return
	}
	ticker := time.NewTicker(store.RecheckInterval)
	defer ticker.Stop()
	for {
		if !time.Now().Before(s.keys.Certificate.Leaf.NotAfter) || s.store.CurrentGeneration(ctx, s.keys.Instance.Generation) != nil {
			return
		}
		if _, err := s.store.StreamAdmission(ctx, m, q.Room, q.Entry); err != nil {
			return
		}
		rev, changed := s.attachments.feed.snapshot(q.Room)
		if !writeEvent(w, map[string]any{"revision": rev}) {
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-changed:
		case <-ticker.C:
		}
	}
}
