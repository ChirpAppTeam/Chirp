package httpapi

import (
	"bytes"
	"context"
	"crypto/x509"
	"database/sql"
	"database/sql/driver"
	"encoding/hex"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/config"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/testdb"
	"modernc.org/sqlite"
)

// Pause a single event at the network boundary. The hub must still accept
// an entire rotation on the same tunnel before this write can finish.
type pausedEventWriter struct {
	*httptest.ResponseRecorder
	ctx    context.Context
	writes chan []byte
	resume chan struct{}
}

func (w *pausedEventWriter) Write(data []byte) (int, error) {
	select {
	case <-w.ctx.Done():
		return 0, w.ctx.Err()
	case w.writes <- bytes.Clone(data):
	}
	select {
	case <-w.ctx.Done():
		return 0, w.ctx.Err()
	case <-w.resume:
		return len(data), nil
	}
}

func TestRotationRoomEvents(t *testing.T) {
	for _, mode := range []string{"delayed", "sub_ms", "certificate", "generation", "login", "session", "cancel"} {
		t.Run(mode, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				a := roomClients(t, time.Minute, time.Minute, 1)[0]
				a.reserve(false)
				tunnel := a.tunnel
				s := tunnel.server
				s.attachments = &AttachmentStorage{db: s.store, feed: newAttachmentFeed()}
				if mode == "certificate" {
					s.keys.Certificate.Leaf.NotAfter = time.Now().Add(group.Rotate + time.Second)
				}
				ctx, cancel := context.WithCancel(t.Context())
				w := &pausedEventWriter{httptest.NewRecorder(), ctx, make(chan []byte), make(chan struct{})}
				req := httptest.NewRequestWithContext(ctx, http.MethodPost, "/room/events", bytes.NewReader(cutoverWire(t, roomAccess{Room: "friends", Entry: a.entry})))
				req.Header.Set("Content-Type", "application/cbor")
				done := make(chan struct{})
				go func() { defer close(done); tunnel.ServeHTTP(w, req) }()
				defer func() { cancel(); <-done }()
				next := func(kind string) group.Event {
					t.Helper()
					select {
					case wire := <-w.writes:
						var ev group.Event
						waitOK(t, httprequest.Decode(wire, &ev))
						if ev.Kind != kind {
							t.Fatalf("got %s, want %s", ev.Kind, kind)
						}
						return ev
					case <-done:
						t.Fatal("early stream termination")
					case <-time.After(time.Second):
						t.Fatal("missing event")
					}
					return group.Event{}
				}
				first := next("state").State
				a.offer(first.Candidate)
				a.finishSolo(*first)
				w.resume <- struct{}{}
				next("switch")
				w.resume <- struct{}{}
				next("state")
				w.resume <- struct{}{}
				synctest.Wait()
				time.Sleep(group.Rotate)
				st, reads, finals := readyRotation(t, a)
				next("state")
				a.op("readies", reads[0], 200)
				a.op("accept", finals[0], 200)
				if a.state().Active != st.Candidate {
					t.Fatal("not committed while stream paused")
				}
				time.Sleep(time.Second)
				switch mode {
				case "sub_ms":
					time.Sleep(2*time.Second - time.Microsecond)
				case "generation":
					// Change only the generation, isolating it from login loss.
					db, err := sql.Open("sqlite", s.store.Path())
					waitOK(t, err)
					defer db.Close()
					_, err = db.Exec("UPDATE instance SET generation=generation+1")
					waitOK(t, err)
				case "login", "session":
					// Simulate the interval before cancellation propagates.
					tunnel.mu.Lock()
					if mode == "login" {
						tunnel.login = "replacement"
					} else {
						tunnel.session = t.Context()
					}
					tunnel.mu.Unlock()
				case "cancel":
					tunnel.endSession()
				}
				w.resume <- struct{}{}
				if mode == "delayed" || mode == "sub_ms" {
					ev := next("switch")
					if ev.Round != st.Candidate || ev.OldReceiveMS != 0 || ev.RotateInit == nil || ev.RotateInit.Entry != a.entry {
						t.Fatal("wrong cutover")
					}
					g := ev.RotateInit.Grant
					if mode == "delayed" && (g == nil || g.TTLMS != 2000 || g.Rotation.ServerMS != time.Now().UnixMilli()) || mode == "sub_ms" && g != nil {
						t.Fatal("stale grant after network delay")
					}
					return
				}
				select {
				case <-w.writes:
					t.Fatal("wrote another event after loss of eligibility")
				case <-done:
				case <-time.After(time.Second):
					t.Fatal("stream not closed")
				}
				if places, err := s.store.Places(t.Context(), "friends"); err != nil || len(places) != 0 {
					t.Fatal("lost stream kept admission", err)
				}
			})
		})
	}
}

