//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/livekit/protocol/codecs"
	"github.com/livekit/protocol/livekit"
	"github.com/livekit/protocol/signalling"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"golang.org/x/net/http2"
	"google.golang.org/protobuf/proto"
)

// Use the real client SDK and a local Pion answerer. Only the room signal
// stream is substituted. Admission, MLS, permissions, audio receipts and the
// desktop data path run against the same fixture as the other gateway tests.
type rtcPeer struct {
	*rtc
	g          *fixture
	remote     string
	failure    chan error
	track      chan *webrtc.TrackLocalStaticSample
	uplink     chan []byte
	localMute  chan bool
	stall      string
	paused     chan struct{}
	rosterLock sync.Mutex
	hideLocal  bool
	members    []store.Place
}

// Control alias ordering independently of the real admission events.
func (p *rtcPeer) roster(members []store.Place) {
	p.rosterLock.Lock()
	defer p.rosterLock.Unlock()
	p.members = members
	if p.hideLocal {
		members = append([]store.Place(nil), members...)
		for i := range members {
			if members[i].Entry != p.remote {
				members[i].Alias = ""
			}
		}
	}
	p.rtc.roster(members)
}
func (p *rtcPeer) revealLocal() {
	p.rosterLock.Lock()
	defer p.rosterLock.Unlock()
	p.hideLocal = false
	p.rtc.roster(p.members)
}
func (p *rtcPeer) pause(ctx context.Context) error {
	close(p.paused)
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-time.After(15 * time.Second):
		return fmt.Errorf("stall timed out")
	}
}

