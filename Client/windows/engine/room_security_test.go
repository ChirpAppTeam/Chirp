//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"context"
	"errors"
	"io"
	"net/http"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// A test-only HTTP/2 hop in front of a real authenticated tunnel. Keep
// subscriptions streaming while delaying or changing an individual RPC.
type roomHook func(context.Context, string, []byte) (int, []byte)

func relayRoom(t *testing.T, l *login, before, after roomHook) {
	t.Helper()
	relayDecisions(t, l, before, after, nil)
}

// Decode complete events only in fault cases. A delayed HTTP response
// no longer stalls the ordered stream, so delay that stream explicitly.
func relayDecisions(t *testing.T, l *login, before, after roomHook, event func(context.Context, *group.Event)) {
	t.Helper()
	live := l.t
	h2 := directoryHTTP2(t, func(w http.ResponseWriter, req *http.Request) {
		path, ctx := req.URL.Path, req.Context()
		respond := func(code int, data []byte) {
			w.Header().Set("Content-Type", cborType)
			w.WriteHeader(code)
			_, _ = w.Write(data)
		}
		form, err := io.ReadAll(req.Body)
		if err != nil {
			return
		}
		if before != nil {
			if code, data := before(ctx, path, form); code != 0 {
				respond(code, data)
				return
			}
		}
		stream := path == "/room/events" || path == "/events" || path == "/files/events" || path == "/status/targets"
		body, err := live.request(ctx, path, form, req.Header.Get("Chirp-Intent"), stream)
		if err != nil {
			var service *serviceError
			if errors.As(err, &service) {
				respond(service.status, service.wire)
			} else {
				respond(503, pack("BUSY"))
			}
			return
		}
		defer body.Close()
		if stream {
			w.Header().Set("Content-Type", seqType)
			flush := w.(http.Flusher)
			flush.Flush()
			if path == "/room/events" && event != nil {
				reader := dec.NewDecoder(body)
				for {
					var item group.Event
					if reader.Decode(&item) != nil {
						return
					}
					event(ctx, &item)
					if _, err := w.Write(pack(item)); err != nil {
						return
					}
					flush.Flush()
				}
			}
			buf := make([]byte, 16384)
			for {
				n, e := body.Read(buf)
				if n != 0 {
					if _, err := w.Write(buf[:n]); err != nil {
						return
					}
					flush.Flush()
				}
				if e != nil {
					return
				}
			}
		}
		data, err := io.ReadAll(body)
		if err != nil {
			return
		}
		if after != nil {
			if code, replacement := after(ctx, path, data); code != 0 {
				respond(code, replacement)
				return
			}
		}
		respond(200, data)
	})
	l.t = &tunnel{site: live.site, core: live.core, outer: live.outer, clock: live.clock, gen: live.gen, expiry: live.expiry, h2: h2}
}

func holdReport(t *testing.T, l *login) (wait, release func()) {
	t.Helper()
	paused, resume := make(chan struct{}), make(chan struct{})
	release = sync.OnceFunc(func() { close(resume) })
	t.Cleanup(release)
	pause := sync.OnceFunc(func() { close(paused) })
	relayRoom(t, l, func(ctx context.Context, path string, _ []byte) (int, []byte) {
		if path == "/room/group/report" {
			pause()
			select {
			case <-resume:
			case <-ctx.Done():
				return 503, pack("BUSY")
			}
		}
		return 0, nil
	}, nil)
	return func() {
		select {
		case <-paused:
		case <-time.After(5 * time.Second):
			t.Fatal("no qualification report")
		}
	}, release
}

func (r *roomTest) expectSecurity(t *testing.T, level string, done, total int) obj {
	t.Helper()
	view := r.wait(t, func(v obj) bool {
		s, ok := v["security"].(obj)
		return ok && s["level"] == level && s["done"] == done && s["total"] == total
	})
	s := view["security"].(obj)
	if s["entry"] != r.entry || s["rosterRevision"] != r.view.Load().Revision || len(s["pairs"].([]obj)) != total || unhex(s["session"].(string), 32) == nil {
		t.Fatal("wrong security projection", s)
	}
	return s
}

