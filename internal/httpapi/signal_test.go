package httpapi

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/base64"
	"encoding/binary"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
	"github.com/livekit/protocol/auth"
	"github.com/livekit/protocol/livekit"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"google.golang.org/protobuf/proto"
)

func TestSignalProxyPinsUpstreamGrantAndRevokesOpenStream(t *testing.T) {
	ctx := t.Context()
	dir := t.TempDir()
	db, err := store.Open(ctx, filepath.Join(dir, "db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err = authorization.Init(ctx, db, "https://fixture.test:443", filepath.Join(dir, "offline"), []byte("strong test password")); err != nil {
		t.Fatal(err)
	}
	keys, err := authorization.Load(ctx, db)
	if err != nil {
		t.Fatal(err)
	}
	s, err := New(db, keys, slog.Default())
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	// Install a currently authenticated login directly for this transport test.
	// The tunnel integration separately exercises the real exporter challenge.
	raw, err := sql.Open("sqlite", db.Path())
	if err != nil {
		t.Fatal(err)
	}
	defer raw.Close()
	m := store.Member{ID: strings.Repeat("a", 64), LoginID: "private-login", Device: bytes.Repeat([]byte{1}, 32)}
	if _, err = raw.Exec("INSERT INTO members(id,root,display_name,display_name_key,active) VALUES(?,zeroblob(2592),'private-name','private-name',1)", m.ID); err != nil {
		t.Fatal(err)
	}
	if _, err = raw.Exec("INSERT INTO devices(member_id,id,cert,login_key) VALUES(?,?,x'01',zeroblob(1568))", m.ID, m.Device); err != nil {
		t.Fatal(err)
	}
	if _, err = raw.Exec("UPDATE members SET login_id=?,login_device=? WHERE id=?", m.LoginID, m.Device, m.ID); err != nil {
		t.Fatal(err)
	}
	entry, err := db.Reserve(ctx, m, "friends", 0)
	if err != nil {
		t.Fatal(err)
	}
	tun := s.Open(make([]byte, 48))
	defer tun.Close()
	declareProfile(t, tun)
	session, cancel := context.WithCancel(ctx)
	defer cancel()
	tun.replaceLogin(m.LoginID, session, cancel)
	handler := httptest.NewUnstartedServer(tun)
	handler.EnableHTTP2 = true
	handler.StartTLS()
	defer handler.Close()
	open := func(contentType string, body io.Reader) *http.Response {
		req, err := http.NewRequestWithContext(ctx, "POST", handler.URL+"/room/signal", body)
		if err != nil {
			t.Fatal(err)
		}
		req.Header.Set("Content-Type", contentType)
		req.Header.Set("Chirp-Room", "friends")
		req.Header.Set("Chirp-Entry", entry)
		req.Header.Set("Authorization", "Bearer caller-token")
		resp, err := handler.Client().Do(req)
		if err != nil {
			t.Fatal(err)
		}
		return resp
	}
	resp := open(signalType, nil)
	resp.Body.Close()
	if resp.StatusCode != 403 {
		t.Fatal("reservation could open signaling")
	}
	roster, err := db.Places(ctx, "friends")
	if err != nil {
		t.Fatal(err)
	}
	if err = db.AdmitRound(ctx, "friends", roster, time.Now().Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	// The old client waits for response headers before sending any frames.
	// Reject that handshake even for a fully admitted member.
	resp = open("application/octet-stream", nil)
	resp.Body.Close()
	if resp.StatusCode != http.StatusUnsupportedMediaType {
		t.Fatal("legacy signal handshake was not rejected")
	}
	for _, body := range [][]byte{nil, {0, 0, 0, 1}, {0, 0, 0, 1, 0xff}, {0, 4, 0, 1}} {
		rejected := open(signalType, bytes.NewReader(body))
		rejected.Body.Close()
		if rejected.StatusCode != http.StatusBadRequest {
			t.Fatalf("invalid opening frame returned %d", rejected.StatusCode)
		}
	}
	offer := &livekit.SessionDescription{Type: "offer", Sdp: "v=0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n", Id: 7}
	first, err := proto.Marshal(offer)
	if err != nil {
		t.Fatal(err)
	}
	up := websocket.Upgrader{}
	closed := make(chan struct{})
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer close(closed)
		token, err := auth.ParseAPIToken(strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer "))
		if err != nil {
			t.Error("upstream JWT missing")
			w.WriteHeader(403)
			return
		}
		claims, grant, err := token.Verify(s.issuer.APISecret)
		if err != nil {
			t.Error("wrong upstream JWT issuer")
			w.WriteHeader(403)
			return
		}
		if r.URL.Path != "/rtc/v1" || r.URL.RawQuery != "join_request="+r.URL.Query().Get("join_request") || !validSignalJoin(r.URL.Query().Get("join_request"), offer) {
			t.Error("unexpected single-connection join")
			w.WriteHeader(400)
			return
		}
		if r.Header.Get("Chirp-Entry") != "" || r.Header.Get("Chirp-Room") != "" || token.Identity() == entry || token.Identity() == m.ID || len(token.Identity()) != 64 || grant.Name != "" || grant.Video == nil || grant.Video.Room != "friends" || !grant.Video.RoomJoin || grant.Video.GetCanPublishData() || grant.Video.GetCanUpdateOwnMetadata() || time.Until(claims.ExpiresAt.Time) > time.Minute {
			t.Error("unexpected LiveKit grant or forwarded identity")
			w.WriteHeader(403)
			return
		}
		ws, err := up.Upgrade(w, r, nil)
		if err != nil {
			t.Error(err)
			return
		}
		defer ws.Close()
		kind, b, err := ws.ReadMessage()
		if err != nil {
			t.Error(err)
			return
		}
		var sig livekit.SignalRequest
		if kind != websocket.BinaryMessage || proto.Unmarshal(b, &sig) != nil || sig.GetPing() != 7 {
			t.Error("signal framing")
			return
		}
		for _, msg := range []*livekit.SignalResponse{{Message: &livekit.SignalResponse_RefreshToken{RefreshToken: "private-token"}}, {Message: &livekit.SignalResponse_Pong{Pong: 7}}} {
			b, err := proto.Marshal(msg)
			if err != nil || ws.WriteMessage(websocket.BinaryMessage, b) != nil {
				t.Error("upstream reply")
				return
			}
		}
		_, _, _ = ws.ReadMessage()
	}))
	defer upstream.Close()
	s.signalURL = "ws" + strings.TrimPrefix(upstream.URL, "http") + "/rtc/v1"
	reader, writer := io.Pipe()
	defer reader.Close()
	defer writer.Close()
	go func() {
		_, _ = writer.Write(append(binary.BigEndian.AppendUint32(nil, uint32(len(first))), first...))
	}()
	resp = open(signalType, reader)
	defer resp.Body.Close()
	if resp.StatusCode != 200 || resp.Header.Get("Content-Type") != signalType {
		t.Fatal(resp.Status)
	}
	ping, err := proto.Marshal(&livekit.SignalRequest{Message: &livekit.SignalRequest_Ping{Ping: 7}})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = writer.Write(append(binary.BigEndian.AppendUint32(nil, uint32(len(ping))), ping...)); err != nil {
		t.Fatal(err)
	}
	var size uint32
	if err = binary.Read(resp.Body, binary.BigEndian, &size); err != nil || size > 256 {
		t.Fatal("signal header", err)
	}
	frame := make([]byte, size)
	if _, err = io.ReadFull(resp.Body, frame); err != nil {
		t.Fatal(err)
	}
	var pong livekit.SignalResponse
	if proto.Unmarshal(frame, &pong) != nil || pong.GetPong() != 7 {
		t.Fatal("unexpected reply or refreshed JWT reached client")
	}
	if _, err = db.Leave(ctx, m, "friends", entry); err != nil {
		t.Fatal(err)
	}
	select {
	case <-closed:
	case <-time.After(time.Second):
		t.Fatal("revoked upstream remained open")
	}
	resp = open(signalType, nil)
	resp.Body.Close()
	if resp.StatusCode != 403 {
		t.Fatal("stale signaling entry accepted")
	}
}

