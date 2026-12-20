package httpapi

import (
	"bytes"
	"context"
	"crypto/x509"
	"database/sql"
	"encoding/hex"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"testing"
	"testing/synctest"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/config"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/testdb"
)

// Real SQLite, HTTP handlers and coordinator, with a controllable clock for
// progress deadlines. SQLite's independent heartbeat is exercised separately.
type waitingClient struct {
	t      *testing.T
	tunnel *Tunnel
	m      store.Member
	entry  string
	stream *group.Stream
}

func waitOK(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func waitingClients(t *testing.T, idle, build time.Duration) (*waitingClient, *waitingClient) {
	t.Helper()
	people := roomClients(t, idle, build, 2)
	return people[0], people[1]
}

func roomClients(t *testing.T, idle, build time.Duration, count int) []*waitingClient {
	t.Helper()
	ctx := t.Context()
	db, err := store.Open(ctx, testdb.Path(t))
	waitOK(t, err)
	t.Cleanup(func() { db.Close() })
	raw, err := sql.Open("sqlite", db.Path())
	waitOK(t, err)
	defer raw.Close()
	keys := &authorization.Server{Instance: store.Instance{Generation: 1, Root: make([]byte, 2592)}}
	keys.Certificate.Leaf = &x509.Certificate{NotAfter: time.Now().Add(time.Hour)}
	waitOK(t, db.Publish(ctx, keys.Instance))
	s := &Server{store: db, keys: keys, logger: slog.New(slog.DiscardHandler), groups: group.New(db, config.RoomTimeouts{Idle: idle, Build: build})}
	client := func(n byte) *waitingClient {
		m := store.Member{
			ID: hex.EncodeToString(bytes.Repeat([]byte{n}, 32)), LoginID: string('a' + n), Device: bytes.Repeat([]byte{n + 2}, 32),
		}
		_, err := raw.ExecContext(ctx, `
			INSERT INTO members(id,root,display_name,display_name_key,active) VALUES(?1,randomblob(2592),?3,?3,1);
			INSERT INTO devices(member_id,id,cert,login_key) VALUES(?1,?2,?2,randomblob(1568));
			UPDATE members SET login_id=?3,login_device=?2 WHERE id=?1;
		`, m.ID, m.Device, m.LoginID)
		waitOK(t, err)
		tunnel := s.Open(nil)
		t.Cleanup(func() { tunnel.Close() })
		declareProfile(t, tunnel)
		session, cancel := context.WithCancel(ctx)
		tunnel.replaceLogin(m.LoginID, session, cancel)
		return &waitingClient{t: t, tunnel: tunnel, m: m}
	}
	people := make([]*waitingClient, count)
	for i := range people {
		people[i] = client(byte(i + 1))
	}
	return people
}

func (p *waitingClient) post(path string, q any, want int) []byte {
	p.t.Helper()
	wire, err := httprequest.Encode(q)
	waitOK(p.t, err)
	req := httptest.NewRequestWithContext(p.t.Context(), http.MethodPost, path, bytes.NewReader(wire))
	req.Header.Set("Content-Type", "application/cbor")
	w := httptest.NewRecorder()
	p.tunnel.ServeHTTP(w, req)
	if w.Code != want {
		p.t.Fatalf("%s returned %d, want %d", path, w.Code, want)
	}
	return w.Body.Bytes()
}

func TestRoomVoiceProfile(t *testing.T) {
	for _, op := range []string{"preflight", "reserve"} {
		t.Run(op, func(t *testing.T) {
			p := roomClients(t, time.Minute, time.Minute, 1)[0]
			path := "/room/" + op
			p.post(path, roomAccess{Room: "friends"}, 400)
			p.post(path, roomAccess{Room: "friends", VoiceProfile: "chirp-voice-tree-v1"}, 400)
			p.post(path, roomAccess{Room: "friends", VoiceProfile: "chirp-voice-tree-v2"}, 200)
		})
	}
}

func (p *waitingClient) reserve(subscribe bool) {
	p.t.Helper()
	q := roomAccess{Room: "friends", VoiceProfile: group.VoiceProfile}
	waitOK(p.t, httprequest.Decode(p.post("/room/reserve", q, 200), &p.entry))
	if subscribe {
		h := p.tunnel.server.groups
		stream, err := h.Subscribe(p.t.Context(), p.m, "friends", p.entry, "windows")
		waitOK(p.t, err)
		p.stream = stream
		p.t.Cleanup(func() { h.Unsubscribe(stream) })
	}
}

func (p *waitingClient) heartbeat(want int) {
	p.t.Helper()
	p.post("/room/heartbeat", roomAccess{Room: "friends", Entry: p.entry}, want)
}

func (p *waitingClient) op(op string, q group.Request, want int) []byte {
	p.t.Helper()
	q.Room, q.Entry = "friends", p.entry
	if op == "permit" {
		n := 0
		if q.AudioBoxes != nil {
			n = len(*q.AudioBoxes)
		}
		return p.withBoxes(op, q, permitBoxes(p.m.Device[0], n), want)
	}
	return p.post("/room/group/"+op, q, want)
}

func (p *waitingClient) withBoxes(op string, q group.Request, boxes [][]byte, want int) []byte {
	p.t.Helper()
	q.Room, q.Entry = "friends", p.entry
	return p.post("/room/group/"+op, group.ReportRequest{Request: q, TrustBoxes: boxes}, want)
}

func permitBoxes(marker byte, count int) [][]byte {
	boxes := make([][]byte, count)
	for i := range boxes {
		boxes[i] = make([]byte, 42)
		boxes[i][7], boxes[i][8], boxes[i][9] = 1, marker, byte(i)
	}
	return boxes
}

func (p *waitingClient) state() group.State {
	p.t.Helper()
	var st group.State
	waitOK(p.t, httprequest.Decode(p.op("state", group.Request{}, 200), &st))
	return st
}

func (p *waitingClient) event() group.Event {
	p.t.Helper()
	ctx, cancel := context.WithTimeout(p.t.Context(), time.Second)
	defer cancel()
	ev, err := p.tunnel.server.groups.Next(ctx, p.stream)
	waitOK(p.t, err)
	return ev
}

func (p *waitingClient) next() group.State {
	p.t.Helper()
	ev := p.event()
	if ev.Kind != "state" || ev.State == nil {
		p.t.Fatal("missing state event")
	}
	return *ev.State
}

func (p *waitingClient) report(st group.State, peer *waitingClient, value string, seq uint64) group.Report {
	return group.Report{
		Room: "friends", Entry: p.entry, RequestID: st.Waiting[0].Entry, Session: st.Session, Revision: st.Revision,
		Results: []group.ReportResult{{Peer: peer.entry, Device: peer.m.Device, Seq: seq, Result: value}},
	}
}

func (p *waitingClient) offer(round string) {
	id, err := hex.DecodeString(p.entry)
	waitOK(p.t, err)
	data, err := httprequest.Encode([][]byte{id, make([]byte, 32), make([]byte, 2592), {}})
	waitOK(p.t, err)
	p.op("offer", group.Request{Round: round, Data: data}, 200)
}

func (p *waitingClient) finishSolo(st group.State) {
	round := st.Candidate
	p.op("consent", group.Request{Round: round}, 200)
	p.op("publish", group.Request{Round: round}, 200)
	q := group.Request{Round: round, Hash: make([]byte, 48)}
	p.withBoxes("ready", q, [][]byte{}, 200)
	read := group.Request{Round: round}
	if st.CandidateKind == "rotate" {
		read.Challenge = p.m.Device
		q.RotateBoxes = &[][]byte{}
	}
	var row group.Readies
	waitOK(p.t, httprequest.Decode(p.op("readies", read, 200), &row))
	if row.Data == nil || row.TrustBoxes == nil || len(row.Data)+len(row.TrustBoxes) != 0 {
		p.t.Fatal("solo readies must use an empty byte string and an empty array")
	}
	p.op("accept", q, 200)
}

func (p *waitingClient) admit() string {
	p.reserve(true)
	st := p.state()
	p.offer(st.Candidate)
	p.finishSolo(st)
	return st.Candidate
}

func (p *waitingClient) tryVerification(peer *waitingClient, st group.State, want int) {
	p.t.Helper()
	account, err := hex.DecodeString(peer.m.ID)
	waitOK(p.t, err)
	// These fixtures store the device ID as the certificate.
	room := SASRoomContext{Room: "friends", Session: st.Session, FromEntry: p.entry, ToEntry: peer.entry,
		FromHash: identity.Hash(p.m.Device), ToHash: identity.Hash(peer.m.Device)}
	p.post("/sas/open", map[string]any{"target": account, "target_device": peer.m.Device, "room_context": room}, want)
}

func TestWaitingWarningReleaseAndFreshRequest(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, d := waitingClients(t, 8*time.Second, 20*time.Second)
		round := a.admit()
		d.reserve(true)
		st := d.next()
		report := a.report(st, d, "unavailable", 1)
		a.post("/room/group/report", report, 200)
		if row := d.next().Waiting[0]; row.Status != "checking" || row.Expiring || row.ExpiresInMS != 8000 {
			t.Fatal("initial deadline or one-sided result")
		}
		// Neither retries nor heartbeats may postpone the warning.
		// Run must wake an idle reader.
		ctx, cancel := context.WithCancel(t.Context())
		done := make(chan struct{})
		go func() {
			defer close(done)
			a.tunnel.server.groups.Run(ctx)
		}()
		defer func() { cancel(); <-done }()
		old := d.entry
		for i := range 2 {
			a.tryVerification(d, st, 403)
			a.post("/room/group/report", report, 200)
			d.reserve(false)
			if d.entry != old || d.state().Waiting[0].Expiring {
				t.Fatal("refresh changed the request or warned early")
			}
			if i == 0 {
				time.Sleep(store.RoomHeartbeat)
				d.heartbeat(200)
			}
		}
		// Block before the warning boundary. Only the periodic sweep can wake us.
		time.Sleep(1500 * time.Millisecond)
		if row := d.next().Waiting[0]; !row.Expiring || row.ExpiresInMS != 4000 {
			t.Fatal("warning did not reach the waiting stream")
		}
		a.tryVerification(d, st, 403)
		time.Sleep(store.RoomHeartbeat)
		d.heartbeat(200)
		// A fresh sequence number and a renewed display query are still
		// not progress. The member must keep its permit after expiration.
		a.post("/room/group/report", a.report(st, d, "unavailable", 2), 200)
		if row := d.state().Waiting[0]; !row.Expiring || row.ExpiresInMS != 2000 {
			t.Fatal("refresh postponed the idle deadline")
		}
		time.Sleep(store.RoomHeartbeat)
		synctest.Wait()
		// Read the lobby directly, before any action that could trigger cleanup.
		rooms, err := a.tunnel.server.store.LobbyRooms(t.Context(), d.m.LoginID)
		waitOK(t, err)
		if rooms[0].WaitingCount != 0 || rooms[0].HasPlace || len(rooms[0].Members) != 1 {
			t.Fatal("periodic cleanup did not release exactly the waiting place")
		}
		d.heartbeat(403)
		empty := [][]byte{}
		a.op("permit", group.Request{Round: round, Session: st.Session, AudioBoxes: &empty}, 200)
		d.reserve(true)
		fresh := d.next()
		if d.entry == old || fresh.Waiting[0].Status != "checking" || fresh.Waiting[0].Pairs[0].MemberResult != "" {
			t.Fatal("new request inherited the previous one")
		}
		a.post("/room/group/report", report, 403)
		a.post("/room/group/report", a.report(fresh, d, "unavailable", 1), 200)
		a.tryVerification(d, fresh, 403)
		if d.state().Waiting[0].ExpiresInMS != 8000 || a.state().Active != round {
			t.Fatal("verification attempt changed a fresh request or the active round")
		}
	})
}

