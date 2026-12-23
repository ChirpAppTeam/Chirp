package httpapi

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha512"
	"database/sql"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"testing/iotest"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type uploadFixture struct {
	t           *testing.T
	s           *Server
	owner, peer *waitingClient
	q           transferRequest
	file        string
	data        []byte
	raw         *sql.DB
	log         bytes.Buffer
}

func newUpload(t *testing.T, size int64) *uploadFixture {
	t.Helper()
	u := &uploadFixture{t: t, data: bytes.Repeat([]byte{0x9e}, int(size))}
	u.owner, u.peer = waitingClients(t, time.Minute, time.Minute)
	u.s = u.owner.tunnel.server
	u.s.logger = slog.New(slog.NewJSONHandler(&u.log, nil))
	db := u.s.store
	raw, err := sql.Open("sqlite", db.Path())
	waitOK(t, err)
	t.Cleanup(func() { raw.Close() })
	u.raw = raw
	dir := t.TempDir()
	u.s.attachments, err = NewAttachmentStorage(db, u.s.logger, dir)
	waitOK(t, err)
	t.Cleanup(func() { waitOK(t, u.s.Close()) })
	ctx := t.Context()
	const room = store.DefaultRoomID
	end := time.Now().Add(time.Minute)
	for _, p := range []*waitingClient{u.owner, u.peer} {
		p.entry, err = db.Reserve(ctx, p.m, room, 0)
		waitOK(t, err)
		places, err := db.Places(ctx, room)
		waitOK(t, err)
		waitOK(t, db.AdmitRound(ctx, room, places, end))
	}
	id := strings.Repeat("e", 32)
	u.q = transferRequest{Room: room, Entry: u.owner.entry, ID: id}
	u.file = filepath.Join(dir, id, "ciphertext")
	waitOK(t, u.s.attachments.root.Mkdir(id, 0700))
	recipient := store.AdmissionIdentity(u.peer.m, u.peer.entry)
	disconnect, err := u.s.attachments.connect(ctx, recipient)
	waitOK(t, err)
	t.Cleanup(disconnect)
	_, err = db.CreateAttachment(ctx, u.owner.m, room, u.owner.entry, id, size, fmt.Sprintf("%x", sha512.Sum384(u.data)),
		map[string]store.AttachmentRecipient{recipient: {Device: u.peer.m.Device, Online: true}}, end)
	waitOK(t, err)
	return u
}

func (u *uploadFixture) put(index int64, body io.Reader, want int) {
	u.t.Helper()
	start := index * store.AttachmentChunkBytes
	chunk := u.data[start:min(start+store.AttachmentChunkBytes, int64(len(u.data)))]
	if body == nil {
		body = bytes.NewReader(chunk)
	}
	r := httptest.NewRequestWithContext(u.t.Context(), http.MethodPut, "/", body)
	r.ContentLength = int64(len(chunk))
	r.Header.Set("Content-Type", "application/octet-stream")
	w := httptest.NewRecorder()
	u.s.attachmentChunk(w, r, u.owner.m, u.owner.entry, u.q.Room, u.q.ID, index)
	if w.Code != want {
		u.t.Fatalf("PUT %d: got %d (%s), want %d", index, w.Code, w.Body.String(), want)
	}
}

func (u *uploadFixture) progress(want int64) {
	u.t.Helper()
	var chunks, digests int64
	waitOK(u.t, u.raw.QueryRow("SELECT uploaded_chunks,(SELECT count(*) FROM attachment_chunks) FROM room_attachments").Scan(&chunks, &digests))
	if chunks != want || digests != want {
		u.t.Fatalf("uploaded %d chunks and %d digests, want %d", chunks, digests, want)
	}
}

func (u *uploadFixture) checkFile(data []byte) {
	u.t.Helper()
	got, err := os.ReadFile(u.file)
	waitOK(u.t, err)
	if !bytes.Equal(got, data) {
		u.t.Fatalf("ciphertext differs, got %d bytes, want %d", len(got), len(data))
	}
}

