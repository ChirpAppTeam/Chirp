package httpapi

import (
	"bytes"
	"database/sql"
	"encoding/hex"
	"io"
	"net/http"
	"net/http/httptest"
	"slices"
	"testing"
	"testing/synctest"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
)

// The first two members have already paired. Ready, Q and accept use
// different markers. Only the recipient can interpret the opaque boxes.
func readyRotation(t *testing.T, people ...*waitingClient) (group.State, []group.Request, []group.Request) {
	t.Helper()
	st := people[0].state()
	if st.CandidateKind != "rotate" || st.Active == "" || st.Base != st.Active || len(st.Target) != len(people) {
		t.Fatal("expected a same-roster candidate")
	}
	var creator *waitingClient
	for _, p := range people {
		id, err := hex.DecodeString(p.entry)
		waitOK(t, err)
		ref := []byte{}
		var pkg []byte
		if p.entry == st.Creator {
			creator = p
		} else {
			ref = make([]byte, 48)
			pkg = []byte{0, 1, 0, 0x22}
		}
		data := cutoverWire(t, [][]byte{id, p.m.Device, bytes.Repeat(p.m.Device, 81), ref})
		p.op("offer", group.Request{Round: st.Candidate, Data: data, Package: pkg}, 200)
	}
	n := len(people) - 1
	for _, p := range people {
		p.op("consent", group.Request{Round: st.Candidate, Data: make([]byte, 32*n)}, 200)
	}
	var welcome []byte
	if n > 0 {
		welcome = []byte{0, 1, 0, 3, 0, 0x22}
	}
	creator.op("publish", group.Request{Round: st.Candidate, Data: welcome}, 200)
	reads := make([]group.Request, len(people))
	finals := make([]group.Request, len(people))
	for i, p := range people {
		q := group.Request{Round: st.Candidate, Hash: bytes.Repeat([]byte{55}, 48)}
		trust, boxes := make([][]byte, n), make([][]byte, n)
		for j := range n {
			trust[j] = bytes.Repeat([]byte{byte(10*i + j)}, 26)
			boxes[j] = bytes.Repeat([]byte{byte(100 + 10*i + j)}, 35)
		}
		q.Data = bytes.Repeat([]byte{byte(i + 1)}, 32*n)
		p.withBoxes("ready", q, trust, 200)
		reads[i] = group.Request{Round: q.Round, Challenge: bytes.Repeat([]byte{byte(77 + i)}, 32)}
		q.Data, q.RotateBoxes = nil, &boxes
		finals[i] = q
	}
	return st, reads, finals
}

func admitPair(t *testing.T, a, b *waitingClient) {
	t.Helper()
	a.admit()
	a.event()
	_, add := stageAddition(t, a, b)
	b.op("accept", add, 200)
	for _, p := range []*waitingClient{a, b} {
		if ev := p.event(); ev.CandidateKind != "add" || ev.RotateInit != nil {
			t.Fatal("wrong addition decision")
		}
		p.next()
	}
}