func TestVerificationRequiresTwoAdmittedMembers(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		b, d := waitingClients(t, 8*time.Second, 20*time.Second)
		round := b.admit()
		d.reserve(true)
		st := d.next()
		if st.Members[0].Platform != "" || b.state().Members[0].Platform != "windows" {
			t.Fatal("only formal members should see platform hints")
		}
		b.post("/room/group/report", b.report(st, d, "eligible", 1), 200)
		d.post("/room/group/report", d.report(st, b, "unavailable", 1), 200)
		account, err := hex.DecodeString(b.m.ID)
		waitOK(t, err)
		d.post("/sas/open", map[string]any{"target": account}, 400)
		d.post("/sas/open", map[string]any{"target": account, "target_device": b.m.Device}, 400)
		d.tryVerification(b, st, 403)
		b.tryVerification(d, st, 403)
		if len(b.tunnel.server.sas.incoming(b.m)) != 0 || len(b.tunnel.server.sas.incoming(d.m)) != 0 {
			t.Fatal("waiting device sent or received a verification invitation")
		}
		time.Sleep(time.Second)
		state := b.state()
		if state.Active != round || len(state.Waiting) != 1 || state.Waiting[0].Status != "checking" ||
			state.Waiting[0].ExpiresInMS != 7000 || state.Waiting[0].Pairs[0].MemberResult != "eligible" ||
			state.Waiting[0].Pairs[0].WaitingResult != "unavailable" {
			t.Fatal("verification attempt changed the round, reservation, deadline or trust")
		}
	})
}

