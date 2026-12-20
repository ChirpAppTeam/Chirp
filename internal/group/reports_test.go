package group

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"math"
	"os"
	"slices"
	"testing"
	"testing/synctest"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func reportPacket(seq uint64, marker byte) []byte {
	box := bytes.Repeat([]byte{marker}, 42)
	binary.BigEndian.PutUint64(box, seq)
	return box
}

func TestTrustReportDirectionRetryAndExpiry(t *testing.T) {
	a, b, c := reportPlace(1, true), reportPlace(2, true), reportPlace(3, true)
	r := liveRoom(a, b, c)
	start := r.active.switched
	now := start
	request := func(p store.Place, first, second []byte) ReportRequest {
		return ReportRequest{
			Request:    Request{Session: r.session, Round: r.active.id, Entry: p.Entry, AudioBoxes: &[][]byte{nil, nil}},
			TrustBoxes: [][]byte{first, second},
		}
	}
	send := func(q ReportRequest, want error) map[string]any {
		t.Helper()
		out, err := r.permit(q, now)
		if !errors.Is(err, want) {
			t.Fatalf("permit error %v, want %v", err, want)
		}
		if want != nil {
			if out != nil {
				t.Fatal("grant on rejected request")
			}
			return nil
		}
		return out.(map[string]any)
	}
	read := func(q ReportRequest, want ...[]byte) map[string]any {
		t.Helper()
		out := send(q, nil)
		got := out["trust_boxes"].([][]byte)
		if !slices.EqualFunc(got, want, bytes.Equal) {
			t.Fatal("wrong sender, recipient, sequence or expiry")
		}
		return out
	}
	ab, ac := reportPacket(4, 12), reportPacket(5, 13)
	ba, bc := reportPacket(1, 21), reportPacket(1, 23)
	ca, cb := reportPacket(1, 31), reportPacket(1, 32)
	qa, qb, qc := request(a, ab, ac), request(b, ba, bc), request(c, ca, cb)
	read(qa, nil, nil)
	read(qb, ab, nil)
	read(qc, ac, bc)
	now = start.Add(time.Second)
	read(qa, ba, ca)
	// First direction is new, second is a same-sequence substitution.
	// Neither the first packet nor any part of the valid audio row can change.
	conflict := request(a, reportPacket(6, 14), reportPacket(5, 99))
	conflict.AudioBoxes = &[][]byte{make([]byte, 37), make([]byte, 37)}
	send(conflict, store.ErrConflict)
	if read(qb, ab, cb)["audio_boxes"].([][]byte)[0] != nil {
		t.Fatal("audio updated by conflicting request")
	}
	invalid := request(a, reportPacket(6, 14), reportPacket(6, 15))
	invalid.AudioBoxes = &[][]byte{make([]byte, 37), nil}
	send(invalid, store.ErrInvalid)
	read(qb, ab, cb)
	read(qc, ac, bc)
	// A reorders independently on the two paths. Neither a duplicate
	// nor an older packet extends the original three-second lifetime.
	newAC := reportPacket(6, 16)
	read(request(a, reportPacket(3, 90), newAC), ba, ca)
	now = start.Add(3*time.Second - time.Nanosecond)
	read(qb, ab, cb)
	read(qc, newAC, bc)
	now = start.Add(3 * time.Second)
	r.refreshRounds(now)
	read(qa, nil, nil)
	read(qb, nil, nil)
	read(qc, newAC, nil)
	send(request(a, reportPacket(4, 99), newAC), store.ErrConflict)
	if r.active.trust[[2]string{a.Entry, b.Entry}].box != nil {
		t.Fatal("expired ciphertext retained or revived")
	}
	now = start.Add(4 * time.Second)
	r.refreshRounds(now)
	read(qc, nil, nil)
	final := reportPacket(math.MaxUint64, 17)
	read(request(a, final, newAC), nil, nil)
	read(request(a, reportPacket(1, 99), newAC), nil, nil)
	read(qb, final, nil)
	now = r.active.start.Add(hardStop - 1500*time.Microsecond)
	r.refreshRounds(now)
	if ttl := read(request(c, reportPacket(2, 31), reportPacket(2, 32)), nil, nil)["ttl_ms"]; ttl != int64(1) {
		t.Fatalf("late grant %v", ttl)
	}
	now = now.Add(time.Millisecond)
	r.refreshRounds(now)
	send(qc, store.ErrDenied)
	if r.active.trust[[2]string{c.Entry, b.Entry}].box != nil {
		t.Fatal("report survived its truncated grant")
	}
}

