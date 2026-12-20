//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"testing"
	"time"
)

type heldProjection struct{ started, release chan struct{} }

func (p heldProjection) MarshalJSON() ([]byte, error) {
	close(p.started)
	<-p.release
	return []byte("1"), nil
}

func TestControlProjectionDoesNotExcludeAudio(t *testing.T) {
	var dst bytes.Buffer
	w := writer{dst: &dst, stop: func() { t.Error("writer failed") }}
	p := heldProjection{make(chan struct{}), make(chan struct{})}
	done := make(chan struct{})
	go func() {
		defer close(done)
		w.event("room", p)
	}()
	<-p.started
	w.event("audio", obj{"deadline": ticks()})
	w.event("audio", obj{"deadline": ticks() + 160})
	close(p.release)
	<-done
	d := json.NewDecoder(&dst)
	for _, want := range []string{"audio", "room"} {
		var message obj
		if err := d.Decode(&message); err != nil || message["event"] != want {
			t.Fatal("unexpected delivery during control projection", message, err)
		}
	}
	if d.More() {
		t.Fatal("expired frame or duplicate message")
	}
}

func TestInterruptScope(t *testing.T) {
	for _, test := range []struct {
		op, active string
		same, want bool
	}{
		{"leave", "saveFile", true, true},
		{"leave", "saveFile", false, false},
		{"leave", "preview", true, true},
		{"leave", "preview", false, false},
		{"leave", "enter", true, false},
		{"stopReconnect", "resumeSaved", true, true},
		{"stopReconnect", "saveFile", true, false},
		{"cancelEnter", "preflight", true, true},
		{"cancelEnter", "preflight", false, false},
		{"cancelEnter", "enter", false, false},
		{"cancelEnter", "enter", true, true},
		{"cancelEnter", "saveFile", true, false},
		{"shutdown", "saveFile", false, true},
		{"lock", "logout", false, false},
		{"lock", "preview", false, true},
	} {
		c := command{Op: test.op, Args: arguments{Entry: "current", Attempt: "a"}}
		other := command{Op: test.active, Args: arguments{Entry: "previous", Attempt: "b"}}
		if test.same {
			other.Args.Entry = c.Args.Entry
			other.Args.Attempt = c.Args.Attempt
		}
		if c.interrupts(other) != test.want {
			t.Fatalf("unexpected %s scope for %s (same entry %t)", test.op, test.active, test.same)
		}
	}
}

// With the control loop inside a stalled discovery, sign-out must never
// wait for the HTTP deadline. This uses no public server or external DNS.
func TestInterruptReconnect(t *testing.T) {
	for _, op := range []string{"lock", "stopReconnect", "shutdown"} {
		t.Run(op, func(t *testing.T) {
			f := gateway(t)
			a := activeApp(t, f, nil, "Carol")
			a.l.cancel(offline)
			a.loginEnded()
			if a.resume == nil {
				t.Fatal("no continuity")
			}
			a.resume.next = 0
			dialed := make(chan struct{}, 1)
			release := make(chan struct{})
			defer close(release)
			a.transport = func() *http.Transport {
				tr := f.transport()
				tr.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
					select {
					case dialed <- struct{}{}:
					default:
					}
					select {
					case <-ctx.Done():
					case <-release:
					}
					return nil, offline
				}
				return tr
			}
			ctx, stop := context.WithTimeout(t.Context(), 7*time.Second)
			in, send := io.Pipe()
			recv, out := io.Pipe()
			w := &writer{dst: out, stop: stop}
			a.notify = w.event
			done := make(chan struct{})
			go func() { defer close(done); defer out.Close(); a.serve(ctx, in, w) }()
			defer func() { stop(); send.Close(); recv.Close(); <-done }()
			select {
			case <-dialed:
			case <-ctx.Done():
				t.Fatal("reconnect did not start")
			}
			var reply obj
			result := make(chan error, 1)
			go func() {
				if err := json.NewEncoder(send).Encode(obj{"op": op, "id": 7}); err != nil {
					result <- err
					return
				}
				result <- json.NewDecoder(recv).Decode(&reply)
			}()
			select {
			case e := <-result:
				check(t, e)
			case <-time.After(2 * time.Second):
				t.Fatal("control action waited for network")
			}
			if reply["id"] != float64(7) || reply["error"] != nil {
				t.Fatalf("stale reconnect won against %s", op)
			}
			if op != "shutdown" {
				state := reply["data"].(map[string]any)
				if state["me"] != nil || state["reconnecting"] != nil || state["expired"] != nil || op == "lock" && state["site"] != nil {
					t.Fatal("auth survived interruption")
				}
			}
		})
	}
}
