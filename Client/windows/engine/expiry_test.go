//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"testing"
	"time"

	"github.com/pion/webrtc/v4"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
)

// Exercise the real scheduler, including its prebuild, ordered switch and
// concurrent permit renewals. A short run still exercises addition/removal.
func TestScheduledRotation(t *testing.T) {
	if testing.Short() {
		t.Skip("requires a complete server rotation interval")
	}
	f := gateway(t)
	a, _ := f.register(t, "海鸟", nil)
	b, _ := f.register(t, "雨燕", a)
	verifyFriends(t, a, b)
	a.watch(func(string, any) {})
	b.watch(func(string, any) {})
	x := enterTest(t, a)
	x.liveRound(t, 1)
	y := enterTest(t, b)
	original := y.liveRound(t, 2)
	if x.liveRound(t, 2) != original {
		t.Fatal("initial group mismatch")
	}
	audience := x.viewData()["audience"]
	check(t, x.intent(original, "mute", false))
	opus := []byte{0xf8, 0xff, 0xfe}
	send := func(id string) (packet []byte) {
		x.sealVoice(id, opus, func(p []byte) { packet = bytes.Clone(p) })
		return packet
	}
	originalGeneration := y.viewData()["deliveryGeneration"].(uint64)
	var cutover string
	var oldUntil int64
	recv := func(id string, p []byte) bool {
		at := ticks()
		return y.openVoice(x.entry, webrtc.MimeTypeOpus, p, func() bool { return true }, func(d voiceDelivery, plain []byte) {
			round, end := d.source, d.until
			if round != id || !bytes.Equal(plain, opus) || end <= ticks() {
				t.Fatal("voice delivery")
			}
			if end > at+161 || d.revision == 0 {
				t.Fatal("unbounded voice delivery")
			}
			if cutover != "" && (d.group != cutover || d.generation != originalGeneration+1 || id == original && end > oldUntil) {
				t.Fatal("lost source, delivery generation or predecessor cutoff")
			}
		})
	}
	if !recv(original, send(original)) {
		t.Fatal("no initial delivery")
	}
	check(t, x.sendMessage(t.Context(), original, chatText, []byte("换钥前")))
	y.message(t, "换钥前", 1)
	x.message(t, "换钥前", 1)
	limit := time.After(group.Rotate + 20*time.Second)
	var next string
	var late, expired []byte
	prepared := false
	for next == "" {
		select {
		case <-x.ctx.Done():
			t.Fatal("sender", context.Cause(x.ctx))
		case <-y.ctx.Done():
			t.Fatal("receiver", context.Cause(y.ctx))
		case <-limit:
			t.Fatal("no scheduled switch")
		case <-time.After(50 * time.Millisecond):
		}
		view := y.viewData()
		if state := y.view.Load(); state != nil && state.CandidateKind == "rotate" && view["group"] == original && view["ready"] == true {
			// Keep the last two packets in flight. Sending at the start of
			// prebuild alone would produce a 12-second-old packet whose
			// ratchet key has already expired long before the switch.
			if packet := send(original); len(packet) > 0 {
				if len(expired) > 0 {
					recv(original, expired)
				}
				expired, late = late, packet
				prepared = len(expired) > 0
			}
		}
		if g, _ := view["group"].(string); g != "" && g != original {
			next = g
			y.gate.Lock()
			cutover, oldUntil = next, y.grace
			grace := oldUntil - ticks()
			y.gate.Unlock()
			if !prepared {
				t.Fatal("missing scheduled prebuild")
			}
			if grace <= 100 || grace > 1000 || view["continuous"] != true || view["ready"] != true ||
				view["security"].(obj)["level"] != "verified" || view["deadline"].(int64) <= oldUntil {
				t.Fatalf("missing first grant, verified rows or grace (%dms)", grace)
			}
		}
	}
	for _, client := range []*roomTest{x, y} {
		v := client.wait(t, func(v obj) bool { return v["group"] == next && v["ready"] == true })
		p, ok := v["rotation"].(rotation)
		if !ok || p.Number != 2 || p.Reason != "scheduled_rotation" || v["audience"] != audience ||
			v["previousGroup"] != original || v["muted"] != (client == y) {
			t.Fatalf("unexpected rotation: number=%d reason=%s muted=%v", p.Number, p.Reason, v["muted"])
		}
	}
	if send(original) != nil || !recv(next, send(next)) {
		t.Fatal("bad sender transition")
	}
	// Deliver after a new packet but within both grace and the independent
	// 500 ms skipped-key window. Grace cannot revive an erased key.
	if !recv(original, late) {
		t.Fatal("missing late predecessor")
	}
	if recv(original, late) || !recv(next, send(next)) {
		t.Fatal("replay or lost new sender")
	}
	if err := x.sendMessage(t.Context(), original, chatText, []byte("stale")); !errors.Is(err, noPermit) {
		t.Fatal("stale chat", err)
	}
	check(t, y.sendMessage(t.Context(), next, chatText, []byte("换钥后")))
	y.message(t, "换钥后", 1)
	x.message(t, "换钥后", 1)
	y.gate.Lock()
	remaining := y.grace - ticks()
	y.gate.Unlock()
	if remaining > 0 {
		time.Sleep(time.Duration(remaining+25) * time.Millisecond)
	}
	if recv(original, expired) || !recv(next, send(next)) {
		t.Fatal("old receive grant retained after grace")
	}
}

func TestLeaseWatchdog(t *testing.T) {
	for _, tc := range []struct {
		name  string
		cause failure
	}{{"authorization", stale}, {"lease", "GROUP_LEASE_EXPIRED"}, {"suspended", "GROUP_LEASE_EXPIRED"}} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, stop := context.WithCancelCause(t.Context())
			defer stop(nil)
			r := &admission{ctx: ctx, stop: stop, l: &login{}, expiry: make(chan struct{}, 1)}
			r.l.auth.Store(&directory{until: ticks() + 30000, wall: nowMS() + 30000})
			r.wg.Go(r.watchExpiry)
			r.gate.Lock()
			if tc.name == "authorization" {
				r.l.auth.Store(&directory{until: ticks() + 30000, wall: nowMS() + 60})
			} else {
				r.live = &activeRound{deadline: ticks() + 30000}
				r.grant = ticks() + 60
				r.suspended = tc.name == "suspended"
			}
			r.rearmExpiry()
			r.gate.Unlock()
			select {
			case <-ctx.Done():
				if !errors.Is(context.Cause(ctx), tc.cause) {
					t.Fatal(context.Cause(ctx))
				}
			case <-time.After(800 * time.Millisecond):
				t.Fatal("stalled request outlived hard deadline")
			}
			r.wg.Wait()
		})
	}
}
