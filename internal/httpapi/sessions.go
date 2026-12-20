package httpapi

import (
	"bytes"
	"context"
	"net/http"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type roomAccess struct {
	VoiceProfile string `cbor:"voice_profile,omitempty"`
	Room         string `cbor:"room"`
	Entry        string `cbor:"entry_id,omitempty"`
	Password     string `cbor:"password,omitempty"`
}

type LobbyState struct {
	Profile     store.MemberProfile     `cbor:"profile"`
	Rooms       []store.LobbyRoom       `cbor:"rooms"`
	Maintenance store.MaintenanceWindow `cbor:"maintenance"`
	Invitations []FriendInvitation      `cbor:"invitations"`
}

func (s *Server) lobbyState(ctx context.Context, m store.Member) (LobbyState, error) {
	// An administrator can reset the signed-in member's nickname even when
	// they are outside a room. Deliver that change with the directory event.
	profile, err := s.store.MemberProfile(ctx, m.ID)
	if err != nil {
		return LobbyState{}, err
	}
	rooms, err := s.store.LobbyRooms(ctx, m.LoginID)
	if err != nil {
		return LobbyState{}, err
	}
	window, err := s.store.Maintenance(ctx)
	if err != nil {
		return LobbyState{}, err
	}
	return LobbyState{Profile: profile, Rooms: rooms, Maintenance: window, Invitations: s.sas.incoming(m)}, nil
}

func (t *Tunnel) lobbyEvents(w http.ResponseWriter, r *http.Request, login string, session context.Context, wire []byte) {
	s := t.server
	if httprequest.Decode(wire, &struct{}{}) != nil {
		w.WriteHeader(400)
		return
	}
	if session == nil || session.Err() != nil || !time.Now().Before(s.keys.Certificate.Leaf.NotAfter) || s.store.CurrentGeneration(r.Context(), s.keys.Instance.Generation) != nil {
		w.WriteHeader(403)
		return
	}
	m, err := s.store.Current(r.Context(), login)
	if err != nil {
		w.WriteHeader(403)
		return
	}
	ctx, cancel, err := s.store.WatchSession(r.Context(), m, "", "")
	if err != nil {
		w.WriteHeader(403)
		return
	}
	defer cancel()
	defer interruptStream(ctx, w)()
	if !startEvents(w) {
		return
	}
	ticker := time.NewTicker(store.RecheckInterval)
	defer ticker.Stop()
	incoming, unsubscribe := s.sas.watchIncoming(m.ID)
	defer unsubscribe()
	for {
		if !time.Now().Before(s.keys.Certificate.Leaf.NotAfter) || s.store.CurrentGeneration(ctx, s.keys.Instance.Generation) != nil {
			return
		}
		changed := s.store.Changes().State()
		state, err := s.lobbyState(ctx, m)
		if err != nil {
			return
		}
		if !writeEvent(w, state) {
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-changed:
		case <-incoming:
		case <-ticker.C:
		}
	}
}

func (s *Server) roomAction(ctx context.Context, m store.Member, path string, wire []byte) (any, error) {
	var q roomAccess
	if err := httprequest.Decode(wire, &q); err != nil {
		return nil, err
	}
	if !store.ValidRoomID(q.Room) {
		return nil, store.ErrInvalid
	}
	if (path == "/room/preflight" || path == "/room/reserve") && q.VoiceProfile != group.VoiceProfile {
		return nil, store.ErrInvalid
	}
	if path == "/room/preflight" || path == "/room/heartbeat" {
		if err := s.groups.Sync(ctx, q.Room); err != nil {
			return nil, err
		}
	}
	switch path {
	case "/room/preflight":
		_, err := s.store.Preflight(ctx, m, q.Room, q.Password)
		return nil, err
	case "/room/reserve":
		rev, err := s.store.CheckRoomPassword(ctx, q.Room, q.Password)
		if err != nil {
			return nil, err
		}
		return s.groups.Reserve(ctx, m, q.Room, rev)
	case "/room/heartbeat":
		return nil, s.store.Heartbeat(ctx, m, q.Room, q.Entry)
	case "/room/leave":
		if !store.ValidEntryID(q.Entry) {
			return nil, store.ErrInvalid
		}
		released, err := s.store.Leave(ctx, m, q.Room, q.Entry)
		return map[string]string{"entry_id": q.Entry, "released": released}, err
	}
	return nil, store.ErrNotFound
}

func (t *Tunnel) roomEvents(w http.ResponseWriter, r *http.Request, login string, session context.Context, wire []byte) {
	s := t.server
	var q struct {
		Room     string `cbor:"room"`
		Entry    string `cbor:"entry_id"`
		Platform string `cbor:"platform,omitempty"`
	}
	if httprequest.Decode(wire, &q) != nil || !store.ValidRoomID(q.Room) || !store.ValidEntryID(q.Entry) {
		w.WriteHeader(400)
		return
	}
	if session == nil || session.Err() != nil || !time.Now().Before(s.keys.Certificate.Leaf.NotAfter) || s.store.CurrentGeneration(r.Context(), s.keys.Instance.Generation) != nil {
		w.WriteHeader(403)
		return
	}
	m, err := s.store.Current(r.Context(), login)
	if err != nil {
		w.WriteHeader(403)
		return
	}
	ctx, cancel, err := s.store.WatchCandidate(r.Context(), m, q.Room, q.Entry)
	if err != nil {
		w.WriteHeader(403)
		return
	}
	defer cancel()
	defer interruptStream(ctx, w)()
	stream, err := s.groups.Subscribe(
		ctx,
		m,
		q.Room,
		q.Entry,
		q.Platform,
	)
	if err != nil {
		w.WriteHeader(409)
		return
	}
	defer s.groups.Unsubscribe(stream)
	end, err := s.attachments.connect(ctx, store.AdmissionIdentity(m, q.Entry))
	if err != nil {
		w.WriteHeader(500)
		return
	}
	defer end()
	if !startEvents(w) {
		return
	}
	for {
		event, err := s.groups.Next(ctx, stream)
		if err != nil {
			return
		}
		if event.RotateInit != nil {
			// Never downgrade a revoked decision to an empty grant. SQL and
			// lock waits count against both absolute delivery deadlines.
			owner, err := s.store.Current(ctx, login)
			if err != nil || owner.ID != m.ID || !bytes.Equal(owner.Device, m.Device) ||
				s.store.CurrentGeneration(ctx, s.keys.Instance.Generation) != nil {
				return
			}
			t.mu.Lock()
			valid := !t.closed && t.login == login && t.session == session
			t.mu.Unlock()
			if !valid || !s.groups.RecheckRotation(ctx, stream, &event) ||
				session.Err() != nil || ctx.Err() != nil || !time.Now().Before(s.keys.Certificate.Leaf.NotAfter) {
				return
			}
		}
		if !writeEvent(w, event) {
			return
		}
	}
}
