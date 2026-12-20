package group

import (
	"bytes"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"slices"
	"testing"
	"testing/synctest"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/config"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/testdb"
)

func rotationRow(c *candidate, entry string) *[][]byte {
	out := make([][]byte, 0, len(c.members)-1)
	for i, p := range c.members {
		if p.Entry != entry {
			out = append(out, bytes.Repeat([]byte{byte(i + 1)}, 35))
		}
	}
	return &out
}

// For scheduler tests that inject a completed candidate directly.
func seedRotationRows(c *candidate) {
	for i, p := range c.members {
		c.rows[p.Entry] = &material{challenge: bytes.Repeat([]byte{byte(i + 1)}, 32), rotateBoxes: *rotationRow(c, p.Entry)}
	}
}

// Load opaque sender rows independently of the relay. Check every inbound
// position and the complete canonical HTTP bodies from the frozen examples.
func TestRotationRelayVectors(t *testing.T) {
	var vectors struct {
		Cases []struct {
			N, Me             int
			Outbound, Inbound []string
			HTTP              map[string]string
			Reject            map[string]string `json:"reject_http"`
		}
	}
	raw, err := os.ReadFile("../testv6/testdata/room-security-v1/rotation.json")
	if err != nil || json.Unmarshal(raw, &vectors) != nil || len(vectors.Cases) != 3 {
		t.Fatal("cannot read rotation examples", err)
	}
	for k, tc := range vectors.Cases {
		t.Run(fmt.Sprint(tc.N), func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				n := tc.N
				if n != []int{1, 2, 10}[k] || len(tc.Outbound) != n || len(tc.Inbound) != n {
					t.Fatal("incomplete rotation example")
				}
				wire := func(s string) []byte {
					t.Helper()
					raw, err := hex.DecodeString(s)
					if err != nil || len(raw) == 0 {
						t.Fatal("invalid vector")
					}
					return raw
				}
				match := func(value any, want string) {
					t.Helper()
					got, err := httprequest.Encode(value)
					if err != nil || !bytes.Equal(got, wire(want)) {
						t.Fatal("relay differs from frozen CBOR", err)
					}
				}
				var inbox Readies
				if err := httprequest.Decode(wire(tc.HTTP["reply"]), &inbox); err != nil {
					t.Fatal(err)
				}
				pattern := func(b, size int) []byte { return bytes.Repeat([]byte{byte(b)}, size) }
				places := make([]store.Place, n)
				for i := range places {
					places[i] = store.Place{Admitted: true, Entry: hex.EncodeToString(pattern(1+i, 32)),
						Account: hex.EncodeToString(pattern(0x11+i, 32)), Device: pattern(0x21+i, 32),
						Alias: hex.EncodeToString(pattern(0xb0+i, 32)), Fingerprint: pattern(0x31+i, 48)}
				}
				time.Sleep(time.Until(time.UnixMilli(1800000000000)))
				r := rosterRoom(places...)
				r.session, r.revision = pattern(0x42, 32), uint64(n+1)
				r.commit(&candidate{members: places, start: time.Now(), id: hex.EncodeToString(pattern(0x50+n, 32)), hash: pattern(64, 48)}, time.Now())
				for _, s := range r.streams {
					r.poll(s, time.Now())
				}
				time.Sleep(Rotate - prepareAhead)
				r.refreshRounds(time.Now())
				c := r.next
				c.id, c.published = hex.EncodeToString(pattern(0x60+n, 32)), true
				request := func(i int) Request { return Request{Room: "room_lab", Entry: places[i].Entry, Round: c.id} }
				handle := func(op string, q ReportRequest) any {
					t.Helper()
					out, err := c.handle(op, q, r)
					if err != nil {
						t.Fatal(op, err)
					}
					return out
				}
				for i, p := range places {
					c.rows[p.Entry] = &material{consented: true}
					q := ReportRequest{Request: request(i), TrustBoxes: make([][]byte, n-1)}
					q.Hash, q.Data = pattern(0x70+n, 48), make([]byte, 32*(n-1))
					for j := range q.TrustBoxes {
						q.TrustBoxes[j] = pattern(i, 26)
					}
					if i != tc.Me {
						src, dst := i, tc.Me
						if i < tc.Me {
							dst--
						} else {
							src--
						}
						copy(q.Data[32*dst:], inbox.Data[32*src:32*src+32])
						q.TrustBoxes[dst] = inbox.TrustBoxes[src]
					}
					handle("ready", q)
				}
				time.Sleep(prepareAhead)
				r.refreshRounds(time.Now())
				// Some streams have already consumed verify_ready. The others
				// must see a single coalesced state containing all challenges.
				for i, p := range places {
					if i%2 == 0 {
						ev, ok := r.poll(r.streams[p.Entry], time.Now())
						if !ok || !ev.State.VerifyReady || ev.State.RotateChallenges != nil {
							t.Fatal("premature challenge row")
						}
					}
				}
				for i := n - 1; i >= 0; i-- {
					q := request(i)
					q.Challenge = pattern(0xa0+i, 32)
					out := handle("readies", ReportRequest{Request: q})
					if i == tc.Me {
						match(q, tc.HTTP["readies"])
						match(out, tc.HTTP["reply"])
					}
					q.Challenge[0] ^= 1
					if i > 0 && r.state(places[0].Entry, time.Now()).RotateChallenges != nil {
						t.Fatal("partial challenge row")
					}
				}
				for i, p := range places {
					s := r.streams[p.Entry]
					ev, ok := r.poll(s, time.Now())
					if !ok || ev.State == nil || len(ev.State.RotateChallenges) != n {
						t.Fatal("missing challenge wake")
					}
					match(ev, tc.HTTP["state"])
					ev.State.RotateChallenges[i][0] ^= 1
					st := r.state(p.Entry, time.Now())
					match(Event{Kind: "state", State: &st}, tc.HTTP["state"])
					q := request(i)
					q.Challenge = pattern(0xa0+i, 32)
					handle("readies", ReportRequest{Request: q})
					if s.changed {
						t.Fatal("retry signalled progress")
					}
					q.Challenge = nil
					q.Hash = c.hash
					var boxes [][]byte
					if err := httprequest.Decode(wire(tc.Outbound[i]), &boxes); err != nil {
						t.Fatal(err)
					}
					q.RotateBoxes = &boxes
					if i == tc.Me {
						match(q, tc.HTTP["accept"])
					}
					handle("accept", ReportRequest{Request: q})
					if n > 2 && i == tc.Me {
						// A retry may neither refresh progress nor swap two
						// recipients, even with unchanged F and valid lengths.
						last := c.progress
						time.Sleep(time.Nanosecond)
						handle("accept", ReportRequest{Request: q})
						boxes[0], boxes[1] = boxes[1], boxes[0]
						_, err := c.handle("accept", ReportRequest{Request: q}, r)
						if !errors.Is(err, store.ErrConflict) || c.progress != last || len(c.accepts) != i+1 {
							t.Fatal("retry changed the frozen row or progress")
						}
					}
					if n > 1 {
						boxes[0][0] ^= 1
					}
				}
				if !r.canCommit(c) {
					t.Fatal("unanimous confirmation not accepted")
				}
				r.commit(c, time.Now())
				for i, p := range places {
					ev, ok := r.poll(r.streams[p.Entry], time.Now())
					if !ok || ev.RotateInit == nil || ev.RotateInit.Entry != p.Entry || !bytes.Equal(ev.RotateInit.Challenge, pattern(0xa0+i, 32)) {
						t.Fatal("misdirected decision")
					}
					match(ev.RotateInit.RotateBoxes, tc.Inbound[i])
					if i == tc.Me {
						match(ev, tc.HTTP["switch"])
						ev.RotateInit.Grant = nil
						if n <= 2 {
							match(ev, tc.HTTP["switch_null"])
						} else {
							var fields map[string]any
							raw, err := httprequest.Encode(ev.RotateInit)
							if err != nil || httprequest.Decode(raw, &fields) != nil {
								t.Fatal("invalid empty grant")
							}
							if g, ok := fields["grant"]; !ok || g != nil {
								t.Fatal("missing explicit null")
							}
						}
					}
				}
				if n == 1 {
					var ev Event
					if httprequest.Decode(wire(tc.Reject["switch_missing_grant"]), &ev) == nil {
						t.Fatal("absent grant decoded as null")
					}
					for _, name := range []string{"accept_null_boxes", "accept_missing_boxes"} {
						var q Request
						if httprequest.Decode(wire(tc.Reject[name]), &q) == nil {
							if _, err := q.acceptDigest(true, 1); !errors.Is(err, store.ErrInvalid) {
								t.Fatal(name)
							}
						}
					}
				}
			})
		})
	}
}

