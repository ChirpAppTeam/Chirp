package httpapi

import (
	"bytes"
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestCancellationReleasesBlockedHTTP2Writer(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	writing := make(chan struct{})
	exited := make(chan error, 1)
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Peer", r.RemoteAddr)
		if r.URL.Path == "/other" {
			return
		}
		defer interruptStream(ctx, w)()
		block := make([]byte, 64<<10)
		close(writing)
		for {
			if _, err := w.Write(block); err != nil {
				exited <- err
				return
			}
		}
	}))
	srv.EnableHTTP2 = true
	srv.StartTLS()
	defer srv.Close()
	defer cancel()
	client := srv.Client()
	client.Timeout = 6 * time.Second
	resp, err := client.Get(srv.URL)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.ProtoMajor != 2 {
		t.Fatal("expected HTTP/2")
	}
	<-writing
	// Never drain the first response. Once its stream window fills, the
	// handler can make progress only if the stream is interrupted.
	select {
	case err := <-exited:
		t.Fatal("writer stopped before cancellation", err)
	case <-time.After(100 * time.Millisecond):
	}
	cancel()
	select {
	case <-exited:
	case <-time.After(2 * time.Second):
		t.Fatal("writer remained blocked")
	}
	other, err := client.Get(srv.URL + "/other")
	if err != nil {
		t.Fatal(err)
	}
	defer other.Body.Close()
	if _, err = io.Copy(io.Discard, other.Body); err != nil {
		t.Fatal(err)
	}
	if other.Header.Get("Peer") != resp.Header.Get("Peer") {
		t.Fatal("cancellation closed the shared connection")
	}
}

func TestTunnelCloseDrainsRoomEventsBeforeDisconnect(t *testing.T) {
	p := roomClients(t, time.Minute, time.Minute, 1)[0]
	p.reserve(false)
	tunnel := p.tunnel
	feed := newAttachmentFeed()
	tunnel.server.attachments = &AttachmentStorage{db: tunnel.server.store, feed: feed}
	server := httptest.NewUnstartedServer(tunnel)
	server.EnableHTTP2 = true
	server.StartTLS()
	defer server.Close()
	wire, err := httprequest.Encode(roomAccess{Room: store.DefaultRoomID, Entry: p.entry})
	waitOK(t, err)
	client := server.Client()
	client.Timeout = 5 * time.Second
	response, err := client.Post(server.URL+"/room/events", "application/cbor", bytes.NewReader(wire))
	waitOK(t, err)
	defer response.Body.Close()
	if response.ProtoMajor != 2 || response.StatusCode != http.StatusOK {
		t.Fatal("room stream did not open", response.Status)
	}

	// Delay the event handler at its deferred presence cleanup. ServeConn may
	// have returned already, but Close must keep the store available.
	feed.mu.Lock()
	done := make(chan error, 1)
	go func() { done <- tunnel.Close() }()
	<-tunnel.lifetime.Done()
	select {
	case err := <-done:
		feed.mu.Unlock()
		t.Fatal("Close returned during stream cleanup", err)
	case <-time.After(50 * time.Millisecond):
		feed.mu.Unlock()
	}
	select {
	case err := <-done:
		waitOK(t, err)
	case <-time.After(3 * time.Second):
		t.Fatal("Close left the room handler running")
	}
	feed.mu.Lock()
	defer feed.mu.Unlock()
	if len(feed.streams) != 0 || len(feed.disconnected) != 1 {
		t.Fatal("room presence outlived tunnel close")
	}
}