func (r *roomTest) expectChange(t *testing.T, id uint64, from, to string, done, total int) obj {
	t.Helper()
	select {
	case got := <-r.changes:
		v := r.view.Load()
		if len(got) != 9 || got["eventId"] != id || got["room"] != r.room || got["entry"] != r.entry ||
			got["session"] != hx(v.Session) || got["rosterRevision"] != v.Revision || got["from"] != from ||
			got["to"] != to || got["done"] != done || got["total"] != total {
			t.Fatal("unexpected grade change", got)
		}
		return got
	case <-time.After(3 * time.Second):
		t.Fatal("no grade change", id, from, to)
	}
	return nil
}

func (r *roomTest) noChange(t *testing.T) {
	t.Helper()
	select {
	case got := <-r.changes:
		t.Fatal("unexpected grade change", got)
	default:
	}
}

// The creator is selected by random entry order. Stop the first write on
// either endpoint and inspect every publication and ready on both tunnels.
func TestWindowsPinOrder(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Wave", nil)
	b, _ := f.register(t, "Wind", a)
	ctx := t.Context()
	blocked, proceed := make(chan struct{}), make(chan struct{})
	unblock := sync.OnceFunc(func() { close(proceed) })
	defer unblock()
	var writes, reads, welcome, ready atomic.Int32
	var adding atomic.Bool
	for _, l := range []*login{a, b} {
		var wrote, read atomic.Bool
		relayRoom(t, l, func(ctx context.Context, path string, data []byte) (int, []byte) {
			if !adding.Load() {
				return 0, nil
			}
			switch path {
			case "/sync/put":
				if writes.Add(1) == 1 {
					close(blocked)
					select {
					case <-ctx.Done():
						return 503, pack("BUSY")
					case <-proceed:
					}
				}
			case "/room/group/publish", "/room/group/ready":
				if !read.Load() || l.auth.Load().book.version != 1 || len(l.auth.Load().book.devices) != 1 {
					t.Error("publication before successful readback", path)
				}
				if path == "/room/group/ready" {
					ready.Add(1)
				} else {
					welcome.Add(1)
				}
			}
			return 0, nil
		}, func(_ context.Context, path string, data []byte) (int, []byte) {
			switch path {
			case "/sync/put":
				wrote.Store(true)
				return 503, pack("BUSY") // real write succeeded, reply was lost
			case "/sync/get":
				if wrote.Load() && !read.Swap(true) {
					reads.Add(1)
				}
			}
			return 0, nil
		})
	}
	x := enterTest(t, a)
	solo := x.liveRound(t, 1)
	adding.Store(true)
	y := enterTest(t, b)
	select {
	case <-blocked:
	case <-time.After(6 * time.Second):
		t.Fatal("creator never attempted pin")
	}
	if welcome.Load() != 0 || ready.Load() != 0 || y.viewData()["ready"] == true {
		t.Fatal("advanced while BUILD results were not durable")
	}
	// Over one renewal interval. Nothing may hold the media lock over /sync.
	before := x.viewData()["deadline"].(int64)
	x.wait(t, func(v obj) bool { return v["ready"] == true && v["deadline"].(int64) > before })
	check(t, x.sendMessage(ctx, solo, chatText, []byte("before activation")))
	x.message(t, "before activation", 0)
	unblock()
	if y.liveRound(t, 2) != x.liveRound(t, 2) || writes.Load() != 2 || reads.Load() != 2 || welcome.Load() != 1 || ready.Load() != 2 {
		t.Fatal("wrong commitment order", writes.Load(), reads.Load(), welcome.Load(), ready.Load())
	}
	x.expectSecurity(t, "limited", 0, 1)
	y.expectSecurity(t, "limited", 0, 1)
	x.noChange(t)
	y.noChange(t)
}