func TestRotationDeliveryDeadlines(t *testing.T) {
	for _, tc := range []struct {
		name       string
		delay      time.Duration
		grace, ttl int64
	}{
		{"initial", 0, 1000, 3000},
		{"fraction", 250*time.Millisecond + time.Nanosecond, 749, 2749},
		{"grace_end", time.Second, 0, 2000},
		{"last_ms", 2999 * time.Millisecond, 0, 1},
		{"sub_ms", 2999*time.Millisecond + time.Nanosecond, 0, 0},
		{"expired", 3 * time.Second, 0, 0},
		{"recovery", 0, 1000, 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				a, b, d := reportPlace(1, true), reportPlace(2, true), reportPlace(3, false)
				r := liveRoom(a, b, d)
				s := r.streams[a.Entry]
				r.poll(s, time.Now())
				if tc.name == "recovery" {
					time.Sleep(recoverAfter)
				} else {
					time.Sleep(Rotate)
				}
				r.refreshRounds(time.Now())
				c := confirmTarget(t, r, "rotate")
				r.commit(c, time.Now())
				if st := r.state(a.Entry, time.Now()); st.Active != c.id || st.RotateChallenges != nil || len(s.queue) != 1 {
					t.Fatal("query replaced the ordered decision")
				}
				if r.active.trust != nil || r.active.audio != nil {
					t.Fatal("initial report polluted a mailbox")
				}
				qualify(t, r, d, time.Now())
				time.Sleep(tc.delay)
				ev, ok := r.poll(s, time.Now())
				if !ok || ev.Round != c.id || ev.OldReceiveMS != tc.grace || ev.RotateInit == nil || !slices.EqualFunc(ev.RotateInit.RotateBoxes, [][]byte{bytes.Repeat([]byte{1}, 35)}, bytes.Equal) {
					t.Fatal("lost decision or wrong grace")
				}
				g := ev.RotateInit.Grant
				if tc.ttl == 0 {
					if g != nil {
						t.Fatal("unexpected grant")
					}
				} else if g == nil || g.TTLMS != tc.ttl || g.RefreshMS != 1000 || g.Rotation.ServerMS != time.Now().UnixMilli() ||
					g.Rotation.RotationProgress == nil || g.Rotation.Candidate != r.next.id || g.Rotation.Reason != "scheduled_rotation" {
					t.Fatal("grant or progress did not account for queue delay")
				}
				if !r.prepareRotation(s, &ev, time.Now().Add(4*time.Second)) || ev.RotateInit.Grant != nil || ev.OldReceiveMS != 0 {
					t.Fatal("final checks renewed or invalidated a legal decision")
				}
				if r.prepareRotation(s, &ev, c.start.Add(hardStop)) {
					t.Fatal("hard-expired decision still deliverable")
				}
			})
		})
	}
}