func TestReadyDuringRotationIsIndependentOfActiveReports(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, b := reportPlace(1, true), reportPlace(2, true)
		r := liveRoom(a, b)
		old := r.active
		time.Sleep(48 * time.Second)
		r.refreshRounds(time.Now())
		c := r.next
		if c == nil || c.kind != "rotate" {
			t.Fatal("missing scheduled candidate")
		}
		c.published = true
		hash := bytes.Repeat([]byte{45}, 48)
		ready := func(p store.Place, marker byte) ReportRequest {
			c.rows[p.Entry] = &material{consented: true}
			return ReportRequest{
				Request:    Request{Entry: p.Entry, Round: c.id, Hash: hash, Data: bytes.Repeat([]byte{marker}, 32)},
				TrustBoxes: [][]byte{bytes.Repeat([]byte{marker}, 26)},
			}
		}
		post := func(q ReportRequest, want error) {
			t.Helper()
			if _, err := c.handle("ready", q, r); !errors.Is(err, want) {
				t.Fatalf("ready error %v, want %v", err, want)
			}
		}
		time.Sleep(time.Second)
		qa, qb := ready(a, 1), ready(b, 2)
		post(qa, nil)
		post(qb, nil)
		sealed := c.progress
		for _, p := range c.members {
			s := r.streams[p.Entry]
			r.poll(s, time.Now()) // Initial switch.
			if ev, ok := r.poll(s, time.Now()); !ok || ev.State.VerifyReady {
				t.Fatal("unexpected verification state at 49 seconds")
			}
			q := Request{Entry: p.Entry, Round: c.id, Challenge: nonce()}
			if _, err := c.handle("readies", ReportRequest{Request: q}, r); !errors.Is(err, store.ErrConflict) ||
				c.rows[p.Entry].challenge != nil || s.changed || len(c.accepts) != 0 || c.progress != sealed {
				t.Fatal("early read registered a challenge or changed progress")
			}
		}
		time.Sleep(6 * time.Second)
		post(qa, nil)
		for _, field := range []string{"tags", "hash", "trust"} {
			q := qa
			switch field {
			case "tags":
				q.Data = make([]byte, 32)
			case "hash":
				q.Hash = make([]byte, 48)
			case "trust":
				q.TrustBoxes = [][]byte{make([]byte, 26)}
			}
			post(q, store.ErrConflict)
		}
		if c.readyCount != 2 || c.progress != sealed || c.verifyReady {
			t.Fatal("retry advanced or extended rotation")
		}
		renew := ReportRequest{
			Request:    Request{Entry: a.Entry, Session: r.session, Round: old.id, AudioBoxes: &[][]byte{nil}},
			TrustBoxes: [][]byte{reportPacket(8, 1)},
		}
		if _, err := r.permit(renew, time.Now()); err != nil {
			t.Fatal(err)
		}
		time.Sleep(5 * time.Second)
		r.refreshRounds(time.Now())
		in, err := c.inbox(b.Entry, true)
		if err != nil || !c.verifyReady || !bytes.Equal(in.Data, qa.Data) ||
			!slices.EqualFunc(in.TrustBoxes, qa.TrustBoxes, bytes.Equal) {
			t.Fatal("active update changed the sealed candidate")
		}
		renew.TrustBoxes[0] = reportPacket(9, 1)
		if _, err := r.permit(renew, time.Now()); err != nil {
			t.Fatal(err)
		}
		for _, p := range c.members {
			q := Request{Entry: p.Entry, Round: c.id, Challenge: p.Device}
			if _, err := c.handle("readies", ReportRequest{Request: q}, r); err != nil {
				t.Fatal(err)
			}
		}
		for _, q := range []ReportRequest{qa, qb} {
			q.Data, q.TrustBoxes = nil, nil
			q.RotateBoxes = rotationRow(c, q.Entry)
			if _, err := c.handle("accept", q, r); err != nil {
				t.Fatal(err)
			}
		}
		if !r.canCommit(c) {
			t.Fatal("late read blocked a valid rotation")
		}
		r.commit(c, time.Now())
		var replaced *RoundReplaced
		if _, err := r.permit(renew, time.Now()); !errors.As(err, &replaced) || replaced.Replacement != c.id {
			t.Fatal("missing same-roster replacement")
		}
		renew.Round = c.id
		renew.Entry = b.Entry
		renew.TrustBoxes[0] = reportPacket(1, 2)
		result, err := r.permit(renew, time.Now())
		if err != nil || result.(map[string]any)["trust_boxes"].([][]byte)[0] != nil {
			t.Fatal("cutover or late renewal carried old reports")
		}
	})
}