func TestUnsubscribedReservationAndBuildDeadlines(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, d := waitingClients(t, 6*time.Second, 10*time.Second)
		a.reserve(true)
		first := a.next()
		if first.Waiting[0].Status != "preparing" || first.Waiting[0].ExpiresInMS != 10000 {
			t.Fatal("first candidate did not use build deadline")
		}
		time.Sleep(4 * time.Second)
		a.offer(first.Candidate)
		if a.state().Waiting[0].ExpiresInMS != 10000 {
			t.Fatal("crossing the offer barrier did not advance the build")
		}
		time.Sleep(4 * time.Second)
		a.op("offers", group.Request{Round: first.Candidate}, 200)
		if a.state().Waiting[0].ExpiresInMS != 6000 {
			t.Fatal("reading the same offer renewed the request")
		}
		a.finishSolo(first)
		d.reserve(false)
		old := d.entry
		for range 2 {
			time.Sleep(store.RoomHeartbeat)
			d.heartbeat(200)
		}
		time.Sleep(store.RoomHeartbeat)
		d.heartbeat(403)
		d.reserve(true)
		if old == d.entry {
			t.Fatal("unsubscribed request was renewed past its deadline")
		}
		st := d.next()
		a.post("/room/group/report", a.report(st, d, "eligible", 1), 200)
		time.Sleep(4 * time.Second)
		d.post("/room/group/report", d.report(st, a, "eligible", 1), 200)
		row := d.next().Waiting[0]
		if row.Status != "preparing" || row.ExpiresInMS != 10000 || d.state().CandidateKind != "add" {
			t.Fatal("selected request should use its own build clock")
		}
		time.Sleep(4 * time.Second)
		d.post("/room/group/report", d.report(st, a, "eligible", 2), 200)
		d.post("/room/group/report", d.report(st, a, "unavailable", 3), 200)
		d.post("/room/group/report", d.report(st, a, "eligible", 4), 200)
		time.Sleep(4 * time.Second)
		if row := d.state().Waiting[0]; !row.Expiring || row.ExpiresInMS != 2000 {
			t.Fatal("queue deadline followed idle time or was renewed by duplicate work")
		}
		time.Sleep(2 * time.Second)
		old = d.entry
		d.reserve(true)
		if d.entry == old || d.next().Waiting[0].Status != "checking" {
			t.Fatal("expired queued request was returned on reapplication")
		}
	})
}

