//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"golang.org/x/net/http2"
)

func directoryHTTP2(t *testing.T, handler http.HandlerFunc) *http2.ClientConn {
	t.Helper()
	client, server := net.Pipe()
	done := make(chan struct{})
	go func() {
		defer close(done)
		(&http2.Server{}).ServeConn(server, &http2.ServeConnOpts{Handler: handler})
	}()
	h2, err := (&http2.Transport{DisableCompression: true}).NewClientConn(client)
	check(t, err)
	t.Cleanup(func() { h2.Close(); client.Close(); <-done })
	return h2
}

func TestDirectoryTunnel(t *testing.T) {
	own, a, b, end := directorySample()
	seq := bytes.Join([][]byte{pack(a), pack(b), pack(end)}, nil)
	for _, tc := range []struct {
		name, mime string
		code       int
		body       []byte
		want       failure
	}{
		{"ok", seqType, 200, seq, ""},
		{"wrong type", cborType, 200, seq, directoryInvalid},
		{"truncated", seqType, 200, seq[:len(seq)-1], directoryInvalid},
		{"no EOF", seqType, 200, seq, offline},
		{"reset after end", seqType, 200, seq, offline},
		{"late byte", seqType, 200, seq, directoryInvalid},
		{"over budget", seqType, 200, nil, directoryLimit},
		{"limit", cborType, 413, pack("DIRECTORY_LIMIT"), directoryLimit},
		{"denied", cborType, 403, pack("DENIED"), denied},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				h2 := directoryHTTP2(t, func(w http.ResponseWriter, r *http.Request) {
					data, err := io.ReadAll(r.Body)
					if err != nil || r.Method != "POST" || r.URL.RequestURI() != "/status/targets" ||
						r.Header.Get("Content-Type") != cborType || !bytes.Equal(data, []byte{0xa0}) {
						t.Error("wrong directory request")
					}
					w.Header().Set("Content-Type", tc.mime)
					if tc.name == "over budget" {
						w.Header().Set("Content-Length", "8388609")
					}
					if tc.name == "no EOF" {
						time.Sleep(9 * time.Second)
					}
					w.WriteHeader(tc.code)
					_, _ = w.Write(tc.body)
					_ = http.NewResponseController(w).Flush()
					switch tc.name {
					case "no EOF":
						<-r.Context().Done()
					case "late byte":
						time.Sleep(time.Second)
						_, _ = w.Write([]byte{0})
					case "reset after end":
						panic(http.ErrAbortHandler)
					}
				})
				conn := tunnel{site: site{Origin: "https://fixture.test"}, h2: h2}
				start := time.Now()
				rows, err := conn.statusTargets(t.Context(), own)
				if tc.want == "" {
					check(t, err)
					if len(rows) != 1 || len(rows[0].Devices) != 33 {
						t.Fatal("incomplete directory")
					}
					return
				}
				if rows != nil || err == nil || errorCode(err) != string(tc.want) || transient(err) != (tc.want == offline) {
					t.Fatalf("unexpected directory result: %d rows, %v", len(rows), err)
				}
				if tc.name == "no EOF" && (time.Since(start) != 12*time.Second || !errors.Is(err, context.DeadlineExceeded)) {
					t.Fatalf("wrong timeout: %v after %v", err, time.Since(start))
				}
				if tc.code != 200 && !status(err, tc.code) {
					t.Fatal("lost HTTP error status")
				}
			})
		})
	}
}

// Substitute just the inner HTTP/2 peer. The real TLS gateway is covered
// by TestGatewayRegistration and must never need a compatibility switch.
func TestTunnelProfileReply(t *testing.T) {
	const mismatch = "PROFILE_MISMATCH"
	wire := []byte("\xa1\x67profile\x76chirp-room-security-v1")
	for _, tc := range []struct {
		name string
		code int
		mime string
		body []byte
		want string
	}{
		{"exact", 200, cborType, wire, ""},
		{"legacy pre-login", 403, cborType, pack("DENIED"), mismatch},
		{"no route", 404, "text/plain", nil, mismatch},
		{"no content", 204, cborType, nil, mismatch},
		{"redirect", 307, cborType, wire, mismatch},
		{"required", 409, cborType, pack("PROFILE_REQUIRED"), mismatch},
		{"mismatch", 409, cborType, pack(mismatch), mismatch},
		{"wrong type", 200, seqType, wire, mismatch},
		{"missing", 200, cborType, pack(obj{}), mismatch},
		{"wrong value", 200, cborType, pack(obj{"profile": "chirp-room-security-v2"}), mismatch},
		{"extra field", 200, cborType, pack(obj{"profile": "chirp-room-security-v1", "x": 1}), mismatch},
		{"noncanonical", 200, cborType, append([]byte{0xb8, 1}, wire[1:]...), mismatch},
		{"trailing", 200, cborType, append(bytes.Clone(wire), 0), mismatch},
		{"truncated", 200, cborType, wire[:len(wire)-1], mismatch},
		{"disconnected", 0, "", nil, "CONNECTION_LOST"},
		{"unavailable", 503, cborType, pack("BUSY"), "BUSY"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var calls atomic.Int32
			client, server := net.Pipe()
			handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				calls.Add(1)
				got, err := io.ReadAll(r.Body)
				if err != nil || r.Method != "POST" || r.URL.RequestURI() != "/session/profile" ||
					r.Header.Get("Content-Type") != cborType || !bytes.Equal(got, wire) {
					t.Error("unexpected first request")
				}
				if tc.code == 0 {
					server.Close()
					return
				}
				w.Header().Set("Content-Type", tc.mime)
				w.WriteHeader(tc.code)
				_, _ = w.Write(tc.body)
			})
			done := make(chan struct{})
			go func() {
				defer close(done)
				(&http2.Server{}).ServeConn(server, &http2.ServeConnOpts{Handler: handler})
			}()
			defer func() { client.Close(); <-done }()
			h2, err := (&http2.Transport{}).NewClientConn(client)
			check(t, err)
			defer h2.Close()
			ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
			defer cancel()
			conn := tunnel{site: site{Origin: "https://fixture.test"}, h2: h2}
			err = conn.checkProfile(ctx)
			if calls.Load() != 1 || (err == nil) != (tc.want == "") || err != nil && errorCode(err) != tc.want {
				t.Fatalf("profile requests=%d, error=%v, want %q", calls.Load(), err, tc.want)
			}
			if transient(err) != (tc.code == 0 || tc.code == 503) {
				t.Fatalf("wrong retry classification: %v", err)
			}
		})
	}
}
