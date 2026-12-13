//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"testing"

	"github.com/livekit/protocol/livekit"
	lk "github.com/livekit/server-sdk-go/v2"
	"github.com/pion/webrtc/v4"
	"google.golang.org/protobuf/proto"
)

func TestVoiceAdmission(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Alice", nil)
	b, _ := f.register(t, "Blair", a)
	verifyFriends(t, a, b)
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
		return y.openVoice(x.entry, webrtc.MimeTypeOpus, packet, func() bool { return bound }, func(group string, plain []byte, until int64) {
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
	check(t, y.intent(second, "listening", false))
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
	if send(second) || send(third) {
		t.Fatal("retired group allowed capture")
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
