//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/livekit/protocol/livekit"
	lk "github.com/livekit/server-sdk-go/v2"
	"github.com/pion/webrtc/v4"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"google.golang.org/protobuf/proto"
)

func TestVoiceAdmission(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Alice", nil)
	b, _ := f.register(t, "Blair", a)
	check(t, a.refresh(t.Context()))
	x := enterTest(t, a)
	first := x.liveRound(t, 1)
	y := enterTest(t, b)
	second := y.liveRound(t, 2)
	if second != x.liveRound(t, 2) {
		t.Fatal("diverged")
	}
	opus := []byte{0xf8, 0xff, 0xfe}
	var encrypted []byte
	send := func(group string) bool {
		return x.sealVoice(group, opus, func(b []byte) { encrypted = bytes.Clone(b) })
	}
	receive := func(packet []byte, bound bool) bool {
		return y.openVoice(x.entry, webrtc.MimeTypeOpus, packet, func() bool { return bound }, func(d voiceDelivery, plain []byte) {
			group, until := d.source, d.until
			if group != second || !bytes.Equal(plain, opus) || until <= ticks() {
				t.Fatal("plaintext delivery")
			}
		})
	}
	if send(second) || x.intent(first, "mute", false) == nil {
		t.Fatal("opened on a stale round")
	}
	x.gate.Lock()
	savedGrant, savedGrace := x.grant, x.grace
	x.grant, x.grace = 0, savedGrant
	ready := x.canPrepareMic()
	sending := x.allowed()
	x.grace = 0
	abandoned := x.canPrepareMic()
	x.grant, x.grace = savedGrant, savedGrace
	x.gate.Unlock()
	if !ready || sending || abandoned {
		t.Fatal("new-round first permit gap confused microphone preparation and authorization")
	}
	check(t, x.intent(second, "mute", false))
	if x.sealVoice(second, make([]byte, maxOutgoingOpus+1), func([]byte) { t.Fatal("forwarded oversize frame") }) {
		t.Fatal("oversize accepted")
	}
	if send(first) || !send(second) || len(encrypted) != 33 || bytes.Equal(encrypted, opus) {
		t.Fatal("frame protection")
	}
	bad := bytes.Clone(encrypted)
	bad[31] ^= 1
	if receive(bad, true) || receive(opus, true) || receive(encrypted, false) || !receive(encrypted, true) || receive(encrypted, true) {
		t.Fatal("frame authentication, binding or replay")
	}
	if !send(second) {
		t.Fatal("missing source test frame")
	}
	y.gate.Lock()
	rx := y.rx[x.entry]
	_, token, status := abiFrame(rx, nil, encrypted, make([]byte, len(opus)))
	source, ms, rc := abiValidSource(rx, token)
	y.gate.Unlock()
	if status != frameOK || rc != frameOK || hx(source[:]) != second || ms == 0 || ms > 3000 {
		t.Fatal("checked native source")
	}
	check(t, y.intent(second, "listening", false))
	y.gate.Lock()
	source, ms, rc = abiValidSource(rx, token)
	y.gate.Unlock()
	if rc != 2 || ms != 0 || source != [32]byte{} {
		t.Fatal("receipt survived stopped listening")
	}
	if !send(second) || receive(encrypted, true) {
		t.Fatal("listening disabled")
	}
	check(t, y.intent(second, "listening", true))
	if !send(second) || !receive(encrypted, true) {
		t.Fatal("listening resumed")
	}
	check(t, x.intent(second, "interrupt", true))
	if send(second) || x.intent(second, "mute", false) == nil {
		t.Fatal("interruption")
	}
	check(t, x.intent(second, "interrupt", false))
	if send(second) {
		t.Fatal("unmuted after interruption")
	}
	check(t, x.intent(second, "mute", false))
	if !send(second) {
		t.Fatal("explicit unmute")
	}
	check(t, x.intent("", "forceMute", true))
	if send(second) || x.intent(second, "mute", false) == nil || x.viewData()["muted"] != true {
		t.Fatal("late unmute overrode a forced stop")
	}
	check(t, x.intent("", "mute", true))
	if send(second) {
		t.Fatal("acknowledging a forced mute opened the sender")
	}
	check(t, x.intent(second, "mute", false))
	// A verified replacement may arrive on HTTP/2 before its ordered
	// switch. Stop the old sender at once without closing valid receive.
	check(t, y.intent(second, "mute", false))
	y.gate.Lock()
	err := y.suspendSending(true)
	y.gate.Unlock()
	check(t, err)
	if y.viewData()["ready"] != false || y.sealVoice(second, opus, func([]byte) { t.Fatal("suspended sender") }) ||
		y.intent(second, "mute", false) == nil || !receive(encrypted, true) {
		t.Fatal("incorrect receive-only interval")
	}
	y.gate.Lock()
	err = y.suspendSending(false)
	y.gate.Unlock()
	check(t, err)
	if !send(second) || receive(encrypted, true) {
		t.Fatal("receive continued through denial")
	}
	check(t, y.leave(t.Context()))
	if receive(encrypted, true) {
		t.Fatal("closed binding delivered")
	}
	third := x.liveRound(t, 1)
	if send(second) || !send(third) {
		t.Fatal("only the rebuilt group may carry the current microphone choice")
	}
}