func TestSignalProxyRestrictsClientMessages(t *testing.T) {
	for _, r := range []*livekit.SignalRequest{
		{Message: &livekit.SignalRequest_SyncState{}},
		{Message: &livekit.SignalRequest_AddTrack{AddTrack: &livekit.AddTrackRequest{Type: livekit.TrackType_AUDIO, Source: livekit.TrackSource_MICROPHONE}}},
		{Message: &livekit.SignalRequest_StoreDataBlobRequest{}},
		{Message: &livekit.SignalRequest_PublishDataTrackRequest{}},
		{Message: &livekit.SignalRequest_UpdateMetadata{}},
		{Message: &livekit.SignalRequest_Simulate{}},
		{Message: &livekit.SignalRequest_AddTrack{AddTrack: &livekit.AddTrackRequest{Type: livekit.TrackType_VIDEO, Source: livekit.TrackSource_CAMERA}}},
	} {
		if mediaSignal(r) {
			t.Fatalf("unexpected forwarding of %T", r.Message)
		}
	}
	if !mediaSignal(&livekit.SignalRequest{Message: &livekit.SignalRequest_AddTrack{AddTrack: &livekit.AddTrackRequest{Type: livekit.TrackType_AUDIO, Source: livekit.TrackSource_MICROPHONE, Encryption: livekit.Encryption_GCM}}}) {
		t.Fatal("rejected microphone negotiation")
	}
}