func (p *rtcPeer) start(ctx context.Context, r *admission) error {
	client, server := net.Pipe()
	handler := http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if err := p.answer(r, w, req); err != nil && r.ctx.Err() == nil {
			select {
			case p.failure <- err:
			default:
			}
		}
	})
	go (&http2.Server{}).ServeConn(server, &http2.ServeConnOpts{Handler: handler})
	conn, e := (&http2.Transport{}).NewClientConn(client)
	if e != nil {
		client.Close()
		return e
	}
	defer conn.Close()
	return p.run(ctx, r, conn)
}
func readMessage(src io.Reader, m proto.Message) error {
	var size uint32
	if e := binary.Read(src, binary.BigEndian, &size); e != nil {
		return e
	}
	if size == 0 || size > maxSignalSize {
		return invalid
	}
	data := make([]byte, size)
	if _, e := io.ReadFull(src, data); e != nil {
		return e
	}
	return proto.Unmarshal(data, m)
}
func published(id string, muted bool) *livekit.TrackInfo {
	return &livekit.TrackInfo{Sid: id, Name: "Microphone", Source: livekit.TrackSource_MICROPHONE,
		Type: livekit.TrackType_AUDIO, Encryption: livekit.Encryption_GCM, MimeType: webrtc.MimeTypeOpus, Muted: muted}
}
func (p *rtcPeer) answer(r *admission, w http.ResponseWriter, req *http.Request) error {
	if req.URL.Path != "/room/signal" || req.Method != "POST" || req.Header.Get("Content-Type") != signalType ||
		req.Header.Get("Chirp-Entry") != r.entry || req.Header.Get("Chirp-Room") != r.room || req.Header.Get("Authorization") != "" {
		return fmt.Errorf("wrong admission headers")
	}
	offer := new(livekit.SessionDescription)
	if e := readMessage(req.Body, offer); e != nil || offer.Type != "offer" {
		return fmt.Errorf("expected early offer: %v", e)
	}
	members, err := p.g.db.Places(req.Context(), r.room)
	if err != nil {
		return err
	}
	// Like the gateway, issue the per-admission aliases at signalling time.
	// Peer publication and the room's updated roster can arrive in either order.
	for i := range members {
		place := &members[i]
		owner, e := p.g.db.Current(req.Context(), place.Login)
		if e != nil {
			return e
		}
		place.Alias, e = p.g.db.MediaAlias(req.Context(), owner, r.room, place.Entry)
		if e != nil {
			return e
		}
	}
	self, peer := find(members, r.entry), find(members, p.remote)
	if self == nil || peer == nil || self.Alias == "" || peer.Alias == "" {
		return fmt.Errorf("missing aliases")
	}
	var settings webrtc.SettingEngine
	settings.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4})
	settings.SetIncludeLoopbackCandidate(true)
	// Match deploy/livekit.yaml. Pion defaults would accept video and mask
	// a rejected m-section when we negotiate the microphone after joining.
	var mediaEngine webrtc.MediaEngine
	for _, codec := range []webrtc.RTPCodecParameters{codecs.OpusCodecParameters, codecs.RedCodecParameters} {
		if err := mediaEngine.RegisterCodec(codec, webrtc.RTPCodecTypeAudio); err != nil {
			return err
		}
	}
	pc, e := webrtc.NewAPI(webrtc.WithSettingEngine(settings), webrtc.WithMediaEngine(&mediaEngine)).NewPeerConnection(webrtc.Configuration{})
	if e != nil {
		return e
	}
	defer pc.Close()
	pc.OnTrack(func(track *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		for {
			pkt, _, e := track.ReadRTP()
			if e != nil {
				return
			}
			select {
			case p.uplink <- bytes.Clone(pkt.Payload):
			default:
			}
		}
	})
	out, e := webrtc.NewTrackLocalStaticSample(webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus, ClockRate: 48000, Channels: 2}, "TR_singer", "PA_remote|TR_singer")
	if e != nil {
		return e
	}
	if _, e = pc.AddTrack(out); e != nil {
		return e
	}
	send := func(m *livekit.SignalResponse) error {
		b, err := signalFrame(m)
		if err != nil {
			return err
		}
		if _, err = w.Write(b); err != nil {
			return err
		}
		return http.NewResponseController(w).Flush()
	}
	answer := func(offer *livekit.SessionDescription) error {
		if strings.Contains(offer.Sdp, "\nm=video ") {
			return fmt.Errorf("unexpected video section in a voice-only room")
		}
		remote, _, _ := signalling.FromProtoSessionDescription(offer)
		if e := pc.SetRemoteDescription(remote); e != nil {
			return fmt.Errorf("remote offer: %w", e)
		}
		desc, e := pc.CreateAnswer(nil)
		if e != nil {
			return e
		}
		done := webrtc.GatheringCompletePromise(pc)
		if e = pc.SetLocalDescription(desc); e != nil {
			return e
		}
		select {
		case <-done:
		case <-req.Context().Done():
			return req.Context().Err()
		}
		return send(&livekit.SignalResponse{Message: &livekit.SignalResponse_Answer{Answer: signalling.ToProtoSessionDescription(*pc.LocalDescription(), offer.Id, nil)}})
	}
	w.Header().Set("Content-Type", signalType)
	w.WriteHeader(http.StatusOK)
	join := &livekit.JoinResponse{
		Room:        &livekit.Room{Sid: "RM_fixture", Name: r.room},
		Participant: &livekit.ParticipantInfo{Sid: "PA_local", Identity: self.Alias, State: livekit.ParticipantInfo_ACTIVE},
		OtherParticipants: []*livekit.ParticipantInfo{
			{Sid: "PA_remote", Identity: peer.Alias, State: livekit.ParticipantInfo_ACTIVE, Tracks: []*livekit.TrackInfo{published("TR_singer", false)}},
			{Sid: "PA_other", Identity: hx(id()), State: livekit.ParticipantInfo_ACTIVE, Tracks: []*livekit.TrackInfo{published("TR_other", false)}},
		},
		ServerInfo: &livekit.ServerInfo{Protocol: 16},
		IceServers: []*livekit.ICEServer{{Urls: []string{"stun:unused.invalid"}}},
	}
	if e = send(&livekit.SignalResponse{Message: &livekit.SignalResponse_Join{Join: join}}); e != nil {
		return e
	}
	if p.stall == "connect" {
		return p.pause(req.Context())
	}
	if e = answer(offer); e != nil {
		return e
	}
	for {
		msg := new(livekit.SignalRequest)
		if e = readMessage(req.Body, msg); e != nil {
			return e
		}
		if !allowedSignal(msg) {
			return fmt.Errorf("unexpected request %T", msg.Message)
		}
		switch v := msg.Message.(type) {
		case *livekit.SignalRequest_Offer:
			if p.stall == "bind" {
				return p.pause(req.Context())
			}
			if e = answer(v.Offer); e != nil {
				return e
			}
		case *livekit.SignalRequest_Trickle:
			candidate, err := signalling.FromProtoTrickle(v.Trickle)
			if err != nil {
				return err
			}
			if e = pc.AddICECandidate(candidate); e != nil {
				return e
			}
		case *livekit.SignalRequest_AddTrack:
			if v.AddTrack.Cid == "" || !v.AddTrack.Muted || !v.AddTrack.DisableRed {
				return fmt.Errorf("invalid publication")
			}
			if p.stall == "publish" {
				return p.pause(req.Context())
			}
			ack := &livekit.TrackPublishedResponse{Cid: v.AddTrack.Cid, Track: published("TR_local", true)}
			if e = send(&livekit.SignalResponse{Message: &livekit.SignalResponse_TrackPublished{TrackPublished: ack}}); e != nil {
				return e
			}
		case *livekit.SignalRequest_Mute:
			select {
			case p.localMute <- v.Mute.Muted:
			default:
			}
		case *livekit.SignalRequest_Subscription:
			tracks := v.Subscription.ParticipantTracks
			if len(tracks) != 1 || tracks[0].ParticipantSid != "PA_remote" || len(tracks[0].TrackSids) != 1 || tracks[0].TrackSids[0] != "TR_singer" {
				return fmt.Errorf("subscribed beyond roster")
			}
			if v.Subscription.Subscribe {
				select {
				case p.track <- out:
				default:
				}
			}
		case *livekit.SignalRequest_Leave:
			return nil
		}
	}
}
func beginWebRTC(t *testing.T, stall string) (*admission, *rtcPeer, *roomTest, string, <-chan []byte) {
	t.Helper()
	g := gateway(t)
	a, _ := g.register(t, "Dawn", nil)
	b, _ := g.register(t, "Dusk", a)
	check(t, a.refresh(t.Context()))
	other := enterTest(t, b)
	other.liveRound(t, 1)
	ctx := t.Context()
	entry, err := a.preflight(ctx, "friends", "", true)
	check(t, err)
	m := &rtcPeer{g: g, rtc: newRTC(), remote: other.entry, failure: make(chan error, 1),
		track: make(chan *webrtc.TrackLocalStaticSample, 2), uplink: make(chan []byte, 16), localMute: make(chan bool, 4),
		stall: stall, paused: make(chan struct{}), hideLocal: stall == ""}
	down := make(chan []byte, 8)
	r := a.admission("friends", entry, m, func(name string, body any) {
		if name == "audio" {
			v := body.(obj)
			if v["peer"] == other.entry {
				select {
				case down <- bytes.Clone(v["packet"].([]byte)):
				default:
				}
			}
		}
	})
	r.start()
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = r.leave(ctx)
	})
	group := (&roomTest{admission: r}).liveRound(t, 2)
	if other.liveRound(t, 2) != group {
		t.Fatal("different rounds")
	}
	return r, m, other, group, down
}