func TestRotationSoloValidationAndThrottle(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a := roomClients(t, time.Minute, time.Minute, 1)[0]
		a.reserve(true)
		first := a.state()
		a.offer(first.Candidate)
		a.op("readies", group.Request{Round: first.Candidate, Challenge: make([]byte, 32)}, 400)
		a.op("accept", group.Request{Round: first.Candidate, Hash: make([]byte, 48), RotateBoxes: &[][]byte{}}, 400)
		a.finishSolo(first)
		if a.event().RotateInit != nil {
			t.Fatal("first carried rotate_init")
		}
		time.Sleep(group.Rotate)
		st, reads, finals := readyRotation(t, a)
		q := finals[0]
		missing := q
		missing.RotateBoxes = nil
		a.op("accept", missing, 400)
		a.post("/room/group/accept", map[string]any{"room": "friends", "entry_id": a.entry, "round": q.Round, "hash": q.Hash, "rotate_boxes": nil}, 400)
		a.post("/room/group/readies", map[string]any{"room": "friends", "entry_id": a.entry, "round": q.Round, "challenge": nil}, 400)
		a.op("readies", group.Request{Round: q.Round}, 400)
		a.op("readies", q, 400)
		a.op("accept", group.Request{Round: q.Round, Hash: q.Hash, Challenge: reads[0].Challenge, RotateBoxes: q.RotateBoxes}, 400)
		a.op("state", group.Request{RotateBoxes: q.RotateBoxes}, 400)
		a.op("permit", group.Request{Session: st.Session, Round: st.Active, AudioBoxes: &[][]byte{}, Challenge: reads[0].Challenge}, 400)
		a.withBoxes("ready", q, [][]byte{}, 400)
		time.Sleep(2 * time.Second) // Refill the 48-token stream burst.
		for range 46 {
			a.op("readies", reads[0], 200)
		}
		a.op("readies", reads[0], 429)
		a.op("accept", q, 429)
		if v := a.next(); v.Active != st.Active || len(v.RotateChallenges) != 1 || !bytes.Equal(v.RotateChallenges[0], reads[0].Challenge) {
			t.Fatal("throttled confirmation committed or lost Q")
		}
		a.op("permit", group.Request{Session: st.Session, Round: st.Active, AudioBoxes: &[][]byte{}}, 200)
		sendCutoverChat(t, a, st)
		time.Sleep(100 * time.Millisecond)
		a.op("accept", q, 200)
		a.op("accept", q, 429)
		time.Sleep(time.Second)
		a.op("accept", q, 200)
		a.op("accept", missing, 400)
		ev := a.event()
		if ev.RotateInit == nil || ev.RotateInit.RotateBoxes == nil || len(ev.RotateInit.RotateBoxes) != 0 ||
			ev.RotateInit.Grant.TTLMS != 2000 || ev.OldReceiveMS != 0 || a.next().Active != q.Round {
			t.Fatal("solo retry issued a fresh decision or grant")
		}
	})
}

func TestRotationRecovery(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a := roomClients(t, time.Minute, time.Minute, 1)[0]
		base := a.admit()
		a.event()
		time.Sleep(group.Rotate)
		_, reads, finals := readyRotation(t, a)
		a.op("readies", reads[0], 200)
		time.Sleep(30 * time.Second)
		st, newReads, newFinals := readyRotation(t, a)
		if st.Base != base || st.RotateChallenges != nil || st.Candidate == reads[0].Round {
			t.Fatal("recovery inherited challenges")
		}
		a.op("accept", finals[0], 409)
		a.op("accept", newFinals[0], 409)
		newReads[0].Challenge[0] ^= 1
		a.op("readies", newReads[0], 200)
		a.op("accept", newFinals[0], 200)
		ev := a.event()
		if ev.Round != st.Candidate || ev.RotateInit == nil || ev.RotateInit.Grant != nil || !bytes.Equal(ev.RotateInit.Challenge, newReads[0].Challenge) {
			t.Fatal("recovery issued scheduled grant or reused challenge")
		}
		var grant map[string]any
		waitOK(t, httprequest.Decode(cutoverWire(t, ev.RotateInit), &grant))
		if g, ok := grant["grant"]; !ok || g != nil {
			t.Fatal("grant must be explicit null")
		}
		a.op("permit", group.Request{Round: st.Candidate, Session: st.Session, AudioBoxes: &[][]byte{}}, 200)
	})
}

type lostConfirmation struct {
	*httptest.ResponseRecorder
	attempted bool
}

func (w *lostConfirmation) Write([]byte) (int, error) {
	w.attempted = true
	return 0, io.ErrClosedPipe
}

func (p *waitingClient) loseConfirmation(q group.Request) {
	p.t.Helper()
	q.Room, q.Entry = "friends", p.entry
	body := bytes.NewReader(cutoverWire(p.t, q))
	req := httptest.NewRequestWithContext(p.t.Context(), http.MethodPost, "/room/group/accept", body)
	req.Header.Set("Content-Type", "application/cbor")
	w := &lostConfirmation{ResponseRecorder: httptest.NewRecorder()}
	p.tunnel.ServeHTTP(w, req)
	if w.Code != 200 || !w.attempted || w.Body.Len() != 0 {
		p.t.Fatal("expected a lost success reply")
	}
}

