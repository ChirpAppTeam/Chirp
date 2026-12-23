package httpapi

import (
	"bytes"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
)

// Fixed independently of the production encoder and profile constant.
const profileWire = "\xa1\x67profile\x76chirp-room-security-v1"

func tunnelRequest(t *testing.T, tunnel *Tunnel, path string, body io.Reader) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, path, body)
	req.Header.Set("Content-Type", "application/cbor")
	if path == "/room/signal" {
		req.Header.Set("Content-Type", signalType)
	}
	w := httptest.NewRecorder()
	tunnel.ServeHTTP(w, req)
	return w
}

func declareProfile(t *testing.T, tunnel *Tunnel) {
	t.Helper()
	w := tunnelRequest(t, tunnel, "/session/profile", strings.NewReader(profileWire))
	if w.Code != 200 || w.Header().Get("Content-Type") != "application/cbor" || w.Body.String() != profileWire {
		t.Fatalf("profile returned %d, %x", w.Code, w.Body.Bytes())
	}
}

func wantProfileError(t *testing.T, w *httptest.ResponseRecorder, want string) {
	t.Helper()
	var code string
	if w.Code != 409 || w.Header().Get("Content-Type") != "application/cbor" ||
		httprequest.Decode(w.Body.Bytes(), &code) != nil || code != want {
		t.Fatalf("want 409 %s, got %d %x", want, w.Code, w.Body.Bytes())
	}
}

func TestTunnelProfileRequired(t *testing.T) {
	// No keys or store. Even closing an undeclared tunnel must not touch accounts.
	tunnel := (&Server{}).Open(nil)
	for _, path := range []string{
		"/register", "/recover", "/request", "/activate/challenge", "/activate", "/login/challenge", "/login", "/logout",
		"/account/delete/challenge", "/account/delete",
		"/pair/pickup", "/sas/open", "/sync/get", "/sync/put", "/status/targets", "/admin/settings", "/room/group/state",
		"/events", "/room/events", "/files/events", "/room/signal",
	} {
		t.Run(strings.TrimPrefix(path, "/"), func(t *testing.T) {
			body := bytes.NewBufferString("unread")
			wantProfileError(t, tunnelRequest(t, tunnel, path, body), "PROFILE_REQUIRED")
			if body.String() != "unread" {
				t.Fatal("read business request before profile check")
			}
		})
	}
	waitOK(t, tunnel.Close())
}

func TestTunnelProfileEnvelope(t *testing.T) {
	tunnel := (&Server{}).Open(nil)
	defer tunnel.Close()
	for _, tc := range []struct {
		name, method, path string
		types              []string
		want               int
	}{
		{"method", "GET", "/session/profile", []string{"application/cbor"}, 404},
		{"query", "POST", "/session/profile?x=1", []string{"application/cbor"}, 404},
		{"escape", "POST", "/session/%70rofile", []string{"application/cbor"}, 404},
		{"no type", "POST", "/session/profile", nil, 415},
		{"wrong type", "POST", "/session/profile", []string{signalType}, 415},
		{"duplicate type", "POST", "/session/profile", []string{"application/cbor", signalType}, 415},
	} {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequestWithContext(t.Context(), tc.method, tc.path, strings.NewReader(profileWire))
			req.Header["Content-Type"] = tc.types
			w := httptest.NewRecorder()
			tunnel.ServeHTTP(w, req)
			if w.Code != tc.want {
				t.Fatalf("returned %d, want %d", w.Code, tc.want)
			}
			wantProfileError(t, tunnelRequest(t, tunnel, "/register", nil), "PROFILE_REQUIRED")
		})
	}
}

func TestTunnelProfileMismatch(t *testing.T) {
	for _, tc := range []struct{ name, wire string }{
		{"empty", ""}, {"missing", "\xa0"}, {"null", "\xa1\x67profile\xf6"},
		{"case", strings.Replace(profileWire, "chirp", "Chirp", 1)},
		{"wrong key", strings.Replace(profileWire, "profile", "Profile", 1)},
		{"wrong", strings.Replace(profileWire, "v1", "v2", 1)},
		{"extra", "\xa2\x61x\x01" + profileWire[1:]},
		{"duplicate", "\xa2" + profileWire[1:] + profileWire[1:]},
		{"noncanonical", "\xb8\x01" + profileWire[1:]},
		{"trailing", profileWire + "\x00"}, {"oversize", strings.Repeat("x", 1<<12)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			tunnel := (&Server{}).Open(nil)
			w := tunnelRequest(t, tunnel, "/session/profile", strings.NewReader(tc.wire))
			wantProfileError(t, w, "PROFILE_MISMATCH")
			wantProfileError(t, tunnelRequest(t, tunnel, "/login", nil), "PROFILE_REQUIRED")
			waitOK(t, tunnel.Close())
		})
	}
}

func TestTunnelProfileIsolation(t *testing.T) {
	first := roomClients(t, time.Minute, time.Minute, 1)[0]
	declareProfile(t, first.tunnel)
	first.post("/me", struct{}{}, http.StatusOK)
	second := first.tunnel.server.Open(nil)
	defer second.Close()
	// Hold the declaration open after the valid prefix. Until EOF it could
	// still contain trailing data. Concurrent streams must fail immediately.
	reader, writer := io.Pipe()
	defer writer.Close()
	done := make(chan *httptest.ResponseRecorder, 1)
	go func() {
		defer reader.Close()
		done <- tunnelRequest(t, second, "/session/profile", reader)
	}()
	_, err := io.WriteString(writer, profileWire)
	waitOK(t, err)
	for _, path := range []string{"/register", "/login/challenge", "/login", "/events", "/room/events", "/files/events", "/room/signal"} {
		wantProfileError(t, tunnelRequest(t, second, path, nil), "PROFILE_REQUIRED")
	}
	waitOK(t, writer.Close())
	if w := <-done; w.Code != 200 || w.Body.String() != profileWire {
		t.Fatal("incomplete declaration response")
	}
	declareProfile(t, second)
	if w := tunnelRequest(t, second, "/me", strings.NewReader("\xa0")); w.Code != 403 {
		t.Fatalf("profile granted login rights: %d", w.Code)
	}
	waitOK(t, first.tunnel.Close())
	if w := tunnelRequest(t, first.tunnel, "/session/profile", strings.NewReader(profileWire)); w.Code != 403 {
		t.Fatalf("reopened closed tunnel: %d", w.Code)
	}
}
