package httpapi

import (
	"context"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"io"
	"net/http"
	"strings"
	"time"

	"github.com/gorilla/websocket"
	"github.com/livekit/protocol/livekit"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"google.golang.org/protobuf/proto"
)

const (
	signalType    = "application/vnd.chirp.signal"
	maxSignalSize = 256 << 10
)

func readSignalFrame(r io.Reader) ([]byte, error) {
	var size [4]byte
	if _, err := io.ReadFull(r, size[:]); err != nil {
		return nil, err
	}
	n := binary.BigEndian.Uint32(size[:])
	if n > maxSignalSize {
		return nil, errors.New("signal frame too large")
	}
	frame := make([]byte, n)
	_, err := io.ReadFull(r, frame)
	return frame, err
}

// The first frame carries only the SDK's early SessionDescription. A zero length
// means it will negotiate after JOIN. Never forward a caller-supplied join URL,
// identity, capabilities, initial publications or resume state. The encoded
// query contains SDP and must stay out of logs.
func signalJoin(frame []byte) (string, error) {
	join := &livekit.JoinRequest{
		// Match the signal protocol implemented by the pinned Swift SDK.
		ClientInfo:         &livekit.ClientInfo{Protocol: 16},
		ConnectionSettings: &livekit.ConnectionSettings{AutoSubscribe: false},
	}
	if len(frame) != 0 {
		var offer livekit.SessionDescription
		if proto.Unmarshal(frame, &offer) != nil || offer.Type != "offer" || strings.TrimSpace(offer.Sdp) == "" ||
			len(offer.MidToTrackId) != 0 || len(offer.ProtoReflect().GetUnknown()) != 0 {
			return "", errors.New("invalid initial offer")
		}
		join.PublisherOffer = &livekit.SessionDescription{Type: "offer", Sdp: offer.Sdp, Id: offer.Id}
	}
	data, err := proto.Marshal(join)
	if err != nil {
		return "", err
	}
	wrapped, err := proto.Marshal(&livekit.WrappedJoinRequest{JoinRequest: data})
	if err != nil {
		return "", err
	}
	return base64.URLEncoding.EncodeToString(wrapped), nil
}

func (t *Tunnel) proxySignal(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("Content-Type") != signalType {
		w.WriteHeader(415)
		return
	}
	t.mu.Lock()
	session, login := t.session, t.login
	t.mu.Unlock()
	s := t.server
	if session == nil || session.Err() != nil || !time.Now().Before(s.keys.Certificate.Leaf.NotAfter) || s.store.CurrentGeneration(r.Context(), s.keys.Instance.Generation) != nil {
		w.WriteHeader(403)
		return
	}
	m, err := s.store.Current(r.Context(), login)
	if err != nil {
		w.WriteHeader(403)
		return
	}
	room, entry := r.Header.Get("Chirp-Room"), r.Header.Get("Chirp-Entry")
	if !store.ValidRoomID(room) || !store.ValidEntryID(entry) {
		w.WriteHeader(400)
		return
	}
	ctx, cancel, err := s.store.WatchSession(r.Context(), m, room, entry)
	if err != nil {
		w.WriteHeader(403)
		return
	}
	defer cancel()
	defer interruptStream(ctx, w)()
	// The client sends the initial frame before waiting for response headers.
	// Bound this wait even when the admission stays live.
	timer := time.AfterFunc(5*time.Second, func() { _ = r.Body.Close() })
	first, err := readSignalFrame(r.Body)
	if !timer.Stop() || err != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	join, err := signalJoin(first)
	if err != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	if _, err = s.store.StreamAdmission(ctx, m, room, entry); err != nil {
		w.WriteHeader(http.StatusForbidden)
		return
	}
	alias, err := s.store.MediaAlias(ctx, m, room, entry)
	if err != nil {
		w.WriteHeader(403)
		return
	}
	jwt, err := s.issuer.Issue(room, alias)
	if err != nil {
		w.WriteHeader(500)
		return
	}
	dial := websocket.Dialer{HandshakeTimeout: 5 * time.Second}
	ws, resp, err := dial.DialContext(ctx, s.signalURL+"?join_request="+join, http.Header{"Authorization": {"Bearer " + jwt}})
	if resp != nil {
		defer resp.Body.Close()
	}
	if err != nil {
		w.WriteHeader(502)
		return
	}
	if _, err = s.store.StreamAdmission(ctx, m, room, entry); err != nil {
		ws.Close()
		w.WriteHeader(http.StatusForbidden)
		return
	}
	ws.SetReadLimit(maxSignalSize)
	w.Header().Set("Content-Type", signalType)
	ctl := http.NewResponseController(w)
	w.WriteHeader(200)
	if err = ctl.Flush(); err != nil {
		ws.Close()
		return
	}
	pump, stop := context.WithCancel(ctx)
	interrupt := context.AfterFunc(pump, func() { ws.Close(); _ = r.Body.Close() })
	defer interrupt()
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer stop()
		for {
			data, err := readSignalFrame(r.Body)
			if err != nil || len(data) == 0 {
				return
			}
			var req livekit.SignalRequest
			if proto.Unmarshal(data, &req) != nil || !mediaSignal(&req) {
				return
			}
			if _, err := s.store.StreamAdmission(ctx, m, room, entry); err != nil {
				return
			}
			if ws.SetWriteDeadline(time.Now().Add(5*time.Second)) != nil || ws.WriteMessage(websocket.BinaryMessage, data) != nil {
				return
			}
		}
	}()
	defer func() { stop(); ws.Close(); _ = r.Body.Close(); <-done }()
	for {
		kind, data, err := ws.ReadMessage()
		if err != nil || kind != websocket.BinaryMessage {
			return
		}
		var sig livekit.SignalResponse
		if proto.Unmarshal(data, &sig) != nil || sig.Message == nil {
			return
		}
		switch sig.Message.(type) {
		case *livekit.SignalResponse_RefreshToken:
			continue
		case *livekit.SignalResponse_RoomMoved, *livekit.SignalResponse_Reconnect:
			// The destination and reconnect token belong to a different room.
			return
		}
		if sig.GetJoin().GetAlternativeUrl() != "" || sig.GetLeave().GetRegions() != nil {
			return
		}
		if _, err = s.store.StreamAdmission(ctx, m, room, entry); err != nil {
			return
		}
		if _, err = w.Write(binary.BigEndian.AppendUint32(nil, uint32(len(data)))); err != nil {
			return
		}
		if _, err = w.Write(data); err != nil || ctl.Flush() != nil {
			return
		}
	}
}

// Only microphone WebRTC negotiation traverses this connection. Blob storage,
// data tracks, metadata changes and SFU debug controls have no V6 room role.
func mediaSignal(req *livekit.SignalRequest) bool {
	switch v := req.Message.(type) {
	case *livekit.SignalRequest_Offer, *livekit.SignalRequest_Trickle,
		*livekit.SignalRequest_Mute, *livekit.SignalRequest_Subscription, *livekit.SignalRequest_TrackSetting,
		*livekit.SignalRequest_Leave, *livekit.SignalRequest_SubscriptionPermission,
		*livekit.SignalRequest_Ping, *livekit.SignalRequest_PingReq, *livekit.SignalRequest_UpdateAudioTrack:
		return true
	case *livekit.SignalRequest_AddTrack:
		return v.AddTrack != nil && v.AddTrack.Type == livekit.TrackType_AUDIO && v.AddTrack.Source == livekit.TrackSource_MICROPHONE && v.AddTrack.Encryption == livekit.Encryption_GCM
	default:
		return false
	}
}
