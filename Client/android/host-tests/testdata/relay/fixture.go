// Package httpapi adds a loopback-only WebSocket peer to the disposable Android
// protocol test binary. The production Go module never imports this folder.
package httpapi

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"

	"github.com/gorilla/websocket"
	"github.com/livekit/protocol/livekit"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"google.golang.org/protobuf/proto"
)

type androidRoomService struct {
	livekit.RoomService
	once sync.Once
}

func (s *androidRoomService) RemoveParticipant(_ context.Context, req *livekit.RoomParticipantIdentity) (*livekit.RemoveParticipantResponse, error) {
	if !store.ValidRoomID(req.Room) || !store.ValidEntryID(req.Identity) {
		return nil, errors.New("expected a valid room and media alias")
	}
	s.once.Do(func() { fmt.Fprintln(os.Stderr, "PASS gateway issued media cleanup for an admitted alias") })
	return &livekit.RemoveParticipantResponse{}, nil
}

// One listener for the lifetime of the child process. Only support media cleanup
// and the small signal samples from Signal.kt. No WebRTC or media is simulated.
var androidPeer = startAndroidPeer()
var androidSignalURL = "ws" + strings.TrimPrefix(androidPeer.URL, "http") + "/rtc/v1"

func startAndroidPeer() *httptest.Server {
	mux := http.NewServeMux()
	service := livekit.NewRoomServiceServer(&androidRoomService{})
	mux.Handle(livekit.RoomServicePathPrefix+"RemoveParticipant", service)
	mux.HandleFunc("/rtc/v1", func(w http.ResponseWriter, r *http.Request) {
		encoded, err := base64.URLEncoding.DecodeString(r.URL.Query().Get("join_request"))
		var envelope livekit.WrappedJoinRequest
		var join livekit.JoinRequest
		if err != nil || r.URL.Path != "/rtc/v1" || proto.Unmarshal(encoded, &envelope) != nil ||
			proto.Unmarshal(envelope.JoinRequest, &join) != nil || join.GetClientInfo().GetProtocol() != 16 ||
			join.ConnectionSettings == nil || join.ConnectionSettings.AutoSubscribe {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		offer := join.PublisherOffer
		if offer != nil && !proto.Equal(offer, &livekit.SessionDescription{Type: "offer", Sdp: "v=0\r\n", Id: 7}) {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		upgrader := websocket.Upgrader{}
		peer, err := upgrader.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		defer peer.Close()
		peer.SetReadLimit(1024)
		for {
			kind, data, err := peer.ReadMessage()
			var req livekit.SignalRequest
			if err != nil || kind != websocket.BinaryMessage || proto.Unmarshal(data, &req) != nil ||
				req.GetPing() < 1 || req.GetPing() > 100 {
				return
			}
			reply := &livekit.SignalResponse{Message: &livekit.SignalResponse_Pong{Pong: req.GetPing() + int64(offer.GetId())}}
			wire, err := proto.Marshal(reply)
			if err != nil || peer.WriteMessage(websocket.BinaryMessage, wire) != nil {
				return
			}
		}
	})
	return httptest.NewServer(mux)
}
