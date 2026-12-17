//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"io"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/livekit/protocol/livekit"
	"github.com/livekit/protocol/logger"
	"github.com/livekit/server-sdk-go/v2/signalling"
	"github.com/pion/webrtc/v4"
	"golang.org/x/net/http2"
	"google.golang.org/protobuf/proto"
)

const maxSignalSize = 256 << 10
const mediaFailure failure = "MEDIA_CONNECTION_FAILED"

// The placeholder is used only by the SDK state machine. The only request is
// made on the authenticated HTTP/2 connection owned by this admission.
type admittedSDK interface {
	ChirpTransport(context.Context, signalling.SignalTransport, func()) signalling.SignalHandler
}
type signal struct {
	r               *admission
	conn            *http2.ClientConn
	handler         signalling.SignalHandler
	ctx             context.Context
	cancel          context.CancelFunc
	opened, started atomic.Bool
	outgoing        chan []byte
	workers         sync.WaitGroup
}

func newSignal(r *admission, conn *http2.ClientConn) *signal {
	ctx, cancel := context.WithCancel(r.ctx)
	return &signal{r: r, conn: conn, ctx: ctx, cancel: cancel, outgoing: make(chan []byte, 64)}
}
func (s *signal) SetLogger(logger.Logger) {}
func (s *signal) Start()                  { s.started.Store(true) }
func (s *signal) IsStarted() bool         { return s.started.Load() && s.ctx.Err() == nil }
func (s *signal) Close()                  { s.cancel() }
func (s *signal) Reconnect(context.Context, string, string, signalling.ConnectParams, string) error {
	return mediaFailure
}