func TestWaitingLimitsLeaveRotationPermitAndChatAvailable(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, d := waitingClients(t, 5*time.Minute, 3*time.Minute)
		round := a.admit()
		time.Sleep(group.Rotate)
		d.reserve(true)
		st := a.state()
		if st.CandidateKind != "rotate" || st.Active != round {
			t.Fatal("expected a live round preparing its rotation")
		}
		q := a.report(st, d, "unavailable", 1)
		for i := range 16 {
			q.Results[0].Seq = uint64(i + 1)
			if wire := a.post("/room/group/report", q, 200); !bytes.Equal(wire, []byte{0xa0}) {
				t.Fatal("report must return an empty success map")
			}
		}
		a.post("/room/group/report", q, 429)
		for range 47 { // one query spent above
			a.op("state", group.Request{}, 200)
		}
		a.op("state", group.Request{}, 429)
		for range 10 {
			a.tryVerification(d, st, 403)
		}
		a.tryVerification(d, st, 429)
		d.post("/room/group/report", d.report(st, a, "eligible", 1), 200)
		for range 8 {
			a.heartbeat(200)
		}
		a.heartbeat(429)
		empty := [][]byte{}
		a.op("permit", group.Request{Round: round, Session: st.Session, AudioBoxes: &empty}, 200)
		id, err := hex.DecodeString(a.entry)
		waitOK(t, err)
		header, err := httprequest.Encode([]any{6, st.Hash, id, 1, 0})
		waitOK(t, err)
		chat, err := httprequest.Encode([][]byte{header, make([]byte, 17), {}})
		waitOK(t, err)
		a.op("chat", group.Request{Round: round, Data: chat}, 200)
		a.offer(st.Candidate)
		a.finishSolo(st)
		a.op("permit", group.Request{Round: st.Candidate, Session: st.Session, AudioBoxes: &empty}, 200)
		time.Sleep(time.Second)
		if row := a.state().Waiting[0]; row.Status != "checking" || row.Pairs[0].WaitingResult != "eligible" ||
			row.Pairs[0].MemberResult != "unavailable" {
			t.Fatal("rotation discarded reports")
		}
		a.post("/room/group/report", q, 200)
	})
}

