package httpapi

import (
	"bytes"
	"database/sql"
	"encoding/hex"
	"errors"
	"slices"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func cutoverWire(t *testing.T, value any) []byte {
	t.Helper()
	wire, err := httprequest.Encode(value)
	waitOK(t, err)
	return wire
}

func TestSoloReportArraysRequired(t *testing.T) {
	a, _ := waitingClients(t, time.Minute, time.Minute)
	a.reserve(true)
	st := a.state()
	round := st.Candidate
	a.offer(round)
	q := group.Request{Room: "friends", Entry: a.entry, Round: round}
	a.op("consent", q, 200)
	a.op("publish", q, 200)
	q.Hash = make([]byte, 48)
	a.op("ready", q, 400)
	a.withBoxes("ready", q, nil, 400)
	a.withBoxes("ready", q, [][]byte{make([]byte, 26)}, 400)
	a.withBoxes("ready", q, [][]byte{}, 200)
	a.withBoxes("ready", q, [][]byte{}, 200)
	a.withBoxes("readies", group.Request{Round: round}, [][]byte{}, 400)
	wire := a.op("readies", group.Request{Round: round}, 200)
	if !bytes.Equal(wire, cutoverWire(t, map[string]any{"data": []byte{}, "trust_boxes": [][]byte{}})) {
		t.Fatal("noncanonical solo inbox")
	}
	a.withBoxes("accept", q, [][]byte{}, 400)
	a.op("accept", q, 200)
	q.Hash, q.Session, q.AudioBoxes = nil, st.Session, &[][]byte{}
	a.post("/room/group/permit", q, 400)
	a.withBoxes("permit", q, nil, 400)
	a.withBoxes("permit", q, permitBoxes(1, 1), 400)
	var lease map[string]any
	waitOK(t, httprequest.Decode(a.withBoxes("permit", q, [][]byte{}, 200), &lease))
	for _, key := range []string{"audio_boxes", "trust_boxes"} {
		if !bytes.Equal(cutoverWire(t, lease[key]), []byte{0x80}) {
			t.Fatal("missing empty array", key)
		}
	}
}

func TestReportHTTPEnvelopeValidation(t *testing.T) {
	a, d := waitingClients(t, time.Minute, time.Minute)
	a.admit()
	st, final := stageAddition(t, a, d)
	q := final
	q.Data = make([]byte, 32)
	a.op("ready", q, 400)
	for _, boxes := range [][][]byte{nil, {}, {nil}, {make([]byte, 25)}, {make([]byte, 27)}, permitBoxes(1, 1)} {
		a.withBoxes("ready", q, boxes, 400)
	}
	a.withBoxes("ready", q, [][]byte{make([]byte, 26)}, 409)
	d.op("accept", final, 200)
	renew := group.Request{Room: "friends", Entry: a.entry, Session: st.Session, Round: q.Round, AudioBoxes: &[][]byte{nil}}
	a.post("/room/group/permit", renew, 400)
	for _, boxes := range [][][]byte{
		nil, {}, {nil}, {make([]byte, 26)}, {make([]byte, 37)}, {make([]byte, 42)}, permitBoxes(1, 2),
		{bytes.Repeat([]byte{1}, 41)}, {bytes.Repeat([]byte{1}, 43)},
	} {
		a.withBoxes("permit", renew, boxes, 400)
	}
	wrongPeer := renew
	wrongPeer.Peer = d.entry
	a.withBoxes("permit", wrongPeer, permitBoxes(1, 1), 400)
	a.withBoxes("permit", renew, permitBoxes(1, 1), 200)
	a.withBoxes("permit", renew, permitBoxes(1, 1), 200)
	a.withBoxes("permit", renew, permitBoxes(2, 1), 409)
}

// Use distinct opaque rows to check routing through the HTTP handlers. Real
// endpoint tag verification lives in testv6. Leave just the applicant's
// final confirmation outstanding, even when that applicant is the creator.
func stageAddition(t *testing.T, people ...*waitingClient) (group.State, group.Request) {
	t.Helper()
	d := people[len(people)-1]
	d.reserve(true)
	st := d.state()
	report := d.report(st, people[0], "eligible", 1)
	report.Results = nil
	for _, p := range people[:len(people)-1] {
		p.post("/room/group/report", p.report(st, d, "eligible", 1), 200)
		report.Results = append(report.Results, d.report(st, p, "eligible", 1).Results...)
	}
	d.post("/room/group/report", report, 200)
	st = people[0].state()
	if st.CandidateKind != "add" || st.Base != st.Active || st.Active == "" || len(st.Target) != len(people) {
		t.Fatal("missing frozen addition")
	}
	round := st.Candidate
	for _, p := range people[:len(people)-1] {
		from, to := p, d
		if bytes.Compare(from.m.Device, to.m.Device) > 0 {
			from, to = to, from
		}
		for i, data := range [][]byte{
			cutoverWire(t, [][]byte{make([]byte, 1568), make([]byte, 1584)}),
			cutoverWire(t, [][]byte{make([]byte, 1568), make([]byte, 1584), make([]byte, 16)}),
			make([]byte, 80),
		} {
			from.op("pair", group.Request{Round: round, Session: st.Session, Peer: to.entry, Flight: i + 1, Data: data}, 200)
			from, to = to, from
		}
	}
	target := slices.Clone(people)
	slices.SortFunc(target, func(a, b *waitingClient) int { return strings.Compare(a.entry, b.entry) })
	for i, p := range target {
		if st.Target[i] != p.entry {
			t.Fatal("wrong target order")
		}
		entry, err := hex.DecodeString(p.entry)
		waitOK(t, err)
		ref := []byte{}
		var pkg []byte
		if i > 0 {
			ref = make([]byte, 48)
			pkg = []byte{0, 1, 0, 0x22, byte(i)}
		}
		offer := cutoverWire(t, [][]byte{entry, p.m.Device, bytes.Repeat(p.m.Device, 81), ref})
		p.op("offer", group.Request{Round: round, Data: offer, Package: pkg}, 200)
	}
	// Every source, destination and phase has a different marker.
	row := func(index int, ready, inbox bool) []byte {
		var tags []byte
		for other := range target {
			if other == index {
				continue
			}
			from, to := index, other
			if inbox {
				from, to = to, from
			}
			marker := byte(10*from + to)
			if ready {
				marker += 100
			}
			tags = append(tags, bytes.Repeat([]byte{marker}, 32)...)
		}
		return tags
	}
	boxes := func(tags []byte) [][]byte {
		out := make([][]byte, 0, len(tags)/32)
		for len(tags) > 0 {
			out = append(out, bytes.Repeat([]byte{tags[0] ^ 0xff}, 26))
			tags = tags[32:]
		}
		return out
	}
	read := func(op string, ready bool) {
		for i, p := range target {
			var got []byte
			want := row(i, ready, true)
			wire := p.op(op, group.Request{Round: round}, 200)
			if ready {
				var inbox group.Readies
				waitOK(t, httprequest.Decode(wire, &inbox))
				if !slices.EqualFunc(inbox.TrustBoxes, boxes(want), bytes.Equal) {
					t.Fatal("wrong directed trust report")
				}
				got = inbox.Data
			} else {
				waitOK(t, httprequest.Decode(wire, &got))
			}
			if !bytes.Equal(got, want) {
				t.Fatal("wrong directed tags", op)
			}
		}
	}
	for i, p := range target {
		p.op("consent", group.Request{Round: round, Data: row(i, false, false)}, 200)
	}
	read("consents", false)
	creator := target[0]
	creator.op("publish", group.Request{Round: round, Data: []byte{0, 1, 0, 3, 0, 0x22}}, 200)
	creator.op("welcome", group.Request{Round: round}, 403)
	target[1].op("packages", group.Request{Round: round, Peer: creator.entry}, 403)
	final := group.Request{Round: round, Hash: bytes.Repeat([]byte{byte(len(target))}, 48)}
	for i, p := range target {
		q := final
		q.Data = row(i, true, false)
		trust := boxes(q.Data)
		if i == len(target)-1 {
			p.op("accept", final, 409)
			p.op("readies", group.Request{Round: round}, 409)
			short := q
			short.Data = q.Data[:len(q.Data)-32]
			p.withBoxes("ready", short, trust, 400)
			wrong := q
			wrong.Hash = make([]byte, 48)
			p.withBoxes("ready", wrong, trust, 409)
			p.withBoxes("ready", q, trust[:len(trust)-1], 400)
		}
		p.withBoxes("ready", q, trust, 200)
		p.withBoxes("ready", q, trust, 200)
	}
	if !d.state().VerifyReady {
		t.Fatal("unanimous ready did not open confirmation")
	}
	read("readies", true)
	d.op("readies", group.Request{Round: round, Peer: people[0].entry}, 400)
	for _, p := range people[:len(people)-1] {
		p.op("accept", final, 200)
	}
	people[0].op("accept", final, 200)
	d.op("accept", group.Request{Round: round, Hash: make([]byte, 48)}, 409)
	d.op("accept", group.Request{Round: st.Active, Hash: final.Hash}, 409)
	return st, final
}

func sendCutoverChat(t *testing.T, p *waitingClient, st group.State) group.Request {
	t.Helper()
	entry, err := hex.DecodeString(p.entry)
	waitOK(t, err)
	head := cutoverWire(t, []any{6, st.Hash, entry, 0, 0})
	tags := []byte{}
	for i, m := range st.Members {
		if m.Entry != p.entry {
			tags = append(tags, byte(i))
			tags = append(tags, make([]byte, 32)...)
		}
	}
	q := group.Request{Round: st.Active, Data: cutoverWire(t, [][]byte{head, make([]byte, 17), tags})}
	p.op("chat", q, 200)
	return q
}

func TestAdditionOrderedCommit(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ps := roomClients(t, 5*time.Minute, 3*time.Minute, 6)
		a, b, d, e, f := ps[0], ps[1], ps[3], ps[4], ps[5]
		solo := a.admit()
		if a.event().CandidateKind != "first" {
			t.Fatal("missing first switch")
		}
		for i := 1; i < 3; i++ {
			time.Sleep(time.Second)
			_, q := stageAddition(t, ps[:i+1]...)
			ps[i].op("accept", q, 200)
			for _, p := range ps[:i+1] {
				if ev := p.event(); ev.Kind != "switch" || ev.Round != q.Round {
					t.Fatal("missing intermediate switch")
				}
			}
		}
		time.Sleep(time.Second)
		e.reserve(true)
		st, final := stageAddition(t, ps[:4]...)
		f.reserve(true)
		f.tunnel.server.groups.Unsubscribe(f.stream)
		// An alias may be allocated while the roster is frozen.
		alias, err := a.tunnel.server.store.MediaAlias(t.Context(), a.m, "friends", a.entry)
		waitOK(t, err)
		e.op("accept", final, 403)
		e.op("readies", group.Request{Round: final.Round}, 403)
		d.op("chat", group.Request{Round: st.Active}, 403)
		d.op("permit", group.Request{Round: st.Active, Session: st.Session}, 403)
		for _, p := range ps[:4] {
			p.op("permit", group.Request{Round: final.Round, Session: st.Session}, 403)
		}
		oldBoxes := [][]byte{make([]byte, 37), make([]byte, 37)}
		old := group.Request{Round: st.Active, Session: st.Session, AudioBoxes: &oldBoxes}
		three := make([][]byte, 3)
		fresh := group.Request{Round: final.Round, Session: st.Session, AudioBoxes: &three}
		if got := a.op("permit", group.Request{Round: st.Active, AudioBoxes: &oldBoxes}, 400); !bytes.Equal(got, cutoverWire(t, "INVALID")) {
			t.Fatal("missing session must fail validation")
		}
		wrongSession := group.Request{Round: st.Active, Session: make([]byte, 32), AudioBoxes: &oldBoxes}
		if got := a.op("permit", wrongSession, 409); !bytes.Equal(got, cutoverWire(t, "CONFLICT")) {
			t.Fatal("session conflict claimed a replacement")
		}
		a.op("permit", group.Request{Round: st.Active, Session: st.Session, AudioBoxes: &three}, 400)
		a.withBoxes("permit", old, permitBoxes(1, 3), 400)
		a.withBoxes("permit", old, permitBoxes(1, 1), 400)
		published := map[string]bool{}
		readPermit := func(p *waitingClient, q group.Request, n int) {
			var reply map[string]any
			waitOK(t, httprequest.Decode(p.op("permit", q, 200), &reply))
			boxes := reply["audio_boxes"].([]any)
			trust := reply["trust_boxes"].([]any)
			if len(trust) != n-1 {
				t.Fatal("wrong permit trust audience")
			}
			// Distinct from the all-null audio bootstrap. In the new round,
			// nothing from the old roster may be delivered, even for survivors.
			target := st.Target
			if n == 3 {
				target = make([]string, len(st.Members))
				for i, m := range st.Members {
					target[i] = m.Entry
				}
			}
			for _, from := range ps[:n] {
				if p == from {
					continue
				}
				peers := slices.DeleteFunc(slices.Clone(target), func(id string) bool { return id == p.entry })
				in := trust[slices.Index(peers, from.entry)]
				if !published[from.entry] {
					if in != nil {
						t.Fatal("stale report on a fresh round")
					}
					continue
				}
				others := slices.DeleteFunc(slices.Clone(target), func(id string) bool { return id == from.entry })
				want := permitBoxes(from.m.Device[0], n-1)[slices.Index(others, p.entry)]
				if !bytes.Equal(in.([]byte), want) {
					t.Fatal("wrong directed activity report")
				}
			}
			published[p.entry] = true
			if reply["entry_id"] != p.entry || !bytes.Equal(reply["session"].([]byte), st.Session) || reply["round"] != q.Round || len(boxes) != n-1 {
				t.Fatal("wrong permit scope")
			}
			progress := reply["rotation"].(map[any]any)
			if progress["members"] != uint64(n) {
				t.Fatal("wrong active count")
			}
			if n == 3 {
				if progress["candidate"] != final.Round || progress["base"] != st.Active || progress["candidate_kind"] != "add" ||
					progress["target_count"] != uint64(4) || progress["ready"] != uint64(4) || progress["accepted"] != uint64(3) ||
					progress["verify_ready"] != true || progress["next_in_ms"].(uint64) == 0 {
					t.Fatal("wrong pending progress")
				}
			} else if progress["candidate"] != nil || progress["number"] != uint64(1) || progress["reason"] != "members_changed" ||
				!slices.Equal(boxes, []any{nil, nil, nil}) {
				t.Fatal("carried prior mailbox or progress into new round")
			}
		}
		for _, p := range ps[:3] {
			readPermit(p, old, 3)
		}
		if view := d.state(); view.Active != "" || view.Base != "" || len(view.Waiting) != 1 || !view.VerifyReady {
			t.Fatal("premature promotion")
		}
		if view := e.state(); view.Candidate != "" || len(view.Members) != 3 {
			t.Fatal("unrelated applicant saw preparation")
		}
		chat := sendCutoverChat(t, b, st)
		d.op("accept", final, 200)
		d.op("accept", final, 200)
		b.op("chat", chat, 403)
		// Read the HTTP replacement before draining a single switch.
		var replaced group.RoundReplaced
		waitOK(t, httprequest.Decode(a.op("permit", old, 409), &replaced))
		if replaced.Code != "ROUND_REPLACED" || replaced.Entry != a.entry || !bytes.Equal(replaced.Session, st.Session) ||
			replaced.Round != st.Active || replaced.Replacement != final.Round || !bytes.Equal(replaced.Hash, final.Hash) {
			t.Fatal("wrong replacement")
		}
		if got := d.op("permit", old, 403); !bytes.Equal(got, cutoverWire(t, "DENIED")) {
			t.Fatal("new member received details of the previous round")
		}
		empty := [][]byte{}
		a.op("permit", group.Request{Round: solo, Session: st.Session, AudioBoxes: &empty}, 403)
		a.op("permit", group.Request{Round: st.Active, Session: st.Session, AudioBoxes: &three}, 400)
		a.withBoxes("permit", old, permitBoxes(1, 3), 400)
		a.withBoxes("permit", old, permitBoxes(1, 1), 400)
		a.withBoxes("permit", old, [][]byte{make([]byte, 42), make([]byte, 42)}, 400)
		a.withBoxes("permit", group.Request{Round: st.Active, Session: st.Session, AudioBoxes: &three}, permitBoxes(1, 2), 400)
		a.op("permit", wrongSession, 409)
		e.op("permit", fresh, 403)
		current := a.state()
		if current.Revision != st.Revision+1 || len(current.Members) != 4 || len(current.Waiting) != 1 || current.Waiting[0].Entry != e.entry ||
			current.Active != final.Round || current.Candidate != "" {
			t.Fatal("did not admit exactly D")
		}
		clear(published)
		for _, p := range ps[:4] {
			readPermit(p, fresh, 4)
		}
		sendCutoverChat(t, b, current)
		time.Sleep(280 * time.Millisecond)
		for _, p := range ps[:4] {
			wantGrace := int64(720)
			if p == ps[2] {
				time.Sleep(720 * time.Millisecond) // This reader reaches the exact cutoff.
				wantGrace = 0
			}
			if p != b && p != d {
				if ev := p.event(); ev.Kind != "chat" || ev.Round != st.Active {
					t.Fatal("missing old chat")
				}
			}
			ev := p.event()
			if ev.Kind != "switch" || ev.State != nil || ev.Round != final.Round || ev.CandidateKind != "add" || ev.Revision != current.Revision ||
				!bytes.Equal(ev.Session, st.Session) || !bytes.Equal(ev.Hash, final.Hash) || !slices.Equal(ev.Target, st.Target) || len(ev.Members) != 4 {
				t.Fatal("wrong ordered decision")
			}
			for i, m := range ev.Members {
				if !m.Admitted || m.Entry != ev.Target[i] || m.Entry == a.entry && m.Alias != alias {
					t.Fatal("wrong committed identity or alias")
				}
			}
			if p == d {
				if ev.Base != "" || ev.OldReceiveMS != 0 {
					t.Fatal("applicant inherited old authority")
				}
			} else if ev.Base != st.Active || ev.OldReceiveMS != wantGrace {
				t.Fatal("queue delay not charged")
			}
			if view := p.next(); view.Active != final.Round || len(view.Waiting) != 1 {
				t.Fatal("snapshot crossed decision")
			}
			if p != b {
				if msg := p.event(); msg.Kind != "chat" || msg.Round != final.Round {
					t.Fatal("missing new chat")
				}
			}
		}
		if view := e.next(); view.Active != "" || len(view.Members) != 4 || len(view.Waiting) != 1 || len(view.Waiting[0].Pairs) != 4 {
			t.Fatal("E received a switch or stale roster")
		}
		places, err := a.tunnel.server.store.Places(t.Context(), "friends")
		waitOK(t, err)
		if len(places) != 5 {
			t.Fatal("wrong occupancy")
		}
		for _, p := range places {
			if p.Admitted == (p.Entry == e.entry) {
				t.Fatal("wrong SQL promotion")
			}
		}
	})
}