func TestDeletedAccountRetiresTicketsAndDiscardsUploadAfterLastReader(t *testing.T) {
	u := newUpload(t, 64)
	u.put(0, nil, 204)
	u.owner.post("/files/complete", u.q, 200)
	f := u.s.attachments
	previous := u.owner.m
	previous.LoginID = "previous"
	f.tickets["previous"] = chunkTicket{member: previous, transfer: "other"}
	f.tickets["unrelated"] = chunkTicket{member: u.peer.m, transfer: "other"}
	rev := f.feed.currentRevision(u.q.Room)
	if !f.acquire(u.q.ID, readFile) {
		t.Fatal("could not start reader")
	}
	// Mirror the committed database change while a recipient holds the file.
	var transfer string
	waitOK(t, u.raw.QueryRow("DELETE FROM room_attachments WHERE id=? RETURNING transfer_id", u.q.ID).Scan(&transfer))
	f.tickets["download"] = chunkTicket{member: u.peer.m, transfer: transfer}
	waitOK(t, f.removeAccount(t.Context(), &store.AccountDeletion{
		MemberID:  u.owner.m.ID,
		Transfers: []store.Attachment{{ID: u.q.ID, RoomID: u.q.Room, TransferID: transfer, State: store.AttachmentCancelled}},
	}))
	if _, ok := f.tickets["unrelated"]; !ok || len(f.tickets) != 1 || f.feed.currentRevision(u.q.Room) <= rev {
		t.Fatal("wrong account, transfer or room notification")
	}
	u.checkFile(u.data)
	f.release(u.q.ID, readFile)
	if _, err := os.Stat(u.file); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("deleted account's ciphertext survived last reader", err)
	}
}

type onFirstRead struct {
	io.Reader
	before func()
}

func (r *onFirstRead) Read(p []byte) (int, error) {
	if r.before != nil {
		r.before()
		r.before = nil
	}
	return r.Reader.Read(p)
}

func TestUploadNeverExtendsAMissingPrefix(t *testing.T) {
	const chunk = store.AttachmentChunkBytes
	u := newUpload(t, chunk+64)
	u.put(0, nil, 204)
	waitOK(t, os.Truncate(u.file, 64))
	for range 2 {
		u.put(1, nil, 500)
		u.progress(1)
		u.checkFile(u.data[:64])
	}
	u.put(0, nil, 500)
	waitOK(t, os.Remove(u.file))
	u.put(1, nil, 500)
	u.put(0, nil, 500)
	if _, err := os.Stat(u.file); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("resume recreated a missing file", err)
	}
	u.progress(1)
	if !strings.Contains(u.log.String(), "ciphertext_size") || strings.Contains(u.log.String(), u.q.ID) {
		t.Fatal("missing diagnostic or leaked file name", u.log.String())
	}
	// A repaired file can contain a synced but uncommitted tail.
	waitOK(t, os.WriteFile(u.file, append(bytes.Clone(u.data[:chunk]), make([]byte, 500)...), 0600))
	u.put(1, bytes.NewReader(u.data[:16]), 400)
	u.checkFile(u.data[:chunk])
	u.put(1, nil, 204)
	u.put(1, nil, 204)
	u.put(1, bytes.NewReader(make([]byte, 64)), 409)
	u.progress(2)
	u.checkFile(u.data)
}