func TestRotationHTTPConfirmation(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ps := roomClients(t, 5*time.Minute, 3*time.Minute, 3)
		a, b, d := ps[0], ps[1], ps[2]
		admitPair(t, a, b)
		time.Sleep(49 * time.Second)
		d.reserve(true)
		st, reads, finals := readyRotation(t, a, b)
		early := reads[0]
		early.Challenge = make([]byte, 32)
		if got := a.op("readies", early, 409); !bytes.Equal(got, cutoverWire(t, "CONFLICT")) {
			t.Fatal("early read was not a conflict")
		}
		if a.next().VerifyReady || a.state().RotateChallenges != nil {
			t.Fatal("early read opened verification")
		}
		time.Sleep(11 * time.Second)
		if !a.state().VerifyReady || !b.next().VerifyReady {
			t.Fatal("confirmation did not open")
		}
		for _, challenge := range [][]byte{nil, make([]byte, 31), make([]byte, 33)} {
			a.op("readies", group.Request{Round: st.Candidate, Challenge: challenge}, 400)
		}
		a.op("readies", group.Request{Round: st.Candidate, Challenge: reads[0].Challenge, Peer: b.entry}, 400)
		in := a.op("readies", reads[0], 200)
		if !bytes.Equal(in, a.op("readies", reads[0], 200)) {
			t.Fatal("readies changed on retry")
		}
		a.op("readies", reads[1], 409)
		b.op("readies", reads[0], 409)
		a.op("accept", finals[0], 409)
		if b.state().RotateChallenges != nil {
			t.Fatal("published partial row")
		}
		b.op("readies", reads[1], 200)
		qs := make([][]byte, 2)
		for i, p := range ps[:2] {
			qs[slices.Index(st.Target, p.entry)] = reads[i].Challenge
		}
		for _, p := range ps[:2] {
			for _, v := range []group.State{p.next(), p.state(), p.state()} {
				if v.Candidate != st.Candidate || !v.VerifyReady || !slices.EqualFunc(v.RotateChallenges, qs, bytes.Equal) {
					t.Fatal("state or coalesced stream lost Q")
				}
			}
		}
		if v := d.next(); v.Active != "" || v.Candidate != "" || v.RotateChallenges != nil {
			t.Fatal("applicant saw rotation")
		}
		d.op("readies", reads[0], 403)
		d.op("accept", finals[0], 403)
		for _, bad := range [][][]byte{nil, {}, {nil}, {make([]byte, 34)}, {make([]byte, 36)}, {make([]byte, 35), make([]byte, 35)}} {
			q := finals[0]
			q.RotateBoxes = &bad
			a.op("accept", q, 400)
		}
		old := group.Request{Round: st.Active, Session: st.Session, AudioBoxes: &[][]byte{nil}}
		a.op("permit", old, 200)
		a.loseConfirmation(finals[0])
		changed := finals[0]
		changed.RotateBoxes = finals[1].RotateBoxes
		wrongHash := finals[0]
		wrongHash.Hash = make([]byte, 48)
		retry := func() {
			t.Helper()
			if got := a.op("accept", finals[0], 200); !bytes.Equal(got, []byte{0xa0}) {
				t.Fatal("retry body")
			}
			a.op("accept", changed, 409)
			a.op("accept", wrongHash, 409)
		}
		retry()
		if view := a.state(); view.Active != st.Active || !slices.EqualFunc(view.RotateChallenges, qs, bytes.Equal) {
			t.Fatal("partial or duplicate acceptance changed the round")
		}
		a.op("permit", group.Request{Round: st.Candidate, Session: st.Session, AudioBoxes: &[][]byte{nil}}, 403)
		sendCutoverChat(t, b, st)
		b.loseConfirmation(finals[1])
		if v := a.state(); v.Active != st.Candidate || v.RotateChallenges != nil || v.Candidate != "" {
			t.Fatal("query did not advance")
		}
		a.op("readies", reads[0], 409)
		var replaced group.RoundReplaced
		waitOK(t, httprequest.Decode(a.op("permit", old, 409), &replaced))
		if replaced.Replacement != st.Candidate || replaced.Entry != a.entry {
			t.Fatal("wrong replaced permit")
		}
		time.Sleep(350 * time.Millisecond)
		retry()
		b.op("accept", finals[1], 200)
		checkSwitch := func(p *waitingClient, i int, ttl int64) {
			t.Helper()
			ev := p.event()
			init := ev.RotateInit
			if ev.Kind != "switch" || ev.Round != st.Candidate || init == nil || init.Entry != p.entry || !bytes.Equal(init.Challenge, reads[i].Challenge) ||
				!slices.EqualFunc(init.RotateBoxes, *finals[1-i].RotateBoxes, bytes.Equal) || ev.OldReceiveMS != max(0, ttl-2000) {
				t.Fatal("wrong recipient, row or deadline")
			}
			if ttl == 0 && init.Grant != nil || ttl > 0 && (init.Grant == nil || init.Grant.TTLMS != ttl || init.Grant.Rotation.ServerMS != time.Now().UnixMilli()) {
				t.Fatal("grant renewed by retry")
			}
			if v := p.next(); v.Active != st.Candidate {
				t.Fatal("retry queued a second decision")
			}
		}
		checkSwitch(b, 1, 2650)
		if ev := a.event(); ev.Kind != "chat" || ev.Round != st.Active {
			t.Fatal("decision overtook chat")
		}
		time.Sleep(2650 * time.Millisecond)
		retry()
		checkSwitch(a, 0, 0)
		fresh := old
		fresh.Round = st.Candidate
		var reply map[string]any
		waitOK(t, httprequest.Decode(a.op("permit", fresh, 200), &reply))
		for _, field := range []string{"trust_boxes", "audio_boxes"} {
			if !bytes.Equal(cutoverWire(t, reply[field]), []byte{0x81, 0xf6}) {
				t.Fatal("nonempty new mailbox")
			}
		}
	})
}

