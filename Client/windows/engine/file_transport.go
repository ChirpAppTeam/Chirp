//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"sync"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type fileRequest struct {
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
type ticket struct {
	Transfer string `cbor:"transfer_id"`
	Token    string `cbor:"token"`
	Expires  int64  `cbor:"expires_at"`
}

func (t ticket) valid() bool {
	return key(t.Transfer) != nil && un64(t.Token, 48) != nil && t.Expires > 0 && t.Expires <= 253402300799
}

type fileReport struct {
	// The reserve response already contains a single-use grant for the
	// first PUT. It is strictly local and never carried into a resumed job.
	firstPut *ticket
	File     store.Attachment `cbor:"file"`
	Digests  []string         `cbor:"chunk_sha384"`
}
type fileCatalog struct {
	Revision uint64             `cbor:"revision"`
	Files    []store.Attachment `cbor:"files"`
}

func (f *library) request(ctx context.Context, op string, q fileRequest, out any) error {
	q.Room = f.r.room
	q.Entry = f.r.entry
	return f.r.l.t.post(ctx, "/files/"+op, q, out)
}
func (f *library) report(ctx context.Context, item *transfer) (fileReport, error) {
	var v fileReport
	f.mu.Lock()
	read := f.beginReadLocked(item.d.ID)
	f.mu.Unlock()
	if e := f.request(ctx, "state", fileRequest{ID: item.d.ID}, &v); e != nil {
		f.mu.Lock()
		f.hideDeniedLocked(read, e)
		f.mu.Unlock()
		return v, e
	}
	if v.Digests == nil || int64(len(v.Digests)) != v.File.Uploaded {
		return v, fileInvalid
	}
	for _, h := range v.Digests {
		if !store.ValidCiphertextDigest(h) {
			return v, fileInvalid
		}
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.epoch != read.epoch || f.items[read.id] != item || item.discarded || f.clearing || item.hidden && read.sequence < item.lastRead {
		return v, noFile
	}
	next, err := item.nextState(v.File, true)
	if err != nil {
		return v, err
	}
	if v.File.Revision < item.state.Revision {
		// Digests belong to this exact uploaded prefix. A fresh read is
		// required if another request already observed more chunks.
		if next.Uploaded != v.File.Uploaded || next.State.Terminal() {
			return v, fileConflict
		}
	} else if read.sequence >= item.lastRead || v.File.Revision > item.state.Revision {
		f.applyFileLocked(item, next, read.sequence)
	}
	return v, nil
}
func (f *library) modify(ctx context.Context, item *transfer, op string) error {
	q := fileRequest{ID: item.d.ID}
	if op == "received" {
		q.Digest = hx(item.d.Digest)
	}
	var a store.Attachment
	if e := f.request(ctx, op, q, &a); e != nil {
		return e
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	switch op {
	case "complete", "received":
		if a.State != store.AttachmentCompleted && a.State != store.AttachmentDelivered {
			return fileConflict
		}
	case "cancel":
		if !a.State.Terminal() && a.State != store.AttachmentCompleted {
			return fileConflict
		}
	case "pause":
		if a.State != store.AttachmentPaused && !a.State.Terminal() && a.State != store.AttachmentCompleted {
			return fileConflict
		}
	default:
		return fileInvalid
	}
	next, err := item.nextState(a, false)
	if err != nil {
		return err
	}
	f.applyFileLocked(item, next, 0)
	f.refresh()
	return nil
}

func (f *library) chunk(ctx context.Context, a store.Attachment, index, offset int64, buf []byte, put bool, initial *ticket) (err error) {
	op := logOp{"network", "downloadChunk"}
	if put {
		op.name = "uploadChunk"
	}
	finish := f.r.l.t.log.measure(op)
	defer func() { finish(err) }()
	total := a.ChunkSize(index)
	n := int64(len(buf))
	if n <= 0 || offset < 0 || n > total-offset || put && (offset != 0 || n != total) {
		return fileInvalid
	}
	q := fileRequest{ID: a.ID, Index: index, Method: "PUT"}
	var body io.Reader
	if put {
		body = bytes.NewReader(buf)
	} else {
		q.Method = "GET"
		q.Range = fmt.Sprintf("bytes=%d-%d", offset, offset+n-1)
	}
	var t ticket
	if initial != nil {
		if !put || index != 0 {
			return fileInvalid
		}
		t = *initial
	} else if e := f.request(ctx, "ticket", q, &t); e != nil {
		return e
	}
	if !t.valid() || t.Transfer != a.TransferID || t.Expires != a.ExpiresAt {
		return fileConflict
	}
	if t.Expires <= time.Now().Unix() {
		return fileExpired
	}
	// No redirect, cookie jar or URL from the response. One ticket, one attempt.
	transport := f.r.l.t
	endpoint := fmt.Sprintf("%s/v6/transfers/%s/chunks/%d", transport.site.Origin, t.Transfer, index)
	req, e := http.NewRequestWithContext(ctx, q.Method, endpoint, body)
	if e != nil {
		return fileInvalid
	}
	req.Header.Set("Authorization", "Bearer "+t.Token)
	req.Header.Set("Cache-Control", "no-store")
	if put {
		req.Header.Set("Content-Type", "application/octet-stream")
	} else {
		req.Header.Set("Range", q.Range)
	}
	res, e := transport.outer.Do(req)
	if e != nil {
		return offline
	}
	defer res.Body.Close()
	switch res.StatusCode {
	case 408, 429:
		return &serviceError{status: res.StatusCode, code: fileBusy}
	case 404, 403:
		return noFile
	case 409:
		return fileConflict
	case 410:
		return fileExpired
	case 413:
		return fileQuota
	default:
		if res.StatusCode >= 500 && res.StatusCode < 600 {
			return &serviceError{status: res.StatusCode, code: fileBusy}
		}
	}
	if put {
		if res.StatusCode != 204 {
			return fileInvalid
		}
		return nil
	}
	if res.StatusCode != 206 || res.Header.Get("Content-Type") != "application/octet-stream" ||
		res.Header.Get("Content-Range") != fmt.Sprintf("bytes %d-%d/%d", offset, offset+n-1, total) ||
		res.ContentLength != n || res.Header.Get("Content-Encoding") != "" {
		return fileInvalid
	}
	if _, e = io.ReadFull(res.Body, buf); e != nil {
		return offline
	}
	if count, e := res.Body.Read(make([]byte, 1)); count != 0 || e != io.EOF {
		return fileInvalid
	}
	return nil
}

const fastFileRate = 8 << 20
const reducedFileRate = 512 << 10

func (f *library) speed() int64 {
	r := f.r
	r.gate.Lock()
	ready := r.allowed() && !r.interrupted
	r.gate.Unlock()
	if !ready {
		return 0
	}
	speed := int64(fastFileRate)
	if media, ok := r.media.(*rtc); ok {
		if !media.available() {
			return 0
		}
		media.mu.Lock()
		defer media.mu.Unlock()
		for _, s := range media.slots {
			if s.track == nil || s.publication == nil || s.publication.IsMuted() {
				continue
			}
			if s.quality == "LOST" {
				return 0
			}
			if s.quality == "POOR" || freshReception(s.measured, ticks()) && s.jitter != nil && *s.jitter >= 40 {
				speed = reducedFileRate
			}
		}
	}
	return speed
}

type bucket struct {
	mu   sync.Mutex
	next int64
}

func waitFor(ctx context.Context, d time.Duration) error {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}
func (f *library) pace(ctx context.Context, item *transfer, n int) error {
	direction := &f.down
	if item.own {
		direction = &f.up
	}
	for {
		speed := f.speed()
		f.mu.Lock()
		if item.state.State.Terminal() || item.state.ExpiresAt <= time.Now().Unix() {
			f.mu.Unlock()
			return fileExpired
		}
		if item.rate != speed {
			item.rate = speed
			f.emitLocked(item)
		}
		f.mu.Unlock()
		if speed == 0 {
			if e := waitFor(ctx, 300*time.Millisecond); e != nil {
				return e
			}
			continue
		}
		direction.mu.Lock()
		now := ticks()
		delay := direction.next - now
		if delay <= 0 {
			direction.next = now + (int64(n)*1000+speed-1)/speed
		}
		direction.mu.Unlock()
		if delay <= 0 {
			return ctx.Err()
		}
		if e := waitFor(ctx, time.Duration(delay)*time.Millisecond); e != nil {
			return e
		}
	}
}

// A retry obtains a fresh capability, consumes bandwidth again and, for an
// uncertain PUT, checks the committed prefix before sending any more bytes.
func (f *library) sendPart(ctx context.Context, item *transfer, a store.Attachment, index, offset int64, buf []byte, initial *ticket) error {
	if a.ExpiresAt <= time.Now().Unix() {
		return fileExpired
	}
	ctx, endTransfer := context.WithDeadline(ctx, time.Unix(a.ExpiresAt, 0))
	defer endTransfer()
	if e := f.pace(ctx, item, len(buf)); e != nil {
		return e
	}
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	var e error
	for i := 0; i < 4; i++ {
		if i > 0 {
			delay := time.Duration(250<<i) * time.Millisecond
			if status(e, 429) {
				delay = max(delay, time.Second)
			}
			if e = waitFor(ctx, delay); e != nil {
				return e
			}
			if e = f.pace(ctx, item, len(buf)); e != nil {
				return e
			}
			if item.own {
				var rep fileReport
				rep, e = f.report(ctx, item)
				if e != nil {
					if transient(e) {
						continue
					}
					return e
				}
				if rep.File.Uploaded > index {
					if rep.Digests[index] != hx(digest(buf)) {
						return fileConflict
					}
					return nil
				}
				if rep.File.Uploaded != index || rep.File.State.Terminal() {
					return fileConflict
				}
			}
		}
		e = f.chunk(ctx, a, index, offset, buf, item.own, initial)
		initial = nil
		if !transient(e) && !errors.Is(e, fileConflict) {
			return e
		}
	}
	return e
}