func TestUploadFailureClassification(t *testing.T) {
	t.Run("short body and idle timeout", func(t *testing.T) {
		u := newUpload(t, 64)
		u.put(0, bytes.NewReader(u.data[:16]), 400)
		u.put(0, iotest.ErrReader(io.ErrUnexpectedEOF), 400)
		u.put(0, iotest.ErrReader(os.ErrDeadlineExceeded), 408)
		u.progress(0)
		u.put(0, nil, 204)
		u.put(0, iotest.ErrReader(os.ErrDeadlineExceeded), 408)
		u.put(0, bytes.NewReader(u.data[:16]), 400)
		u.progress(1)
	})
	t.Run("database unavailable while reading", func(t *testing.T) {
		u := newUpload(t, 64)
		u.put(0, &onFirstRead{bytes.NewReader(u.data), func() { waitOK(t, u.s.store.Close()) }}, 500)
		u.progress(0)
	})
	t.Run("write transaction fails after sync", func(t *testing.T) {
		u := newUpload(t, 64)
		_, err := u.raw.Exec("CREATE TRIGGER fail_commit BEFORE INSERT ON attachment_chunks BEGIN SELECT RAISE(ABORT, 'test failure'); END")
		waitOK(t, err)
		rev := u.s.attachments.feed.currentRevision(u.q.Room)
		u.put(0, nil, 500)
		u.progress(0)
		u.checkFile(u.data)
		if u.s.attachments.feed.currentRevision(u.q.Room) != rev {
			t.Fatal("failed commit published an event")
		}
		_, err = u.raw.Exec("DROP TRIGGER fail_commit")
		waitOK(t, err)
		u.put(0, nil, 204)
		u.progress(1)
		u.checkFile(u.data)
	})
	t.Run("cancelled request", func(t *testing.T) {
		u := newUpload(t, 64)
		// Cancelling can race successful delivery or wake a blocked socket
		// with an early deadline. Neither case should send a timeout receipt.
		for _, data := range []io.Reader{bytes.NewReader(u.data), iotest.ErrReader(os.ErrDeadlineExceeded)} {
			ctx, cancel := context.WithCancel(t.Context())
			r := httptest.NewRequestWithContext(ctx, "PUT", "/", &onFirstRead{data, cancel})
			r.ContentLength = 64
			r.Header.Set("Content-Type", "application/octet-stream")
			w := httptest.NewRecorder()
			u.s.attachmentChunk(w, r, u.owner.m, u.owner.entry, u.q.Room, u.q.ID, 0)
			cancel()
			if w.Body.Len() != 0 || w.Code != 200 || u.log.Len() != 0 {
				t.Fatal("cancelled request generated a response or failure log")
			}
			u.progress(0)
		}
	})
}

func TestUploadCompleteAndDownloadDistinguishStorageFailure(t *testing.T) {
	u := newUpload(t, 64)
	u.owner.post("/files/complete", u.q, 409)
	u.put(0, nil, 204)
	waitOK(t, os.Remove(u.file))
	wire := u.owner.post("/files/complete", u.q, 500)
	var code string
	waitOK(t, httprequest.Decode(wire, &code))
	if code != "INTERNAL" {
		t.Fatal(code)
	}
	waitOK(t, os.WriteFile(u.file, make([]byte, 64), 0600))
	u.owner.post("/files/complete", u.q, 409)
	waitOK(t, os.WriteFile(u.file, u.data, 0600))
	u.owner.post("/files/complete", u.q, 200)
	get := func(want int) {
		t.Helper()
		r := httptest.NewRequestWithContext(t.Context(), "GET", "/", nil)
		w := httptest.NewRecorder()
		u.s.attachmentChunk(w, r, u.peer.m, u.peer.entry, u.q.Room, u.q.ID, 0)
		if w.Code != want || want == 200 && !bytes.Equal(w.Body.Bytes(), u.data) {
			t.Fatal("GET", w.Code)
		}
	}
	waitOK(t, os.Remove(u.file))
	get(500)
	waitOK(t, os.WriteFile(u.file, u.data[:20], 0600))
	get(500)
	waitOK(t, os.WriteFile(u.file, u.data, 0600))
	get(200)
}

func TestUploadNotifiesOnlyCommittedStateChanges(t *testing.T) {
	for _, pause := range []string{"explicit pause", "idle timeout"} {
		t.Run(pause, func(t *testing.T) {
			u := newUpload(t, 2*store.AttachmentChunkBytes+64)
			rev := func() uint64 { return u.s.attachments.feed.currentRevision(u.q.Room) }
			initial := rev()
			u.put(0, nil, 204)
			u.put(1, nil, 204)
			if rev() != initial+1 {
				t.Fatal("ordinary progress should publish only the first chunk")
			}
			u.put(2, &onFirstRead{bytes.NewReader(u.data[2*store.AttachmentChunkBytes:]), func() {
				if pause == "explicit pause" {
					u.owner.post("/files/pause", u.q, 200)
				} else {
					_, err := u.raw.Exec("UPDATE room_attachments SET updated_at=unixepoch()-31")
					waitOK(t, err)
					waitOK(t, u.s.attachments.reconcile(t.Context()))
				}
				if rev() != initial+2 {
					t.Fatal("missing pause")
				}
			}}, 204)
			a, err := u.s.store.Attachment(t.Context(), u.owner.m, u.q.Room, u.q.Entry, u.q.ID)
			waitOK(t, err)
			if rev() != initial+3 || a.State != store.AttachmentUploading {
				t.Fatalf("resume notification: %d -> %d, %s", initial, rev(), a.State)
			}
			u.progress(3)
		})
	}
}