func TestRotationRequestLimits(t *testing.T) {
	for _, op := range []string{"readies", "accept"} {
		t.Run(op, func(t *testing.T) {
			p := roomClients(t, time.Minute, time.Minute, 1)[0]
			body := bytes.NewReader(make([]byte, 8192))
			req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/room/group/"+op, body)
			req.Header.Set("Content-Type", "application/cbor")
			w := httptest.NewRecorder()
			p.tunnel.ServeHTTP(w, req)
			if w.Code != 400 || body.Len() != 8192-4097 {
				t.Fatal("expected 4 KiB limit plus one overflow byte")
			}
		})
	}
}

func TestRotationInvalidation(t *testing.T) {
	for _, mode := range []string{"disconnect", "revoked_before_commit", "revoked", "reentry", "queue_full"} {
		t.Run(mode, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				a, b := waitingClients(t, time.Minute, time.Minute)
				admitPair(t, a, b)
				time.Sleep(group.Rotate)
				st, reads, finals := readyRotation(t, a, b)
				a.op("readies", reads[0], 200)
				b.op("readies", reads[1], 200)
				a.op("accept", finals[0], 200)
				revoke := func() {
					db, err := sql.Open("sqlite", b.tunnel.server.store.Path())
					waitOK(t, err)
					defer db.Close()
					_, err = db.Exec("INSERT INTO revocations(member_id,device,revision) VALUES(?,?,100)", b.m.ID, b.m.Device)
					waitOK(t, err)
				}
				if mode == "revoked_before_commit" {
					revoke()
					b.op("accept", finals[1], 403)
				} else if mode == "queue_full" {
					time.Sleep(time.Second)
					for range 32 {
						sendCutoverChat(t, a, st)
					}
					a.op("accept", finals[0], 200)
					b.op("accept", finals[1], 429)
				} else {
					b.op("accept", finals[1], 200)
					switch mode {
					case "disconnect":
						b.tunnel.server.groups.Unsubscribe(b.stream)
					case "revoked":
						revoke()
					case "reentry":
						old := b.entry
						b.post("/room/leave", roomAccess{Room: "friends", Entry: old}, 200)
						b.reserve(true)
						if b.entry == old || b.next().RotateChallenges != nil {
							t.Fatal("reused entry")
						}
						b.op("accept", finals[1], 403)
						b.post("/room/group/accept", group.Request{Room: "friends", Entry: old, Round: st.Candidate, Hash: finals[1].Hash, RotateBoxes: finals[1].RotateBoxes}, 403)
					}
				}
				if v := a.next(); v.Active != "" || v.CandidateKind != "rebuild" || len(v.Members) != 1 || v.RotateChallenges != nil {
					t.Fatal("delivered an invalid decision or snapshot")
				}
				a.op("accept", finals[0], 409)
				a.op("permit", group.Request{Round: st.Candidate, Session: st.Session, AudioBoxes: &[][]byte{nil}}, 403)
			})
		})
	}
}