func TestWindowsCandidateIsolation(t *testing.T) {
	for _, mode := range []string{"handshake", "consents", "capacity", "ready proof", "missing ready"} {
		t.Run(mode, func(t *testing.T) {
			f := gateway(t)
			a, _ := f.register(t, "Oak", nil)
			b, _ := f.register(t, "Leaf", a)
			c, _ := f.register(t, "Rain", a)
			x := enterTest(t, a)
			x.liveRound(t, 1)
			y := enterTest(t, b)
			old := x.liveRound(t, 2)
			y.liveRound(t, 2)
			if mode == "capacity" {
				writeTrust(t, c, sizedTrust(t, c.own, trustLimit))
			}
			var commits, publications, attempts atomic.Int32
			aborts := make(chan struct{}, 4)
			relayRoom(t, c, func(_ context.Context, path string, _ []byte) (int, []byte) {
				switch path {
				case "/room/group/pair":
					if mode == "handshake" {
						attempts.Add(1)
						return 400, pack("INVALID")
					}
				case "/room/group/accept":
					commits.Add(1)
				case "/room/group/ready", "/room/group/publish":
					publications.Add(1)
				}
				return 0, nil
			}, func(_ context.Context, path string, data []byte) (int, []byte) {
				switch path {
				case "/room/group/consents":
					if mode == "consents" {
						attempts.Add(1)
						data[len(data)-1] ^= 1
					}
				case "/room/group/readies":
					if mode == "ready proof" || mode == "missing ready" {
						var inbox group.Readies
						if unpack(data, &inbox) != nil || len(inbox.TrustBoxes) != 2 {
							t.Error("bad readies fixture")
							return 400, pack("INVALID")
						}
						attempts.Add(1)
						if mode == "ready proof" {
							inbox.TrustBoxes[0][0] ^= 1
						} else {
							inbox.TrustBoxes = inbox.TrustBoxes[:1]
						}
						return 200, pack(inbox)
					}
				case "/room/group/abort":
					aborts <- struct{}{}
				}
				return 0, nil
			})
			z := enterTest(t, c)
			select {
			case <-aborts:
			case <-z.ctx.Done():
				t.Fatal("waiting entry lost without sending an abort", context.Cause(z.ctx))
			case <-time.After(9 * time.Second):
				t.Fatal("candidate not rejected", attempts.Load())
			}
			check(t, z.leave(t.Context()))
			if mode != "capacity" && attempts.Load() == 0 || commits.Load() != 0 {
				t.Fatal("wrong failure stage")
			}
			afterBuild := mode == "ready proof" || mode == "missing ready"
			if !afterBuild && publications.Load() != 0 {
				t.Fatal("published without durable proof")
			}
			d := c.auth.Load()
			for _, target := range []*login{a, b} {
				if pinned := d.book.devices[hx(target.own.ID)].State == seenDevice; pinned != afterBuild {
					t.Fatal("wrong post-proof retention", mode, pinned)
				}
			}
			if x.liveRound(t, 2) != old || y.liveRound(t, 2) != old {
				t.Fatal("old group changed")
			}
			check(t, x.sendMessage(t.Context(), old, chatText, []byte("still here")))
			y.message(t, "still here", 1)
			x.noChange(t)
			y.noChange(t)
			z.noChange(t)
		})
	}
}

func TestWindowsWaitingAfterLocalRemoval(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Island", nil)
	b, _ := f.register(t, "Beach", a)
	verifyFriends(t, a, b)
	check(t, a.editFriend(t.Context(), "remove", a.auth.Load().friends[0], ""))
	x, y := sasPair(t, a, b)
	for _, p := range []*sasMember{x, y} {
		p.expectSecurity(t, "limited", 0, 1)
	}
	l, r := beginRoomSAS(t, x, y)
	l.Label = "New label"
	finishRoomSAS(t, x, y, l, r)
	for _, p := range []*sasMember{x, y} {
		p.expectSecurity(t, "verified", 1, 1)
	}
	if a.auth.Load().friends[0].Label != l.Label || len(a.localUnverified()) != 0 {
		t.Fatal("reverification did not restore trust")
	}
}

func TestWindowsWaitingCancel(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Brook", nil)
	b, _ := f.register(t, "Stone", a)
	wait, release := holdReport(t, b)
	x := enterTest(t, a)
	old := x.liveRound(t, 1)
	z := enterTest(t, b)
	wait()
	v := x.wait(t, func(v obj) bool { return v["waiting"] != nil && len(v["waiting"].([]obj)) == 1 })
	w := v["waiting"].([]obj)[0]
	if v["reservations"] != nil || v["candidate"] != nil || v["revision"] != nil ||
		len(w) != 6 || w["id"] != z.entry || w["self"] != false || w["status"] != "checking" ||
		w["remaining"].(int64) <= 0 || w["expiring"] == nil || w["retrying"] != false {
		t.Fatal("provisional identity promoted")
	}
	check(t, z.leave(t.Context()))
	release()
	if x.liveRound(t, 1) != old || len(a.auth.Load().book.devices)+len(b.auth.Load().book.devices) != 0 {
		t.Fatal("cancelled contact pinned")
	}
}

