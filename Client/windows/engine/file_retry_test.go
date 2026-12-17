//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type rebindingMedia struct {
	roomMedia
	readyAt time.Time
}

func (m *rebindingMedia) available() bool { return !time.Now().Before(m.readyAt) }

func TestReservedAttachmentRebind(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		l := &login{own: &device{ID: id(), Account: id()}, t: &tunnel{site: site{SID: id()}}}
		self := store.Place{Entry: hx(id()), Account: hx(l.own.Account), Device: l.own.ID}
		l.auth.Store(&directory{until: ticks() + 30000, wall: nowMS() + 30000, peers: map[string]peer{
			hx(self.Device): {friend: friend{Account: l.own.Account, ID: self.Device, Hash: l.own.fingerprint()}, bundle: l.own.bundle()},
		}})
		m := &rebindingMedia{readyAt: time.Now().Add(180 * time.Millisecond)}
		a := &activeRound{name: hx(id()), deadline: ticks() + 30000, session: id(), audience: id(), members: []store.Place{self}}
		r := &admission{ctx: t.Context(), room: "friends", entry: self.Entry, l: l,
			live: a, media: m, grant: ticks() + 3000}
		f := &library{r: r}
		d := &descriptor{Room: r.room, Sender: self.Entry, Session: a.session, SID: l.t.site.SID, Roster: a.audience}
		ctx, cancel := context.WithTimeout(t.Context(), time.Second)
		defer cancel()
		if got, err := f.waitRound(ctx, d); err != nil || got != a.name || !m.available() {
			t.Fatalf("did not wait for the media binding: %v", err)
		}
		m.readyAt = time.Now().Add(time.Minute)
		d.Roster = id()
		if _, err := f.waitRound(ctx, d); !errors.Is(err, failure("RECIPIENTS_CHANGED")) {
			t.Fatal("waited across an audience change", err)
		}
		d.Roster = a.audience
		if _, err := f.waitRound(ctx, d); !errors.Is(err, context.DeadlineExceeded) {
			t.Fatal("wait crossed reservation expiry", err)
		}
	})
}

func TestAttachmentReceiptLifetime(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		now := time.Now()
		calls := 0
		expiry := now.Add(15 * time.Minute).Unix()
		err := retryReceipt(t.Context(), expiry, func(ctx context.Context) error {
			calls++
			if calls < 5 {
				return offline
			}
			return nil
		})
		check(t, err)
		if calls != 5 || time.Since(now) != 8*time.Second {
			t.Fatal("receipt did not survive a short outage")
		}
		calls = 0
		err = retryReceipt(t.Context(), expiry, func(context.Context) error {
			calls++
			return &serviceError{status: 403, code: denied}
		})
		if calls != 1 || !errors.Is(err, denied) {
			t.Fatal("retried a permanent denial", err)
		}
		ctx, stop := context.WithCancel(t.Context())
		err = retryReceipt(ctx, expiry, func(context.Context) error { stop(); return offline })
		if !errors.Is(err, context.Canceled) {
			t.Fatal("receipt survived cache invalidation", err)
		}
		calls = 0
		err = retryReceipt(t.Context(), time.Now().Unix()+3, func(context.Context) error {
			calls++
			return offline
		})
		if calls != 2 || !errors.Is(err, context.DeadlineExceeded) {
			t.Fatal("receipt crossed server expiry", calls, err)
		}
	})
	item := &transfer{running: true, automatic: true}
	if !item.occupiesSlot() {
		t.Fatal("download did not take a slot")
	}
	item.cached = true
	if item.occupiesSlot() {
		t.Fatal("receipt held the automatic download slot")
	}
	item.own = true
	if !item.occupiesSlot() {
		t.Fatal("upload lost its slot after encryption")
	}
}

// Run the ordinary gateway. Only the outer ciphertext transfer is
// interrupted; requests, one-use tickets and committed progress are real.
type interruptedTransfer struct {
	http.RoundTripper
	mu                 sync.Mutex
	uploads, downloads int
	rejectUploads      bool
	waitRange          chan struct{}
	used               map[string]bool
	duplicate          bool
	starts             []string
}

func (tr *interruptedTransfer) CloseIdleConnections() {
	if c, ok := tr.RoundTripper.(interface{ CloseIdleConnections() }); ok {
		c.CloseIdleConnections()
	}
}
func (tr *interruptedTransfer) RoundTrip(r *http.Request) (*http.Response, error) {
	if !strings.Contains(r.URL.Path, "/v6/transfers/") {
		return tr.RoundTripper.RoundTrip(r)
	}
	tr.mu.Lock()
	ticket := r.Header.Get("Authorization")
	if ticket == "" || tr.used[ticket] {
		tr.duplicate = true
	}
	tr.used[ticket] = true
	method := r.Method
	if method == http.MethodPut {
		tr.uploads++
	} else {
		tr.downloads++
		tr.starts = append(tr.starts, r.Header.Get("Range"))
	}
	n, g := tr.uploads, tr.downloads
	tr.mu.Unlock()
	if tr.rejectUploads && method == http.MethodPut {
		status := http.StatusServiceUnavailable
		if n > 4 {
			status = http.StatusRequestEntityTooLarge
		}
		r.Body.Close()
		return &http.Response{StatusCode: status, Body: http.NoBody}, nil
	}
	if method == http.MethodGet && g == 3 {
		close(tr.waitRange)
		<-r.Context().Done()
		return nil, r.Context().Err()
	}
	res, err := tr.RoundTripper.RoundTrip(r)
	if err != nil {
		return nil, err
	}
	if method == http.MethodPut && n == 1 && res.StatusCode == 204 {
		// Committed by server; the sender must ask before repeating a PUT.
		res.Body.Close()
		return nil, io.ErrUnexpectedEOF
	}
	if method == http.MethodGet && g == 1 && res.StatusCode == 206 {
		// The declared range stays intact, but its response stops midway.
		res.Body = struct {
			io.Reader
			io.Closer
		}{io.LimitReader(res.Body, 128), res.Body}
	}
	return res, nil
}