// Register before opening any connections. Only the fixture's AFTER INSERT
// trigger calls this function, inside the real AdmitRound write transaction.
func init() {
	sqlite.MustRegisterScalarFunction("test_delay_admission", 0, func(*sqlite.FunctionContext, []driver.Value) (driver.Value, error) {
		time.Sleep(2 * time.Second)
		return nil, nil
	})
}

func TestOversizedTunnelResponseReturnsCBOR(t *testing.T) {
	client := roomClients(t, time.Minute, time.Minute, 1)[0]
	s := client.tunnel.server
	var output bytes.Buffer
	s.logger = slog.New(slog.NewJSONHandler(&output, nil))
	db, err := sql.Open("sqlite", s.store.Path())
	waitOK(t, err)
	defer db.Close()
	// Exercise the shared reply limit with one large row, independent of
	// the number of members or the size of their certificates.
	_, err = db.ExecContext(t.Context(), "INSERT INTO account_sync VALUES(?,1,zeroblob(?))", client.m.ID, 258<<10)
	waitOK(t, err)
	var code string
	waitOK(t, httprequest.Decode(client.post("/sync/get", struct{}{}, http.StatusInternalServerError), &code))
	if code != "INTERNAL" || !strings.Contains(output.String(), "response.too_large") {
		t.Fatalf("unexpected response code %q or missing size diagnostic", code)
	}
}