func TestSupersededRotationEndsOrderedStream(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, b, d := reportPlace(1, true), reportPlace(2, true), reportPlace(3, false)
		r := liveRoom(a, b, d)
		s := r.streams[a.Entry]
		r.poll(s, time.Now())
		r.poll(r.streams[b.Entry], time.Now())
		time.Sleep(Rotate)
		r.refreshRounds(time.Now())
		r.commit(confirmTarget(t, r, "rotate"), time.Now())
		dequeued, ok := r.poll(r.streams[b.Entry], time.Now())
		if !ok || dequeued.RotateInit.Grant == nil {
			t.Fatal("missing first grant")
		}
		qualify(t, r, d, time.Now())
		r.commit(confirmTarget(t, r, "add"), time.Now())
		if r.prepareRotation(r.streams[b.Entry], &dequeued, time.Now()) {
			t.Fatal("superseded during eligibility check")
		}
		if len(s.queue) != 2 || !s.changed {
			t.Fatal("missing queued decisions and snapshot")
		}
		if _, ok := r.poll(s, time.Now()); ok || r.streams[a.Entry] != nil || len(s.queue) != 0 || r.active != nil {
			t.Fatal("stale rotation delivered or skipped to a later decision")
		}
		select {
		case <-s.done:
		default:
			t.Fatal("stream still open")
		}
	})
}