func TestUploadIdleTimeoutReturnsRetryableStatus(t *testing.T) {
	u := newUpload(t, 64)
	u.s.attachments.chunkIdle = 75 * time.Millisecond
	ticket := u.q
	ticket.Method = "PUT"
	var grant struct {
		Transfer string `cbor:"transfer_id"`
		Token    string `cbor:"token"`
		Expires  int64  `cbor:"expires_at"`
	}
	waitOK(t, httprequest.Decode(u.owner.post("/files/ticket", ticket, 200), &grant))
	server := httptest.NewServer(http.HandlerFunc(u.s.Chunk))
	defer server.Close()
	conn, err := net.DialTimeout("tcp", server.Listener.Addr().String(), time.Second)
	waitOK(t, err)
	defer conn.Close()
	waitOK(t, conn.SetDeadline(time.Now().Add(3*time.Second)))
	_, err = fmt.Fprintf(conn, "PUT /v6/transfers/%s/chunks/0 HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer %s\r\nContent-Type: application/octet-stream\r\nContent-Length: 64\r\n\r\nunfinished", grant.Transfer, grant.Token)
	waitOK(t, err)
	resp, err := http.ReadResponse(bufio.NewReader(conn), nil)
	waitOK(t, err)
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusRequestTimeout {
		t.Fatalf("idle upload returned %d", resp.StatusCode)
	}
	u.progress(0)
}

type failingUploadFile struct {
	*os.File
	stage string
	err   error
}

func (f failingUploadFile) Write(data []byte) (int, error) {
	if f.stage == "write" {
		n, _ := f.File.Write(data[:len(data)/2])
		return n, f.err
	}
	return f.File.Write(data)
}

func (f failingUploadFile) Sync() error {
	if f.stage == "sync" {
		return f.err
	}
	return f.File.Sync()
}

func (f failingUploadFile) Close() error {
	err := f.File.Close()
	if f.stage == "close" {
		return f.err
	}
	return err
}

func TestFailedUploadStorageNeverAcknowledgesAChunk(t *testing.T) {
	for _, stage := range []string{"write", "sync", "close"} {
		t.Run(stage, func(t *testing.T) {
			u := newUpload(t, 64)
			previous := bytes.Repeat([]byte{0x52}, 32)
			waitOK(t, os.WriteFile(u.file, previous, 0600))
			file, err := os.OpenFile(u.file, os.O_RDWR, 0600)
			waitOK(t, err)
			failure := &os.PathError{Op: stage, Path: u.file, Err: io.ErrClosedPipe}
			digest, err := writeUpload(failingUploadFile{file, stage, failure}, bytes.NewReader(u.data), int64(len(previous)), int64(len(u.data)))
			if !errors.Is(err, failure) || digest != "" {
				t.Fatal("storage error was lost or a digest was returned", err)
			}
			w := httptest.NewRecorder()
			u.s.attachmentError(w, httptest.NewRequest("PUT", "/private-url", nil), err)
			if w.Code != 500 || strings.Contains(u.log.String(), u.q.ID) || strings.Contains(u.log.String(), "private-url") {
				t.Fatal("storage failure was not handled privately", w.Code, u.log.String())
			}
			if stage == "close" {
				// A successful sync followed by a failed close can leave a tail.
				u.checkFile(append(previous, u.data...))
			} else {
				u.checkFile(previous)
			}
		})
	}
}