func (p *rtcPeer) waitPaused(t *testing.T, r *admission) {
	t.Helper()
	select {
	case <-p.paused:
	case err := <-p.failure:
		t.Fatal(err)
	case <-r.ctx.Done():
		t.Fatal(context.Cause(r.ctx))
	case <-time.After(12 * time.Second):
		t.Fatalf("did not reach %s stall", p.stall)
	}
}

func TestCancelWebRTC(t *testing.T) {
	for _, stall := range []string{"connect", "publish", "bind"} {
		t.Run(stall, func(t *testing.T) {
			r, m, _, _, _ := beginWebRTC(t, stall)
			m.waitPaused(t, r)
			started := time.Now()
			check(t, r.leave(t.Context()))
			if elapsed := time.Since(started); elapsed > 2*time.Second {
				t.Fatalf("leave took %s", elapsed)
			}
		})
	}
}

func TestMicrophoneBindTimeout(t *testing.T) {
	r, m, _, _, _ := beginWebRTC(t, "bind")
	m.waitPaused(t, r)
	if r.viewData()["mediaReady"] != false {
		t.Fatal("publication acknowledgement enabled audio before the sender was bound")
	}
	select {
	case <-r.ctx.Done():
		if errorCode(context.Cause(r.ctx)) != "MEDIA_NEGOTIATION_TIMEOUT" {
			t.Fatal(context.Cause(r.ctx))
		}
	case <-time.After(13 * time.Second):
		t.Fatal("microphone negotiation did not time out")
	}
}