func signalFrame(msg proto.Message) ([]byte, error) {
	if msg == nil {
		return make([]byte, 4), nil
	}
	b, err := proto.Marshal(msg)
	if err != nil || len(b) < 1 || len(b) > maxSignalSize {
		return nil, invalid
	}
	return append(binary.BigEndian.AppendUint32(nil, uint32(len(b))), b...), nil
}
func readSignal(body io.Reader) (*livekit.SignalResponse, error) {
	var header [4]byte
	if _, err := io.ReadFull(body, header[:]); err != nil {
		return nil, err
	}
	n := binary.BigEndian.Uint32(header[:])
	if n == 0 || n > maxSignalSize {
		return nil, invalid
	}
	data := make([]byte, n)
	if _, err := io.ReadFull(body, data); err != nil {
		return nil, err
	}
	msg := new(livekit.SignalResponse)
	if proto.Unmarshal(data, msg) != nil || msg.Message == nil {
		return nil, invalid
	}
	return msg, nil
}
func allowedSignal(q *livekit.SignalRequest) bool {
	switch v := q.Message.(type) {
	case *livekit.SignalRequest_Offer, *livekit.SignalRequest_Trickle,
		*livekit.SignalRequest_Mute, *livekit.SignalRequest_Subscription, *livekit.SignalRequest_TrackSetting,
		*livekit.SignalRequest_Leave, *livekit.SignalRequest_SubscriptionPermission,
		*livekit.SignalRequest_Ping, *livekit.SignalRequest_PingReq, *livekit.SignalRequest_UpdateAudioTrack:
		return true
	case *livekit.SignalRequest_AddTrack:
		a := v.AddTrack
		return a != nil && a.Type == livekit.TrackType_AUDIO && a.Source == livekit.TrackSource_MICROPHONE && a.Encryption == livekit.Encryption_GCM
	}
	return false
}
func (s *signal) SendMessage(msg proto.Message) error {
	q, ok := msg.(*livekit.SignalRequest)
	if !ok || q == nil || !allowedSignal(q) {
		return invalid
	}
	if a := q.GetAddTrack(); a != nil {
		// The initial publication must be muted on the wire even if a user
		// asked to unmute while WebRTC was still connecting.
		q = proto.Clone(q).(*livekit.SignalRequest)
		q.GetAddTrack().Muted = true
		q.GetAddTrack().DisableRed = true
	}
	data, e := signalFrame(q)
	if e != nil {
		return e
	}
	if s.ctx.Err() != nil {
		return noRoom
	}
	select {
	case s.outgoing <- data:
		return nil
	case <-s.ctx.Done():
		return noRoom
	default:
		s.fail()
		return mediaFailure
	}
}
func (s *signal) fail() {
	if s.ctx.Err() == nil {
		s.r.stop(mediaFailure)
	}
	s.cancel()
}
func (s *signal) write(w *io.PipeWriter) {
	defer w.Close()
	for {
		select {
		case <-s.ctx.Done():
			return
		case b := <-s.outgoing:
			limit := time.AfterFunc(5*time.Second, s.fail)
			_, e := w.Write(b)
			limit.Stop()
			if e != nil {
				s.fail()
				return
			}
		}
	}
}
func (s *signal) read(body io.ReadCloser) {
	defer body.Close()
	defer s.fail()
	for s.ctx.Err() == nil {
		m, e := readSignal(body)
		if e != nil {
			return
		}
		switch v := m.Message.(type) {
		case *livekit.SignalResponse_RoomMoved, *livekit.SignalResponse_Reconnect, *livekit.SignalResponse_Join, *livekit.SignalResponse_Offer, *livekit.SignalResponse_Leave:
			return
		case *livekit.SignalResponse_RefreshToken:
			continue
		case *livekit.SignalResponse_Mute:
			if !v.Mute.GetMuted() {
				continue
			}
			if s.r.intent("", "forceMute", true) != nil {
				return
			}
			s.r.publish()
			s.r.wakePermit()
		}
		if s.handler.HandleMessage(m) != nil {
			return
		}
	}
}
func (s *signal) Join(ctx context.Context, _, _ string, params signalling.ConnectParams, tracks []*livekit.AddTrackRequest, offer webrtc.SessionDescription) error {
	if !s.opened.CompareAndSwap(false, true) || len(tracks) != 0 || params.AutoSubscribe || !params.UseSinglePeerConnection || params.Reconnect {
		return invalid
	}
	success := false
	defer func() {
		if !success {
			s.cancel()
		}
	}()
	var msg proto.Message
	if offer.SDP != "" {
		if offer.Type != webrtc.SDPTypeOffer || strings.TrimSpace(offer.SDP) == "" {
			return invalid
		}
		msg = &livekit.SessionDescription{Type: "offer", Sdp: offer.SDP}
	}
	frame, e := signalFrame(msg)
	if e != nil {
		return e
	}
	unlink := context.AfterFunc(ctx, s.cancel)
	defer unlink()
	reader, writer := io.Pipe()
	context.AfterFunc(s.ctx, func() { reader.Close(); writer.Close() })
	req, e := http.NewRequestWithContext(s.ctx, "POST", s.r.l.t.site.Origin+"/room/signal", io.MultiReader(bytes.NewReader(frame), reader))
	if e != nil {
		return invalid
	}
	req.Header.Set("Content-Type", signalType)
	req.Header.Set("Chirp-Room", s.r.room)
	req.Header.Set("Chirp-Entry", s.r.entry)
	s.workers.Go(func() { s.write(writer) })
	res, e := s.conn.RoundTrip(req)
	if e != nil {
		return mediaFailure
	}
	defer func() {
		if !success {
			res.Body.Close()
		}
	}()
	if res.StatusCode != 200 || res.Header.Get("Content-Type") != signalType {
		return mediaFailure
	}
	first, e := readSignal(res.Body)
	if e != nil {
		return mediaFailure
	}
	j := first.GetJoin()
	if j == nil || j.GetAlternativeUrl() != "" || j.GetRoom().GetName() != s.r.room || key(j.GetParticipant().GetIdentity()) == nil || j.GetParticipant().GetSid() == "" || j.SubscriberPrimary {
		return invalid
	}
	j.IceServers = nil
	j.ClientConfiguration = nil
	if s.handler.HandleMessage(first) != nil || !s.IsStarted() || !unlink() || ctx.Err() != nil {
		return mediaFailure
	}
	success = true
	s.workers.Go(func() { s.read(res.Body) })
	return nil
}