// Compare the whole join so new fields cannot silently disclose device or
// account metadata or turn on automatic subscriptions.
func validSignalJoin(encoded string, offer *livekit.SessionDescription) bool {
	b, err := base64.URLEncoding.DecodeString(encoded)
	var wrapped livekit.WrappedJoinRequest
	var join livekit.JoinRequest
	return err == nil && proto.Unmarshal(b, &wrapped) == nil && wrapped.Compression == livekit.WrappedJoinRequest_NONE &&
		proto.Unmarshal(wrapped.JoinRequest, &join) == nil && proto.Equal(&join, &livekit.JoinRequest{
		ClientInfo: &livekit.ClientInfo{Protocol: 16}, ConnectionSettings: &livekit.ConnectionSettings{}, PublisherOffer: offer,
	})
}

func TestSignalJoinWithoutEarlyOfferAndRejectedFields(t *testing.T) {
	encoded, err := signalJoin(nil)
	if err != nil || !validSignalJoin(encoded, nil) {
		t.Fatal("missing manual single-connection join without early offer")
	}
	for _, msg := range []proto.Message{
		&livekit.SessionDescription{Type: "answer", Sdp: "v=0"},
		&livekit.SessionDescription{Type: "offer"},
		&livekit.SessionDescription{Type: "offer", Sdp: "v=0", MidToTrackId: map[string]string{"0": "track"}},
		&livekit.JoinRequest{Metadata: "not forwarded", Reconnect: true, AddTrackRequests: []*livekit.AddTrackRequest{{}}},
	} {
		b, err := proto.Marshal(msg)
		if err != nil {
			t.Fatal(err)
		}
		if _, err = signalJoin(b); err == nil {
			t.Error("accepted unexpected initial fields")
		}
	}
	b, err := proto.Marshal(&livekit.SessionDescription{Type: "offer", Sdp: "v=0"})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = signalJoin(append(b, 0x78, 0x01)); err == nil {
		t.Error("accepted unknown offer field")
	}
}