func TestAdmittedWebRTC(t *testing.T) {
	r, m, other, group, down := beginWebRTC(t, "")
	entry, ctx := r.entry, t.Context()
	var remote *webrtc.TrackLocalStaticSample
	timeout := time.After(20 * time.Second)
	for m.mic.Load() == nil {
		select {
		case e := <-m.failure:
			t.Fatal(e)
		case <-r.ctx.Done():
			t.Fatal(context.Cause(r.ctx))
		case <-time.After(10 * time.Millisecond):
		case <-timeout:
			t.Fatal("microphone not published")
		}
	}
	select {
	case <-m.track:
		t.Fatal("subscription before own alias")
	case <-time.After(100 * time.Millisecond):
	}
	if m.available() || r.intent(group, "mute", false) == nil {
		t.Fatal("audio enabled before own alias")
	}
	m.revealLocal()
	select {
	case e := <-m.failure:
		t.Fatal(e)
	case remote = <-m.track:
	case <-r.ctx.Done():
		t.Fatal(context.Cause(r.ctx))
	case <-timeout:
		t.Fatal("subscription missing")
	}
	check(t, r.intent(group, "mute", false))
	check(t, other.intent(group, "mute", false))
	ticker := time.NewTicker(20 * time.Millisecond)
	defer ticker.Stop()
	opus := []byte{0xf8, 0xff, 0xfe}
	heard, verified, unmuted := false, false, false
	for !heard || !verified || !unmuted {
		select {
		case <-timeout:
			t.Fatalf("timeout: bound %t, heard %t, sent %t, unmuted %t", m.available(), heard, verified, unmuted)
		case e := <-m.failure:
			t.Fatal(e)
		case <-r.ctx.Done():
			t.Fatal(context.Cause(r.ctx))
		case muted := <-m.localMute:
			unmuted = !muted
		case data := <-down:
			if !bytes.Equal(data, opus) {
				t.Fatal("damaged downlink")
			}
			heard = true
		case data := <-m.uplink:
			if len(data) != 33 || !other.openVoice(entry, webrtc.MimeTypeOpus, data, func() bool { return true }, func(d voiceDelivery, plain []byte) {
				round, until := d.source, d.until
				verified = bytes.Equal(plain, opus) && round == group && until > ticks()
			}) || !verified {
				t.Fatal("uplink wasn't bound to the verified group")
			}
		case <-ticker.C:
			if !verified {
				m.send(r, group, opus, 127)
			}
			if !heard {
				other.sealVoice(group, opus, func(b []byte) {
					check(t, remote.WriteSample(media.Sample{Data: b, Duration: 20 * time.Millisecond}))
				})
			}
		}
	}
	for {
		d := m.diagnostic(other.entry, group)
		if d["subscribed"] == true && d["verified"] == true {
			break
		}
		select {
		case <-ticker.C:
		case <-timeout:
			t.Fatal("unverified diagnostic")
		}
	}
	track := m.diagnostic(other.entry, group)["track"].(string)
	if m.diagnostic(other.entry, "retired") != nil || m.retry(other.entry, group, track) == nil {
		t.Fatal("stale sample or retry of healthy track")
	}
	check(t, r.intent(group, "listening", false))
	if m.diagnostic(other.entry, group) != nil {
		t.Fatal("listening disabled but stale measurements still visible")
	}
	check(t, r.intent(group, "listening", true))
	// A silent, subscribed track is fine. A sustained sequence of
	// unusable frames should offer a retry only on that same publication.
	for m.diagnostic(other.entry, group)["delayed"] != true {
		select {
		case <-ticker.C:
			check(t, remote.WriteSample(media.Sample{Data: make([]byte, 33), Duration: 20 * time.Millisecond}))
		case <-r.ctx.Done():
			t.Fatal(context.Cause(r.ctx))
		case <-timeout:
			t.Fatal("sustained receive failure not reported")
		}
	}
	if m.retry(other.entry, group, "replaced") == nil || m.retry(other.entry, "retired", track) == nil {
		t.Fatal("retry accepted a different publication or round")
	}
	check(t, m.retry(other.entry, group, track))
	select {
	case e := <-m.failure:
		t.Fatal(e)
	case remote = <-m.track:
	case <-r.ctx.Done():
		t.Fatal(context.Cause(r.ctx))
	case <-timeout:
		t.Fatal("retry did not subscribe again")
	}
	for m.diagnostic(other.entry, group)["verified"] != true {
		select {
		case <-ticker.C:
			other.sealVoice(group, opus, func(packet []byte) {
				check(t, remote.WriteSample(media.Sample{Data: packet, Duration: 20 * time.Millisecond}))
			})
		case <-r.ctx.Done():
			t.Fatal(context.Cause(r.ctx))
		case <-timeout:
			t.Fatal("retry lost reader ownership")
		}
	}
	check(t, r.intent(group, "mute", true))
	select {
	case e := <-m.failure:
		t.Fatal(e)
	case muted := <-m.localMute:
		if !muted {
			t.Fatal("mute not signalled")
		}
	case <-timeout:
		t.Fatal("mute timeout")
	}
	check(t, r.leave(ctx))
}

func TestReceptionBoundaries(t *testing.T) {
	a := &reception{track: &webrtc.TrackRemote{}}
	a.observe("first", 100)
	a.record(false, 200)
	a.checkDelay(200, false)
	if a.blockedSince == 0 {
		t.Fatal("missing delay start")
	}
	for now := int64(1200); now <= 3200; now += 1000 {
		a.observe("first", now)
		a.checkDelay(now, false)
	}
	if a.blockedSince != 0 {
		t.Fatal("isolated packet loss reported as permanent fault")
	}
	a.record(false, 3300)
	a.checkDelay(3300, true)
	if a.blockedSince != 0 {
		t.Fatal("muted track reported as delayed")
	}
	a.record(true, 3400)
	a.observe("next", 3500)
	if a.verified != 0 || a.rejected != 0 || a.packets != 0 {
		t.Fatal("retired track metrics survived rotation")
	}
	a.record(true, 3500)
	generation := a.generation
	a.observe("next", 6500)
	if generation == a.generation || a.verified != 0 || freshReception(6501, 6500) || freshReception(3500, 6500) {
		t.Fatal("sample gap or clock reversal retained data")
	}
}