func TestRotationWriterWait(t *testing.T) {
	for _, mode := range []string{"commit", "cross_recovery"} {
		t.Run(mode, func(t *testing.T) {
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
			writer, err := sql.Open("sqlite", db.Path())
			check(err)
			defer writer.Close()
			testdb.SeedLogin(t, writer, reportPlace(1, true).Account, "solo")
			m, err := db.Current(ctx, "solo")
			check(err)
			const name = store.DefaultRoomID
			entry, err := db.Reserve(ctx, m, name, 0)
			check(err)
			target, err := db.Places(ctx, name)
			check(err)
			check(db.AdmitRound(ctx, name, target, time.Now().Add(time.Minute)))
			h := New(db, config.RoomTimeouts{Idle: time.Minute, Build: time.Minute})
			s, err := h.Subscribe(ctx, m, name, entry, "")
			check(err)
			defer h.Unsubscribe(s)
			r := h.rooms[name]
			start := time.Now().Add(-Rotate)
			if mode == "cross_recovery" {
				start = time.Now().Add(-recoverAfter + 500*time.Millisecond)
			}
			r.next.start = start
			r.commit(r.next, start)
			r.poll(s, time.Now())
			r.refreshRounds(time.Now())
			c := confirmTarget(t, r, "rotate")
			q := ReportRequest{Request: Request{Room: name, Entry: entry, Round: c.id, Hash: c.hash, RotateBoxes: &[][]byte{}}}
			renew := ReportRequest{Request: Request{Room: name, Entry: entry, Session: r.session, Round: c.base, AudioBoxes: &[][]byte{}}, TrustBoxes: [][]byte{}}
			tx, err := writer.BeginTx(ctx, nil)
			check(err)
			defer tx.Rollback()
			_, err = tx.ExecContext(ctx, "UPDATE room_settings SET deleted=deleted WHERE room_id=?", name)
			check(err)
			result := make(chan error, 1)
			go func() { _, err := h.Handle(ctx, m, "accept", q); result <- err }()
			stop := time.Now().Add(2 * time.Second)
			for {
				if h.mu.TryLock() {
					waiting := c.committing
					h.mu.Unlock()
					if waiting {
						break
					}
				}
				if time.Now().After(stop) {
					t.Fatal("writer wait did not release hub lock")
				}
				time.Sleep(time.Millisecond)
			}
			_, err = h.Handle(ctx, m, "accept", q)
			check(err)
			_, err = h.Handle(ctx, m, "permit", renew)
			check(err)
			h.mu.Lock()
			pending := len(s.queue) == 0 && r.active.id == c.base
			h.mu.Unlock()
			if !pending {
				t.Fatal("decision before transaction")
			}
			if mode == "cross_recovery" {
				time.Sleep(time.Until(start.Add(recoverAfter)))
			}
			check(tx.Rollback())
			err = <-result
			if mode == "cross_recovery" {
				if !errors.Is(err, store.ErrConflict) {
					t.Fatal("late rotation", err)
				}
				ev, err := h.Next(ctx, s)
				check(err)
				if ev.State == nil || ev.State.Active != c.base || ev.State.Candidate == c.id || ev.State.RotateChallenges != nil {
					t.Fatal("late decision survived recovery")
				}
			} else {
				check(err)
				ev, err := h.Next(ctx, s)
				check(err)
				if ev.Round != c.id || ev.RotateInit.Grant == nil || len(s.queue) != 0 {
					t.Fatal("missing or duplicated decision")
				}
			}
		})
	}
}