func TestAdditionFullStreamBeforeCommit(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ps := roomClients(t, 5*time.Minute, 3*time.Minute, 3)
		a, b, d := ps[0], ps[1], ps[2]
		a.admit()
		a.event()
		_, q := stageAddition(t, a, b)
		b.op("accept", q, 200)
		a.event()
		b.event()
		time.Sleep(time.Second)
		st, final := stageAddition(t, a, b, d)
		// B initiated its pair with D and received only the second flight.
		b.next()
		if ev := b.event(); ev.Kind != "pair" || ev.Flight != 2 {
			t.Fatal("missing second flight")
		}
		time.Sleep(time.Second)
		for range 32 {
			sendCutoverChat(t, a, st)
		}
		d.op("accept", final, 429)
		// Losing B retires the original roster. No switch or SQL promotion
		// may have reached the other streams before detecting the full one.
		if view := a.next(); view.Active != "" || view.CandidateKind != "rebuild" || !slices.Equal(view.Target, []string{a.entry}) {
			t.Fatal("partial switch on a full stream")
		}
		if view := d.next(); view.Active != "" || len(view.Members) != 1 || len(view.Waiting) != 1 || view.Waiting[0].Entry != d.entry {
			t.Fatal("applicant was promoted despite a full stream")
		}
	})
}