func TestReportHTTPRejectsUnboundFields(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, d := waitingClients(t, time.Minute, time.Minute)
		a.admit()
		d.reserve(false)
		st := d.state()
		const path = "/room/group/report"
		d.post(path, d.report(st, a, "eligible", 1), 403) // no stream
		d.reserve(true)
		q := d.report(st, a, "eligible", 1)
		wire, err := httprequest.Encode(q)
		waitOK(t, err)
		var fields map[string]any
		waitOK(t, httprequest.Decode(wire, &fields))
		for _, name := range []string{"room", "entry_id", "request_id", "roster_revision", "session", "results"} {
			value := fields[name]
			delete(fields, name)
			d.post(path, fields, 400)
			fields[name] = value
		}
		fields["note"] = "unexpected"
		d.post(path, fields, 400)
		delete(fields, "note")
		fields["results"] = []any{}
		d.post(path, fields, 400)
		fields["results"] = []any{map[string]any{
			"peer": a.entry, "device": a.m.Device, "seq": 1, "result": "eligible", "extra": true,
		}}
		d.post(path, fields, 400)
		a.post(path, q, 403) // wrong login
		a.post(path, a.report(st, d, "eligible", 1), 200)
		for _, value := range []string{"unknown", "trusted", "missing", ""} {
			d.post(path, d.report(st, a, value, 1), 400)
		}
		q.Session = make([]byte, 32)
		d.post(path, q, 409)
		q.Session, q.Room = st.Session, "other"
		d.post(path, q, 403)
		if view := d.state(); view.Waiting[0].Pairs[0].WaitingResult != "" ||
			view.Candidate != "" || view.Waiting[0].Status != "checking" {
			t.Fatal("rejected report was applied")
		}
	})
}