func TestReportRecoveryStartsWithEmptyMailboxes(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, b := reportPlace(1, true), reportPlace(2, true)
		r := liveRoom(a, b)
		old, revision := r.active.id, r.revision
		tick := func(at time.Duration) {
			time.Sleep(time.Until(r.active.start.Add(at)))
			r.refreshRounds(time.Now())
		}
		permit := func(p store.Place, round string, seq uint64, want []byte) {
			t.Helper()
			q := ReportRequest{
				Request:    Request{Entry: p.Entry, Session: r.session, Round: round, AudioBoxes: &[][]byte{nil}},
				TrustBoxes: [][]byte{reportPacket(seq, p.Device[0])},
			}
			result, err := r.permit(q, time.Now())
			if err != nil || !bytes.Equal(result.(map[string]any)["trust_boxes"].([][]byte)[0], want) {
				t.Fatalf("unexpected report during recovery, permit error %v", err)
			}
		}
		ready := func(p store.Place, marker byte) {
			t.Helper()
			c := r.next
			c.published = true
			c.rows[p.Entry] = &material{consented: true}
			q := ReportRequest{
				Request:    Request{Entry: p.Entry, Round: c.id, Hash: bytes.Repeat([]byte{marker}, 48), Data: make([]byte, 32)},
				TrustBoxes: [][]byte{bytes.Repeat([]byte{marker}, 26)},
			}
			if _, err := c.handle("ready", q, r); err != nil {
				t.Fatal(err)
			}
		}
		tick(Rotate - prepareAhead)
		scheduled := r.next.id
		ready(a, 1)
		tick(recoverAfter - time.Second)
		permit(a, old, 7, nil)
		tick(recoverAfter)
		recovery := r.next.id
		if recovery == scheduled || r.next.kind != "rotate" || r.next.readyCount != 0 {
			t.Fatal("recovery inherited the abandoned candidate")
		}
		permit(b, old, 9, reportPacket(7, a.Device[0]))
		ready(b, 2)
		if _, err := r.next.inbox(a.Entry, true); !errors.Is(err, store.ErrConflict) {
			t.Fatal("an abandoned row completed the recovery candidate")
		}
		tick(hardStop)
		c := r.next
		if r.active != nil || c.kind != "rebuild" || c.id == recovery || c.readyCount != 0 || r.revision != revision {
			t.Fatal("hard stop failed to isolate the same-roster rebuild")
		}
		ready(a, 3)
		ready(b, 3)
		for _, p := range c.members {
			q := ReportRequest{Request: Request{Entry: p.Entry, Round: c.id, Hash: c.hash}}
			if _, err := c.handle("accept", q, r); err != nil {
				t.Fatal(err)
			}
		}
		if !r.canCommit(c) {
			t.Fatal("fresh same-roster rebuild cannot commit")
		}
		r.commit(c, time.Now())
		permit(a, c.id, 1, nil)
		permit(b, c.id, 1, reportPacket(1, a.Device[0]))
	})
}