func TestAdditionFinalConfirmation(t *testing.T) {
	for _, mode := range []string{"withdraw first", "withdraw after", "disconnect after", "unavailable", "revoke after", "rollback", "write crosses budget"} {
		t.Run(mode, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				a, d := waitingClients(t, 5*time.Minute, 3*time.Minute)
				old := a.admit()
				a.event()
				if mode == "write crosses budget" {
					time.Sleep(50 * time.Second)
				}
				st, q := stageAddition(t, a, d)
				db, err := sql.Open("sqlite", a.tunnel.server.store.Path())
				waitOK(t, err)
				defer db.Close()
				exec := func(stmt string, args ...any) {
					t.Helper()
					_, err := db.Exec(stmt, args...)
					waitOK(t, err)
				}
				leave := func(want string) {
					var got map[string]string
					waitOK(t, httprequest.Decode(d.post("/room/leave", roomAccess{Room: "friends", Entry: d.entry}, 200), &got))
					if got["entry_id"] != d.entry || got["released"] != want {
						t.Fatal("wrong withdrawal receipt")
					}
				}
				empty := [][]byte{}
				renew := group.Request{Round: old, Session: st.Session, AudioBoxes: &empty}
				switch mode {
				case "withdraw first":
					leave("reservation")
					a.op("accept", q, 409)
					d.op("accept", q, 403)
				case "unavailable":
					a.post("/room/group/report", a.report(st, d, "unavailable", 2), 200)
					d.op("accept", q, 403)
				case "rollback":
					exec("CREATE TRIGGER reject_join AFTER INSERT ON room_admissions BEGIN SELECT RAISE(ABORT,'fixture'); END")
					d.op("accept", q, 500)
					if view := d.state(); view.Active != "" || len(view.Waiting) != 1 {
						t.Fatal("partial admission")
					}
					a.op("permit", renew, 200)
					if view := a.next(); view.Active != old {
						t.Fatal("failed transaction published a decision")
					}
					exec("DROP TRIGGER reject_join")
					d.op("accept", q, 200)
					if ev := a.event(); ev.Kind != "switch" || ev.Round != q.Round {
						t.Fatal("retry failed")
					}
					return
				case "write crosses budget":
					// The earlier rotation budget ends at 56 s. Enter the write
					// before that point, then finish after it. The SQL decision wins.
					time.Sleep(5 * time.Second)
					exec("CREATE TRIGGER delay_join AFTER INSERT ON room_admissions BEGIN SELECT test_delay_admission(); END")
					d.op("accept", q, 200)
					a.op("permit", renew, 409)
					if ev := a.event(); ev.Kind != "switch" || ev.Round != q.Round || ev.Base != old {
						t.Fatal("lost committed decision")
					}
					if a.state().Active != q.Round {
						t.Fatal("rolled back after successful promotion")
					}
					return
				default:
					d.op("accept", q, 200)
					switch mode {
					case "withdraw after":
						leave("admission")
					case "disconnect after":
						d.tunnel.server.groups.Unsubscribe(d.stream)
					case "revoke after":
						exec("INSERT INTO revocations(member_id,device,revision) VALUES(?,?,100)", d.m.ID, d.m.Device)
					}
					a.op("permit", renew, 403)
					boxes := [][]byte{nil}
					a.op("permit", group.Request{Round: q.Round, Session: st.Session, AudioBoxes: &boxes}, 403)
					a.op("accept", q, 409)
					if view := a.next(); view.Active != "" || view.CandidateKind != "rebuild" || len(view.Target) != 1 || view.Target[0] != a.entry {
						t.Fatal("removal replayed a queued switch or revived an old round")
					}
					return
				}
				a.op("permit", renew, 200)
				if view := a.next(); view.Active != old || view.Candidate != "" || view.Revision != st.Revision {
					t.Fatal("cancellation affected the live round")
				}
			})
		})
	}
}