func TestBlockedReportReleasesOnlyMatchingReservation(t *testing.T) {
	for _, side := range []string{"formal", "applicant", "retry SQL release"} {
		t.Run(side, func(t *testing.T) {
			ps := roomClients(t, time.Minute, time.Minute, 3)
			a, d, e := ps[0], ps[1], ps[2]
			old := a.admit()
			a.event()
			st, final := stageAddition(t, a, d)
			e.reserve(true)
			const path = "/room/group/report"
			from, peer := a, d
			if side == "applicant" {
				from, peer = d, a
			}
			from.post(path, from.report(st, peer, "eligible", 2), 200)
			from.post(path, from.report(st, peer, "blocked", 1), 200)
			from.post(path, from.report(st, peer, "blocked", 2), 409)
			if a.state().Candidate != final.Round {
				t.Fatal("stale or conflicting block cancelled the candidate")
			}
			block := from.report(st, peer, "blocked", 3)
			if side == "retry SQL release" {
				db, err := sql.Open("sqlite", a.tunnel.server.store.Path())
				waitOK(t, err)
				defer db.Close()
				_, err = db.Exec("CREATE TRIGGER reject_release BEFORE DELETE ON room_join_reservations BEGIN SELECT RAISE(ABORT,'fixture'); END")
				waitOK(t, err)
				from.post(path, block, 500)
				d.op("accept", final, 500)
				_, err = db.Exec("DROP TRIGGER reject_release")
				waitOK(t, err)
			} else {
				from.post(path, block, 200)
			}
			d.op("accept", final, 403)
			a.op("accept", final, 409)
			d.heartbeat(403)
			e.heartbeat(200)
			view := a.next()
			if view.Active != old || view.Candidate != "" || view.Revision != st.Revision ||
				len(view.Waiting) != 1 || view.Waiting[0].Entry != e.entry {
				t.Fatal("blocked request reached cutover or disturbed an unrelated place")
			}
			a.op("permit", group.Request{Round: old, Session: st.Session, AudioBoxes: &[][]byte{}}, 200)
			oldID := d.entry
			d.reserve(true)
			from.post(path, block, 403)
			fresh := d.next()
			if d.entry == oldID || fresh.Candidate != "" || fresh.Waiting[0].Pairs[0] != (group.PairView{Peer: a.entry}) {
				t.Fatal("new reservation inherited the block or stale approvals")
			}
		})
	}
}

// Simulate a peer stuck at HTTP flow control. Use the actual deadline set
// by roomEvents and let it run its normal failure and unsubscribe path.
type stalledRoomWriter struct {
	*httptest.ResponseRecorder
	writing  chan time.Time
	deadline time.Time
}

func (w *stalledRoomWriter) SetWriteDeadline(end time.Time) error {
	w.deadline = end
	return nil
}

func (w *stalledRoomWriter) Write([]byte) (int, error) {
	end := w.deadline
	w.writing <- end
	time.Sleep(time.Until(end))
	return 0, context.DeadlineExceeded
}