// The HTTP reply and an old grant can race the reliable event stream.
// A later BUSY is not evidence that the earlier accept failed.
func TestWindowsPermitOvertakesAccept(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Day", nil)
	b, _ := f.register(t, "Night", a)
	var adding atomic.Bool
	var attempts atomic.Int32
	hold := make(chan struct{})
	release := sync.OnceFunc(func() { close(hold) })
	defer release()
	decision := make(chan struct{})
	deliver := sync.OnceFunc(func() { close(decision) })
	defer deliver()
	relayDecisions(t, a, func(_ context.Context, path string, data []byte) (int, []byte) {
		if adding.Load() && path == "/room/group/accept" && attempts.Add(1) > 1 {
			return 429, pack("BUSY")
		}
		return 0, nil
	}, func(ctx context.Context, path string, _ []byte) (int, []byte) {
		if adding.Load() && path == "/room/group/accept" {
			select {
			case <-hold:
			case <-ctx.Done():
			}
			return 500, pack("INTERNAL")
		}
		return 0, nil
	}, func(ctx context.Context, e *group.Event) {
		if e.Kind == "switch" && e.CandidateKind == "add" {
			select {
			case <-decision:
			case <-ctx.Done():
			}
		}
	})
	x := enterTest(t, a)
	old := x.liveRound(t, 1)
	check(t, x.intent(old, "mute", false))
	adding.Store(true)
	y := enterTest(t, b)
	next := y.liveRound(t, 2)
	x.wait(t, func(v obj) bool {
		x.gate.Lock()
		defer x.gate.Unlock()
		return x.suspended && x.replacing != nil && x.replacing.round == next && v["ready"] == false && v["group"] == old
	})
	if x.sealVoice(old, []byte{0xf8, 0xff, 0xfe}, func([]byte) { t.Error("sent under a replaced grant") }) ||
		x.sendMessage(t.Context(), next, chatText, []byte("early")) == nil {
		t.Fatal("HTTP replaced the switch")
	}
	release()
	x.wait(t, func(obj) bool { return attempts.Load() == 3 })
	deliver()
	if x.liveRound(t, 2) != next || attempts.Load() != 3 || x.viewData()["muted"] != false {
		t.Fatal("lost ordered decision after 500 and two 429s", attempts.Load())
	}
	voicePath(t, x, y, next)
	x.noChange(t)
}

func TestWindowsCandidateWithdrawal(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Tree", nil)
	b, _ := f.register(t, "Hill", a)
	held, proceed := make(chan struct{}), make(chan struct{})
	unblock := sync.OnceFunc(func() { close(proceed) })
	defer unblock()
	var stage atomic.Bool
	var published atomic.Int32
	var first sync.Once
	relayRoom(t, a, func(ctx context.Context, path string, _ []byte) (int, []byte) {
		if stage.Load() && (path == "/room/group/publish" || path == "/room/group/ready" || path == "/room/group/accept") {
			published.Add(1)
		}
		if path == "/sync/put" {
			first.Do(func() { close(held) })
			select {
			case <-proceed:
			case <-ctx.Done():
				return 503, pack("BUSY")
			}
		}
		return 0, nil
	}, nil)
	x := enterTest(t, a)
	old := x.liveRound(t, 1)
	stage.Store(true)
	y := enterTest(t, b)
	select {
	case <-held:
	case <-time.After(5 * time.Second):
		t.Fatal("no batch write")
	}
	x.withdraw(func(p store.Place) bool { return p.Entry == y.entry })
	unblock()
	select {
	case <-y.ctx.Done():
	case <-time.After(5 * time.Second):
		t.Fatal("withdrawn waiting place not released")
	}
	if published.Load() != 0 || x.liveRound(t, 1) != old || len(a.auth.Load().friends) != 0 {
		t.Fatal("withdrawal lost to sync receipt")
	}
	x.noChange(t)
}