func TestAdditionRacesWithdrawal(t *testing.T) {
	a, d := waitingClients(t, 5*time.Minute, 3*time.Minute)
	old := a.admit()
	a.event()
	st, q := stageAddition(t, a, d)
	q.Room, q.Entry = "friends", d.entry
	server := a.tunnel.server
	start := make(chan struct{})
	done := make(chan error, 1)
	go func() {
		<-start
		_, err := server.groups.Handle(t.Context(), d.m, "accept", group.ReportRequest{Request: q})
		done <- err
	}()
	close(start)
	released, err := server.store.Leave(t.Context(), d.m, q.Room, q.Entry)
	waitOK(t, err)
	confirmed := <-done
	view := a.next()
	switch released {
	case "reservation":
		if !(errors.Is(confirmed, store.ErrDenied) || errors.Is(confirmed, store.ErrConflict)) || view.Active != old || view.Revision != st.Revision || view.Candidate != "" {
			t.Fatal("withdrawal won but affected the original round", confirmed)
		}
	case "admission":
		if confirmed != nil || view.Active != "" || view.Revision != st.Revision+2 || view.CandidateKind != "rebuild" {
			t.Fatal("promotion won but departure did not retire both rounds", confirmed)
		}
	default:
		t.Fatal("neither transaction accounted for the entry")
	}
}