func TestStalledWaitingWriterReleasesOnlyItsEntry(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, d := waitingClients(t, time.Minute, time.Minute)
		s := a.tunnel.server
		s.attachments = &AttachmentStorage{db: s.store, feed: newAttachmentFeed()}
		round := a.admit()
		time.Sleep(group.Rotate)
		d.reserve(false)
		st := a.state()
		wire, err := httprequest.Encode(roomAccess{Room: "friends", Entry: d.entry})
		waitOK(t, err)
		req := httptest.NewRequestWithContext(t.Context(), "POST", "/room/events", bytes.NewReader(wire))
		req.Header.Set("Content-Type", "application/cbor")
		w := &stalledRoomWriter{ResponseRecorder: httptest.NewRecorder(), writing: make(chan time.Time)}
		done := make(chan struct{})
		go func() {
			defer close(done)
			d.tunnel.ServeHTTP(w, req)
		}()
		end := <-w.writing
		if time.Until(end) != 3*time.Second {
			t.Fatal("missing bounded write deadline")
		}
		a.post("/room/group/report", a.report(st, d, "unavailable", 1), 200)
		empty := [][]byte{}
		a.op("permit", group.Request{Round: round, Session: st.Session, AudioBoxes: &empty}, 200)
		a.offer(st.Candidate)
		<-done
		d.heartbeat(403)
		after := a.state()
		if len(after.Waiting) != 0 || after.Active != round || after.Candidate != st.Candidate {
			t.Fatal("slow waiting stream disturbed a formal round or retained its slot")
		}
		a.finishSolo(st)
		a.op("permit", group.Request{Round: st.Candidate, Session: st.Session, AudioBoxes: &empty}, 200)
		if first, second := a.event(), a.event(); first.Kind != "switch" || first.Round != round || second.Kind != "switch" || second.Round != st.Candidate {
			t.Fatal("slow waiting stream discarded an ordered decision")
		}
	})
}

func TestWaitingNeedsBothReportsBeforeAddition(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, d := waitingClients(t, 8*time.Second, 20*time.Second)
		a.admit()
		d.reserve(true)
		st := d.next()
		a.post("/room/group/report", a.report(st, d, "unavailable", 1), 200)
		time.Sleep(6 * time.Second)
		d.tryVerification(a, st, 403)
		if row := d.state().Waiting[0]; row.Status != "checking" || row.ExpiresInMS != 2000 || !row.Expiring ||
			row.Pairs[0].MemberResult != "unavailable" || row.Pairs[0].WaitingResult != "" {
			t.Fatal("verification attempt changed the deadline or supplied an eligibility result")
		}
		a.post("/room/group/report", a.report(st, d, "eligible", 2), 200)
		if d.state().Waiting[0].Status != "checking" {
			t.Fatal("one eligibility result counted for both devices")
		}
		d.post("/room/group/report", d.report(st, a, "eligible", 1), 200)
		if st := d.state(); st.Waiting[0].Status != "preparing" || st.CandidateKind != "add" {
			t.Fatal("two fresh results did not start addition")
		}
		// A candidate is still not an admitted room participant.
		a.tryVerification(d, st, 403)
		d.tryVerification(a, st, 403)
	})
}