// Keep the transport's real mute flag, with controllable binding readiness.
type microphoneMedia struct {
	*rtc
	offline atomic.Bool
}

func (m *microphoneMedia) start(context.Context, *admission) error { return nil }
func (m *microphoneMedia) available() bool                         { return !m.offline.Load() }

type publishedMedia struct{ *microphoneMedia }

func (*publishedMedia) trackID(string, string) uint64 { return 2 }

func TestDesktopDeliveryOrder(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Blue", nil)
	b, _ := f.register(t, "Green", a)
	x := enterWithMedia(t, a, "friends", "", &publishedMedia{&microphoneMedia{rtc: newRTC()}})
	x.liveRound(t, 1)
	y := enterTest(t, b)
	y.liveRound(t, 2)
	x.liveRound(t, 2)
	// This mock does not signal to the SFU. Issue real admission aliases
	// as the signalling endpoint would and wait for the ordered view.
	members, err := f.db.Places(t.Context(), x.room)
	check(t, err)
	for _, member := range members {
		owner, err := f.db.Current(t.Context(), member.Login)
		check(t, err)
		_, err = f.db.MediaAlias(t.Context(), owner, x.room, member.Entry)
		check(t, err)
	}
	x.wait(t, func(view obj) bool {
		for _, p := range view["peers"].([]obj) {
			if p["id"] == y.entry && p["trackGeneration"] == uint64(2) {
				return true
			}
		}
		return false
	})
	x.render.Lock()
	x.gate.Lock()
	d := voiceDelivery{generation: x.delivery, revision: x.revision, until: ticks() + 160}
	x.gate.Unlock()
	x.publishedRevision = d.revision - 1
	x.publishedTracks = nil
	x.render.Unlock()
	sent := 0
	deliver := func() {
		if x.publishedRevision != d.revision || x.publishedTracks[y.entry] != 2 {
			t.Fatal("frame overtook its room or track")
		}
		sent++
	}
	current := func() bool { return true }
	x.deliverAudio(y.entry, 2, d, current, deliver)
	x.deliverAudio(y.entry, 1, d, current, deliver)
	x.deliverAudio(y.entry, 2, d, func() bool { return false }, deliver)
	d.until = ticks()
	x.deliverAudio(y.entry, 2, d, current, deliver)
	d.until = ticks() + 160
	d.revision--
	x.deliverAudio(y.entry, 2, d, current, deliver)
	if sent != 1 {
		t.Fatal("expected one delivery", sent)
	}
}