func TestAttachmentPublishedFailure(t *testing.T) {
	g := gateway(t)
	a, _ := g.register(t, "Robin", nil)
	b, _ := g.register(t, "Finch", a)
	verifyFriends(t, a, b)
	tr := &interruptedTransfer{RoundTripper: a.t.outer.Transport, used: map[string]bool{}, rejectUploads: true}
	a.t.outer.Transport = tr
	x := enterTest(t, a)
	x.liveRound(t, 1)
	y := enterTest(t, b)
	y.liveRound(t, 2)
	x.liveRound(t, 2)
	sender, recipient := x.files.(*library), y.files.(*library)
	input := filepath.Join(t.TempDir(), "blocked.bin")
	check(t, os.WriteFile(input, []byte("unavailable upload"), 0600))
	id, err := sender.send(input, "", x.viewData()["audience"].(string), 1, a.lobby.Load().Maintenance.Revision, nil)
	check(t, err)
	waitTransfer(t, sender, id, func(v *transfer) bool {
		return !v.running && v.sent && v.cached && v.phase == "failed" && v.state.State == store.AttachmentPaused
	})
	waitTransfer(t, recipient, id, func(v *transfer) bool {
		return !v.cached && !v.running && v.state.State == store.AttachmentPaused
	})
	check(t, sender.control(t.Context(), id, "resume"))
	for _, f := range []*library{sender, recipient} {
		waitTransfer(t, f, id, func(v *transfer) bool {
			return !v.running && v.released && !v.needsCancel && v.state.State == store.AttachmentCancelled
		})
	}
	tr.mu.Lock()
	defer tr.mu.Unlock()
	if tr.uploads != 5 || tr.duplicate {
		t.Fatal("unexpected retry count or repeated ticket", tr.uploads)
	}
}

func TestAttachmentRetry(t *testing.T) {
	ctx := t.Context()
	g := gateway(t)
	a, _ := g.register(t, "Robin", nil)
	b, _ := g.register(t, "Finch", a)
	verifyFriends(t, a, b)
	interrupt := func(l *login) *interruptedTransfer {
		tr := &interruptedTransfer{RoundTripper: l.t.outer.Transport, used: map[string]bool{}, waitRange: make(chan struct{})}
		l.t.outer.Transport = tr
		return tr
	}
	put, get := interrupt(a), interrupt(b)
	x := enterTest(t, a)
	x.liveRound(t, 1)
	y := enterTest(t, b)
	y.liveRound(t, 2)
	x.liveRound(t, 2)
	sender, recipient := x.files.(*library), y.files.(*library)
	input := filepath.Join(t.TempDir(), "recall.bin")
	contents := bytes.Repeat([]byte("Chirp"), 230000)
	check(t, os.WriteFile(input, contents, 0600))
	id, err := sender.send(input, "application/octet-stream", x.viewData()["audience"].(string), 1, sender.r.l.lobby.Load().Maintenance.Revision, nil)
	check(t, err)
	select {
	case <-get.waitRange:
	case <-time.After(15 * time.Second):
		t.Fatal("did not resume interrupted download")
	}
	waitTransfer(t, sender, id, func(v *transfer) bool { return v.phase == "ready" && !v.running })
	check(t, recipient.control(ctx, id, "pause"))
	waitTransfer(t, recipient, id, func(v *transfer) bool { return v.paused && !v.running && !v.cached && !v.reported })
	// The first complete range survived. Its local bytes remain untrusted.
	path := filepath.Join(recipient.dir, id)
	prefix, err := os.ReadFile(path)
	check(t, err)
	if len(prefix) != 128<<10 {
		t.Fatalf("saved %d bytes", len(prefix))
	}
	prefix[0] ^= 1
	check(t, os.WriteFile(path, prefix, 0600))
	check(t, recipient.control(ctx, id, "resume"))
	waitTransfer(t, recipient, id, func(v *transfer) bool {
		return v.phase == "failed" && v.problem == string(fileConflict) && !v.cached && !v.reported
	})
	if _, err = recipient.save(ctx, id, t.TempDir()); !errors.Is(err, noFile) {
		t.Fatal("corrupt partial file exposed", err)
	}
	check(t, recipient.control(ctx, id, "resume"))
	waitTransfer(t, recipient, id, func(v *transfer) bool { return v.reported && v.cached && !v.running })
	dir := t.TempDir()
	name, err := recipient.save(ctx, id, dir)
	check(t, err)
	saved, err := os.ReadFile(filepath.Join(dir, name))
	check(t, err)
	if !bytes.Equal(saved, contents) {
		t.Fatal("corruption after resuming")
	}
	put.mu.Lock()
	defer put.mu.Unlock()
	get.mu.Lock()
	defer get.mu.Unlock()
	if put.uploads != 2 || put.duplicate || get.duplicate {
		t.Fatal("uploaded committed bytes twice or reused a ticket")
	}
	if len(get.starts) < 4 || get.starts[0] != get.starts[1] || get.starts[2] != get.starts[3] || get.starts[0] == get.starts[2] {
		t.Fatal("resumed at wrong range", get.starts)
	}
}