func TestAdditionAbortRetriesOnceThenProtectsRotation(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, d := waitingClients(t, 5*time.Minute, 3*time.Minute)
		old := a.admit()
		d.reserve(true)
		st := d.next()
		a.post("/room/group/report", a.report(st, d, "eligible", 1), 200)
		d.post("/room/group/report", d.report(st, a, "eligible", 1), 200)
		first := d.next()
		if first.CandidateKind != "add" || first.Base != "" || a.state().Base != old {
			t.Fatal("last report did not schedule immediately with a private base")
		}
		empty := [][]byte{}
		a.op("permit", group.Request{Round: old, Session: st.Session, AudioBoxes: &empty}, 200)
		d.op("permit", group.Request{Round: old, Session: st.Session, AudioBoxes: &empty}, 403)
		d.op("chat", group.Request{Round: old}, 403)
		pair := func(round string, marker byte) group.Request {
			wire, err := httprequest.Encode([][]byte{bytes.Repeat([]byte{marker}, 1568), make([]byte, 1584)})
			waitOK(t, err)
			return group.Request{Session: st.Session, Round: round, Peer: d.entry, Flight: 1, Data: wire}
		}
		a.op("pair", pair("", 1), 400)
		a.op("pair", pair(first.Candidate, 1), 200)
		time.Sleep(time.Second)
		d.op("abort", group.Request{Round: first.Candidate}, 200)
		retry := d.next()
		if retry.CandidateKind != "add" || retry.Candidate == first.Candidate || retry.Waiting[0].ExpiresInMS != 179000 {
			t.Fatal("retry replayed an old packet, reused the round or renewed the reservation")
		}
		a.op("pair", pair(first.Candidate, 1), 409)
		a.op("offer", group.Request{Round: first.Candidate}, 409)
		a.op("abort", group.Request{Round: first.Candidate}, 409)
		a.op("pair", pair(retry.Candidate, 2), 200)
		ev, err := a.tunnel.server.groups.Next(t.Context(), d.stream)
		waitOK(t, err)
		if ev.Kind != "pair" || ev.Round != retry.Candidate || !bytes.Equal(ev.Data, pair(retry.Candidate, 2).Data) {
			t.Fatal("retry did not deliver a fresh first packet")
		}
		a.op("abort", group.Request{Round: retry.Candidate}, 200)
		if after := d.next(); after.Candidate != "" || after.Waiting[0].Status != "queued" {
			t.Fatal("unbounded immediate retries")
		}
		// A new reservation on the same base cannot reset the attempt count.
		d.post("/room/leave", roomAccess{Room: "friends", Entry: d.entry}, 200)
		d.reserve(true)
		fresh := d.next()
		a.post("/room/group/report", a.report(fresh, d, "eligible", 1), 200)
		d.post("/room/group/report", d.report(fresh, a, "eligible", 1), 200)
		if d.state().Waiting[0].Status != "queued" {
			t.Fatal("reapplication bypassed the shared retry limit")
		}
		time.Sleep(47 * time.Second)
		rotate := a.state()
		if rotate.CandidateKind != "rotate" || rotate.Base != old {
			t.Fatal("missed independent rotation")
		}
		d.op("abort", group.Request{Round: rotate.Candidate}, 403)
		a.op("abort", group.Request{Round: rotate.Candidate}, 409)
		a.offer(rotate.Candidate)
		time.Sleep(12 * time.Second)
		a.finishSolo(rotate)
		if after := a.state(); after.Active != rotate.Candidate || after.Base != rotate.Candidate || after.CandidateKind != "add" {
			t.Fatal("rotation did not restore scheduling against its new base")
		}
		a.op("permit", group.Request{Round: rotate.Candidate, Session: st.Session, AudioBoxes: &empty}, 200)
	})
}

func TestAdditionInvalidatedByCertificateChange(t *testing.T) {
	a, d := waitingClients(t, time.Minute, time.Minute)
	old := a.admit()
	d.reserve(true)
	st := d.next()
	a.post("/room/group/report", a.report(st, d, "eligible", 1), 200)
	d.post("/room/group/report", d.report(st, a, "eligible", 1), 200)
	selected := d.next()
	if selected.CandidateKind != "add" {
		t.Fatal("missing addition")
	}
	// Normal registration fixes the certificate. Change just the certificate
	// behind the same device ID to exercise the full identity comparison.
	raw, err := sql.Open("sqlite", a.tunnel.server.store.Path())
	waitOK(t, err)
	defer raw.Close()
	_, err = raw.Exec("UPDATE devices SET cert=randomblob(48) WHERE id=?", d.m.Device)
	waitOK(t, err)
	if after := a.state(); after.Active != old || after.Candidate != "" || after.Waiting[0].Status != "checking" {
		t.Fatal("replacement inherited the candidate or disturbed formal content")
	}
	d.op("offer", group.Request{Round: selected.Candidate}, 403)
	if _, err := a.tunnel.server.groups.Next(t.Context(), d.stream); err == nil {
		t.Fatal("replacement inherited the old subscription")
	}
}