// Hold the real rebuild on either side of switch. The desktop can mute
// immediately in both gaps, even if the actor is waiting for HTTP.
func TestMicrophoneRebuild(t *testing.T) {
	for _, action := range []string{"keep", "mute", "interrupt", "force", "mute-before-grant", "delayed-media"} {
		t.Run(action, func(t *testing.T) {
			f := gateway(t)
			a, _ := f.register(t, "Aster", nil)
			b, _ := f.register(t, "Bay", a)
			c, _ := f.register(t, "Cove", a)
			var rebuilding atomic.Bool
			var old string
			accept, grant := make(chan struct{}), make(chan struct{})
			release := sync.OnceFunc(func() { close(accept) })
			permit := sync.OnceFunc(func() { close(grant) })
			before := func(ctx context.Context, path string, data []byte) (int, []byte) {
				if !rebuilding.Load() {
					return 0, nil
				}
				var wait chan struct{}
				switch path {
				case "/room/group/accept":
					wait = accept
				case "/room/group/permit":
					var q group.ReportRequest
					if unpack(data, &q) != nil || q.Round == old {
						return 0, nil
					}
					wait = grant
				default:
					return 0, nil
				}
				select {
				case <-wait:
				case <-ctx.Done():
					return 503, pack("BUSY")
				}
				return 0, nil
			}
			relayRoom(t, a, before, nil)
			media := &microphoneMedia{rtc: newRTC()}
			x := enterWithMedia(
				t,
				a,
				"friends",
				"",
				media,
			)
			x.liveRound(t, 1)
			y := enterTest(t, b)
			ab := x.liveRound(t, 2)
			y.liveRound(t, 2)
			var app application
			app.room.Store(x.admission)
			apply := func(op string, args arguments) {
				t.Helper()
				handled, err := app.immediate(command{ID: 1, Op: op, Args: args})
				if !handled || err != nil {
					t.Fatal("immediate", op, err)
				}
			}
			apply("mute", arguments{Entry: x.entry, Group: ab})
			if media.muted.Load() {
				t.Fatal("current media transport was not enabled")
			}
			voicePath(t, x, y, ab)
			z := enterTest(t, c)
			defer release()
			defer permit()
			old = x.liveRound(t, 3)
			y.liveRound(t, 3)
			z.liveRound(t, 3)
			voicePath(t, x, y, old)
			var late []byte
			if !x.sealVoice(old, []byte{0xf8, 0xff, 0xfe}, func(p []byte) { late = p }) {
				t.Fatal("missing old packet")
			}
			start := time.Now()
			rebuilding.Store(true)
			check(t, z.leave(t.Context()))
			paused := x.wait(t, func(v obj) bool { return v["group"] == nil && v["formal"] == true })
			deny := func(id string) {
				t.Helper()
				if x.sealVoice(id, []byte{0xf8, 0xff, 0xfe}, func([]byte) { t.Error("sent during pause") }) {
					t.Fatal("sender still authorized")
				}
			}
			deny(old)
			x.gate.Lock()
			stopped := !x.mic && x.tx == nil && len(x.rx) == 0 && x.grant == 0 && x.grace == 0
			x.gate.Unlock()
			if !stopped || !media.muted.Load() || paused["ready"] != false || paused["muted"] != false {
				t.Fatal("retirement must stop both bindings and retain only the microphone choice")
			}
			t.Logf("+%v retired, no bindings or grant, intent retained", time.Since(start))
			switch action {
			case "force":
				check(t, x.intent("", "forceMute", true))
			case "mute":
				apply("mute", arguments{Entry: x.entry, Enabled: true})
			case "interrupt":
				apply("interrupt", arguments{Entry: x.entry, Enabled: true})
				apply("interrupt", arguments{Entry: x.entry})
			}
			release()
			view := x.wait(t, func(v obj) bool { return v["group"] != nil && v["group"] != old })
			next := view["group"].(string)
			if view["ready"] != false || x.intent(old, "mute", false) == nil {
				t.Fatal("granted without new permit")
			}
			deny(old)
			deny(next)
			t.Logf("+%v switched, neither sender ready", time.Since(start))
			if action == "mute-before-grant" {
				apply("mute", arguments{Entry: x.entry, Enabled: true})
			}
			media.offline.Store(action == "delayed-media")
			permit()
			if x.liveRound(t, 2) != next || y.liveRound(t, 2) != next || y.viewData()["muted"] != true {
				t.Fatal("rebuild changed membership or unmuted the listener")
			}
			deny(old)
			if y.openVoice(
				x.entry,
				"audio/opus",
				late,
				func() bool { return true },
				func(voiceDelivery, []byte) { t.Error("old receiver survived removal") },
			) {
				t.Fatal("old packet delivered")
			}
			if action == "delayed-media" {
				deny(next)
				if !media.muted.Load() || x.viewData()["mediaReady"] != false {
					t.Fatal("permit alone reopened an unavailable transport")
				}
				media.offline.Store(false)
				x.wakePermit()
				x.wait(t, func(v obj) bool { return v["mediaReady"] == true })
			}
			if action == "keep" || action == "delayed-media" {
				if media.muted.Load() {
					t.Fatal("transport remained muted after recovery")
				}
				voicePath(t, x, y, next)
				t.Logf("+%v fresh permit and authenticated new uplink", time.Since(start))
			} else {
				deny(next)
				if !media.muted.Load() || x.viewData()["muted"] != true {
					t.Fatal("mute lost on rebuild")
				}
			}
		})
	}
}

func TestSignalBoundary(t *testing.T) {
	silentSDK()
	room := lk.NewRoom(lk.NewRoomCallback())
	defer room.Disconnect()
	if _, ok := any(room).(admittedSDK); !ok {
		t.Fatal("missing private admitted-signal overlay")
	}
	ctx, cancel := context.WithCancelCause(t.Context())
	defer cancel(nil)
	s := newSignal(&admission{ctx: ctx, stop: cancel}, nil)
	defer s.Close()
	req := &livekit.SignalRequest{Message: &livekit.SignalRequest_AddTrack{AddTrack: &livekit.AddTrackRequest{Source: livekit.TrackSource_MICROPHONE, Type: livekit.TrackType_AUDIO, Encryption: livekit.Encryption_GCM}}}
	check(t, s.SendMessage(req))
	b := <-s.outgoing
	q := new(livekit.SignalRequest)
	if int(binary.BigEndian.Uint32(b)) != len(b)-4 || proto.Unmarshal(b[4:], q) != nil || !q.GetAddTrack().GetMuted() || !q.GetAddTrack().GetDisableRed() {
		t.Fatal("initial track must be encrypted and muted")
	}
	req.GetAddTrack().Encryption = livekit.Encryption_NONE
	if s.SendMessage(req) == nil || s.SendMessage(&livekit.SignalRequest{Message: &livekit.SignalRequest_Answer{}}) == nil {
		t.Fatal("unadmitted signal")
	}
	for _, b := range [][]byte{nil, {0, 0, 0, 0}, {0xff, 0xff, 0xff, 0xff}, {0, 0, 0, 4, 1, 2}} {
		if _, e := readSignal(bytes.NewReader(b)); e == nil {
			t.Fatal("invalid frame")
		}
	}
}