func TestFirstAdmissionAcrossCommitDeadline(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		check := func(err error) {
			t.Helper()
			if err != nil {
				t.Fatal(err)
			}
		}
		db, err := store.Open(ctx, testdb.Path(t))
		check(err)
		defer db.Close()
		raw, err := sql.Open("sqlite", db.Path())
		check(err)
		defer raw.Close()
		m := store.Member{ID: strings.Repeat("a", 64), LoginID: "fixture", Device: make([]byte, 32)}
		_, err = raw.ExecContext(ctx, `
			INSERT INTO members(id,root,display_name,display_name_key,active) VALUES(?1,zeroblob(2592),'a','a',1);
			INSERT INTO devices(member_id,id,cert,login_key) VALUES(?1,?2,x'01',zeroblob(1568));
			UPDATE members SET login_id=?3,login_device=?2 WHERE id=?1;
			CREATE TRIGGER delay_commit AFTER INSERT ON room_admissions BEGIN SELECT test_delay_admission(); END;
		`, m.ID, m.Device, m.LoginID)
		check(err)
		keys := &authorization.Server{Instance: store.Instance{Generation: 1, Root: make([]byte, 2592)}}
		keys.Certificate.Leaf = &x509.Certificate{NotAfter: time.Now().Add(time.Hour)}
		check(db.Publish(ctx, keys.Instance))
		s := &Server{store: db, keys: keys, logger: slog.New(slog.DiscardHandler), groups: group.New(db, config.RoomTimeouts{Idle: 5 * time.Minute, Build: 3 * time.Minute})}
		tunnel := s.Open(nil)
		defer tunnel.Close()
		declareProfile(t, tunnel)
		session, cancel := context.WithCancel(ctx)
		tunnel.replaceLogin(m.LoginID, session, cancel)
		const room = "friends"
		entry, err := db.Reserve(ctx, m, room, 0)
		check(err)
		stream, err := s.groups.Subscribe(ctx, m, room, entry, "windows")
		check(err)
		defer s.groups.Unsubscribe(stream)

		post := func(op string, q group.Request, want int) []byte {
			t.Helper()
			q.Room, q.Entry = room, entry
			var body any = q
			if op == "ready" || op == "permit" {
				body = group.ReportRequest{Request: q, TrustBoxes: [][]byte{}}
			}
			wire, err := httprequest.Encode(body)
			check(err)
			req := httptest.NewRequestWithContext(ctx, http.MethodPost, "/room/group/"+op, bytes.NewReader(wire))
			req.Header.Set("Content-Type", "application/cbor")
			w := httptest.NewRecorder()
			tunnel.ServeHTTP(w, req)
			if w.Code != want {
				t.Fatalf("%s returned %d, want %d (%q)", op, w.Code, want, w.Body.Bytes())
			}
			return w.Body.Bytes()
		}
		state := func(admitted bool) group.State {
			t.Helper()
			var st group.State
			check(httprequest.Decode(post("state", group.Request{}, 200), &st))
			places, err := db.Places(ctx, room)
			check(err)
			if len(st.Members)+len(st.Waiting) != 1 || (len(st.Members) == 1) != admitted {
				t.Fatal("wrong formal and waiting lists")
			}
			visible := st.Members
			if !admitted {
				visible = []store.Place{st.Waiting[0].Place}
			}
			for _, roster := range [][]store.Place{places, visible} {
				if len(roster) != 1 || roster[0].Entry != entry || roster[0].Admitted != admitted {
					t.Fatalf("SQLite and snapshot must both report admitted=%t, got %+v", admitted, roster)
				}
			}
			return st
		}
		advance := func(d time.Duration) {
			t.Helper()
			for d > 0 {
				step := min(d, store.RoomHeartbeat)
				time.Sleep(step)
				check(db.Heartbeat(ctx, m, room, entry))
				d -= step
			}
		}
		prepare := func(round string, hash []byte) {
			id, err := hex.DecodeString(entry)
			check(err)
			offer, err := httprequest.Encode([][]byte{id, make([]byte, 32), make([]byte, 2592), {}})
			check(err)
			t.Helper()
			post("offer", group.Request{Round: round, Data: offer}, 200)
			post("consent", group.Request{Round: round}, 200)
			post("publish", group.Request{Round: round}, 200)
			post("ready", group.Request{Round: round, Hash: hash}, 200)
		}

		// A timed-out first candidate releases its place even with heartbeats.
		first := group.Request{Round: state(false).Candidate, Hash: make([]byte, 48)}
		prepare(first.Round, first.Hash)
		advance(88 * time.Second)
		other := store.Member{ID: strings.Repeat("b", 64), LoginID: "waiting", Device: bytes.Repeat([]byte{2}, 32)}
		_, err = raw.ExecContext(ctx, `
    INSERT INTO members(id,root,display_name,display_name_key,active) VALUES(?1,randomblob(2592),'b','b',1);
    INSERT INTO devices(member_id,id,cert,login_key) VALUES(?1,?2,x'02',randomblob(1568));
    UPDATE members SET login_id=?3,login_device=?2 WHERE id=?1;
  `, other.ID, other.Device, other.LoginID)
		check(err)
		waiting, err := db.Reserve(ctx, other, room, 0)
		check(err)
		second, err := s.groups.Subscribe(ctx, other, room, waiting, "ios")
		check(err)
		event, err := s.groups.Next(ctx, second)
		check(err)
		if event.State == nil || event.State.Candidate != "" {
			t.Fatal("second reservation saw first candidate")
		}
		advance(2 * time.Second)
		post("accept", first, 403)
		post("state", group.Request{}, 403)
		event, err = s.groups.Next(ctx, second)
		check(err)
		if event.State == nil || event.State.CandidateKind != "first" || event.State.Creator != waiting {
			t.Fatal("timeout did not advance the next reservation")
		}
		s.groups.Unsubscribe(second)
		entry, err = db.Reserve(ctx, m, room, 0)
		check(err)
		replacement, err := s.groups.Subscribe(ctx, m, room, entry, "android")
		check(err)
		defer s.groups.Unsubscribe(replacement)
		post("accept", first, 409)
		next := state(false)
		if next.Active != "" || next.Candidate == "" || next.Candidate == first.Round {
			t.Fatalf("expired candidate was not replaced: %+v", next)
		}

		// Enter SQLite at age 89s, insert the admission, then commit at 91s.
		start := time.Now()
		final := group.Request{Round: next.Candidate, Hash: bytes.Repeat([]byte{1}, 48)}
		prepare(final.Round, final.Hash)
		if st := state(false); !st.VerifyReady || st.Active != "" {
			t.Fatal("even the first member must wait for final confirmation")
		}
		advance(89 * time.Second)
		post("accept", final, 200)
		if age := time.Since(start); age != 91*time.Second {
			t.Fatalf("commit returned at age %s", age)
		}
		// A late timeout for this exact entry cannot undo the committed admission.
		check(db.ReleaseReservation(ctx, room, store.Place{Entry: entry, Account: m.ID, Login: m.LoginID}))
		st := state(true)
		if len(st.Members) != 1 || st.Members[0].Platform != "android" {
			t.Fatal("expected the current admission's reported platform")
		}
		if st.Active != final.Round || !bytes.Equal(st.Hash, final.Hash) ||
			st.Candidate == "" || st.Candidate == final.Round || st.Candidate == first.Round || st.Creator != entry || st.VerifyReady {
			t.Fatalf("expected committed round and fresh recovery candidate: %+v", st)
		}
		empty := [][]byte{}
		permit := group.Request{Round: final.Round, Session: st.Session, AudioBoxes: &empty}
		post("permit", permit, 200)
		if again := state(true); again.Active != st.Active || again.Candidate != st.Candidate {
			t.Fatal("permit changed the cutover decision")
		}
		advance(29 * time.Second)
		post("permit", permit, 403)
		if state(true).Active != "" {
			t.Fatal("commit extended the original 120s hard stop")
		}
	})
}