// reports.json supplies only the sealed rows here. Compare full HTTP bodies against
// the independent encoding in relay.json, never against regenerated output.
func TestRelayVectors(t *testing.T) {
	const dir = "../testv6/testdata/room-security-v1/"
	load := func(file string, v any) {
		t.Helper()
		data, err := os.ReadFile(dir + file)
		if err != nil {
			t.Fatal(err)
		}
		if err := json.Unmarshal(data, v); err != nil {
			t.Fatal(err)
		}
	}
	type sealedRows struct {
		Name, Round string
		Ready       []string `json:"candidate_rows_cbor"`
		Active      []string `json:"active_rows_cbor"`
	}
	var reports struct{ Cases []sealedRows }
	var relay struct {
		Clock int64 `json:"clock_ms"`
		Cases []struct {
			Name      string
			Recipient int
			Ready     string `json:"ready_cbor"`
			Readies   string `json:"readies_cbor"`
			Permit    string `json:"permit_cbor"`
			Reply     string `json:"permit_reply_cbor"`
		}
		Negative []struct {
			Reject, Op string
			Wire       string `json:"request_cbor"`
		}
	}
	load("reports.json", &reports)
	load("relay.json", &relay)
	if len(relay.Cases) != 4 || len(relay.Negative) != 4 {
		t.Fatal("missing relay cases")
	}
	decode := func(t *testing.T, wire string, dst any) {
		t.Helper()
		raw, err := hex.DecodeString(wire)
		if err != nil || httprequest.Decode(raw, dst) != nil {
			t.Fatal("invalid fixture CBOR")
		}
	}
	for _, tc := range relay.Cases {
		t.Run(tc.Name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				check := func(op string, value any, want string) {
					t.Helper()
					wire, err := httprequest.Encode(value)
					if err != nil || hex.EncodeToString(wire) != want {
						t.Fatal(op, "envelope differs from frozen CBOR", err)
					}
				}
				time.Sleep(time.Until(time.UnixMilli(relay.Clock)))
				now := time.Now()
				i := slices.IndexFunc(reports.Cases, func(row sealedRows) bool { return row.Name == tc.Name })
				if i < 0 {
					t.Fatal("missing sealed report rows")
				}
				rows := reports.Cases[i]
				n := len(rows.Ready)
				if len(rows.Active) != n || tc.Recipient < 0 || tc.Recipient >= n {
					t.Fatal("inconsistent report roster or recipient")
				}
				members := make([]store.Place, n)
				for j := range members {
					members[j] = reportPlace(byte(j+1), j != n-1)
				}
				var r *room
				if n == 1 {
					r = rosterRoom(members...)
				} else {
					r = liveRoom(members...)
				}
				r.session, r.revision = bytes.Repeat([]byte{0x42}, 32), uint64(n)
				qualify(t, r, members[n-1], now)
				r.refreshRounds(now)
				c := r.next
				if c == nil || len(c.members) != n {
					t.Fatal("candidate roster was not selected")
				}
				c.id, c.published = rows.Round, true
				request := func(i int) Request {
					return Request{Room: "room_lab", Entry: members[i].Entry, Round: rows.Round}
				}
				markers := func(from, size int) [][]byte {
					out := make([][]byte, 0, n-1)
					for to := range members {
						if from != to {
							out = append(out, bytes.Repeat([]byte{byte(10*from + to)}, size))
						}
					}
					return out
				}
				for j, m := range members {
					c.rows[m.Entry] = &material{consented: true}
					q := ReportRequest{Request: request(j)}
					q.Hash, q.Data = bytes.Repeat([]byte{0x44}, 48), bytes.Join(markers(j, 32), nil)
					decode(t, rows.Ready[j], &q.TrustBoxes)
					if j == tc.Recipient {
						check("ready", q, tc.Ready)
					}
					if _, err := c.handle("ready", q, r); err != nil {
						t.Fatal(err)
					}
				}
				inbox, err := c.handle("readies", ReportRequest{Request: request(tc.Recipient)}, r)
				if err != nil {
					t.Fatal(err)
				}
				check("readies", inbox, tc.Readies)
				for j := range members {
					q := ReportRequest{Request: request(j)}
					q.Hash = c.hash
					if _, err := c.handle("accept", q, r); err != nil {
						t.Fatal(err)
					}
				}
				if !r.canCommit(c) {
					t.Fatal("incomplete candidate")
				}
				r.commit(c, now)
				// Publish the other senders first so every direction is present.
				for offset := 1; offset <= n; offset++ {
					j := (tc.Recipient + offset) % n
					audio := markers(j, 37)
					q := ReportRequest{Request: request(j)}
					q.Session, q.AudioBoxes = r.session, &audio
					decode(t, rows.Active[j], &q.TrustBoxes)
					reply, err := r.permit(q, now)
					if err != nil {
						t.Fatal(err)
					}
					if j == tc.Recipient {
						check("permit", q, tc.Permit)
						check("permit reply", reply, tc.Reply)
					}
				}
			})
		})
	}
	for _, tc := range relay.Negative {
		t.Run(tc.Reject, func(t *testing.T) {
			var q ReportRequest
			decode(t, tc.Wire, &q)
			r := liveRoom(reportPlace(1, true), reportPlace(2, true))
			r.session, r.active.id = q.Session, q.Round
			var err error
			switch tc.Op {
			case "ready":
				c := candidate{members: r.members, published: true, rows: map[string]*material{q.Entry: {consented: true}}}
				_, err = c.handle(tc.Op, q, r)
			case "permit":
				_, err = r.permit(q, time.Now())
			default:
				t.Fatal("unknown relay operation")
			}
			if !errors.Is(err, store.ErrInvalid) {
				t.Fatal("expected invalid request", err)
			}
		})
	}
}
