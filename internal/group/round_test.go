package group

import (
	"bytes"
	"encoding/hex"
	"errors"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"golang.org/x/time/rate"
)

func TestAudioReportsAreScopedToTheRoundAndExpireWithPermits(t *testing.T) {
	now := time.Now()
	round := active{entries: []string{"a", "b", "c"}}
	update := func(a *active, entry string, boxes [][]byte, at time.Time) [][]byte {
		t.Helper()
		got, err := a.audioSnapshot(entry, &boxes, at, 3*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		return got
	}
	ab, ac, newer := bytes.Repeat([]byte{1}, 37), bytes.Repeat([]byte{2}, 37), bytes.Repeat([]byte{3}, 37)
	empty := [][]byte{nil, nil}
	if got := update(&round, "a", [][]byte{ab, ac}, now); len(got) != 2 || got[0] != nil || got[1] != nil {
		t.Fatal(got)
	}
	first := update(&round, "b", [][]byte{ab, newer}, now)
	if len(first) != 2 || !bytes.Equal(first[0], ab) || first[1] != nil {
		t.Fatal(first)
	}
	if got := update(&round, "c", empty, now); !bytes.Equal(got[0], ac) || !bytes.Equal(got[1], newer) {
		t.Fatal(got)
	}
	update(&round, "a", [][]byte{ab, newer}, now.Add(time.Second))
	if got := update(&round, "c", empty, now.Add(3*time.Second)); !bytes.Equal(got[0], newer) || got[1] != nil || !bytes.Equal(first[0], ab) {
		t.Fatal(got)
	}
	fresh := active{entries: round.entries}
	for _, got := range [][][]byte{update(&fresh, "c", empty, now), update(&round, "c", empty, now.Add(4*time.Second))} {
		if got[0] != nil || got[1] != nil {
			t.Fatal("stale mailbox", got)
		}
	}
	for _, bad := range [][][]byte{nil, {}, {ab}, {ab, nil}, {nil, ac}, {ab[:33], ac}, {ab, append(ac, 0)}, {ab, {}}} {
		if _, err := round.audioSnapshot("a", &bad, now, time.Second); !errors.Is(err, store.ErrInvalid) {
			t.Fatal(err)
		}
	}
	if _, err := round.audioSnapshot("a", nil, now, time.Second); !errors.Is(err, store.ErrInvalid) {
		t.Fatal(err)
	}
}

func TestCandidateBurstLeavesRoomForPermitAndChat(t *testing.T) {
	// No refill, so a successful grant cannot be attributed to test timing.
	s := &Stream{limit: rate.NewLimiter(0, 48)}
	for range 46 {
		if !s.allow("packages") {
			t.Fatal("candidate throttled early")
		}
	}
	if s.allow("offers") || !s.allow("permit") || !s.allow("chat") || s.allow("permit") {
		t.Fatal("candidate starved content or exceeded the shared limit")
	}
}

func TestRelaySizeAndRecipientBounds(t *testing.T) {
	encode := func(v any) []byte {
		b, err := httprequest.Encode(v)
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	first, second := make([]byte, 32), bytes.Repeat([]byte{1}, 32)
	a, b := hex.EncodeToString(first), hex.EncodeToString(second)
	r := &room{
		members: []store.Place{{Entry: a, Device: first}, {Entry: b, Device: second}},
		paired:  map[string]bool{a: true, b: true},
	}
	c := &candidate{members: r.members, rows: map[string]*material{}}
	offer := func(id, challenge []byte, ref []byte) []byte {
		return encode([][]byte{id, challenge, bytes.Repeat(challenge[:1], 2592), ref})
	}
	me := Request{Entry: a, Data: offer(first, first, []byte{})}
	if _, err := c.handle("offer", ReportRequest{Request: me}, r); err != nil {
		t.Fatal(err)
	}
	pkg := make([]byte, (32<<10)+1)
	copy(pkg, []byte{0, 1, 0, 0x22})
	other := Request{Entry: b, Data: offer(second, second, make([]byte, 48)), Package: pkg}
	if _, err := c.handle("offer", ReportRequest{Request: other}, r); !errors.Is(err, store.ErrInvalid) {
		t.Fatal("oversized KeyPackage", err)
	}
	other.Package = pkg[:32<<10]
	if _, err := c.handle("offer", ReportRequest{Request: other}, r); err != nil {
		t.Fatal(err)
	}
	for _, e := range []string{a, b} {
		if _, err := c.handle("consent", ReportRequest{Request: Request{Entry: e, Data: make([]byte, 32)}}, r); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := c.handle("packages", ReportRequest{Request: Request{Entry: b}}, r); !errors.Is(err, store.ErrDenied) {
		t.Fatal("noncreator package read", err)
	}
	w := make([]byte, (256<<10)+1)
	copy(w, []byte{0, 1, 0, 3, 0, 0x22})
	if _, err := c.handle("publish", ReportRequest{Request: Request{Entry: a, Data: w}}, r); !errors.Is(err, store.ErrInvalid) {
		t.Fatal("oversized Welcome", err)
	}
	if _, err := c.handle("publish", ReportRequest{Request: Request{Entry: a, Data: w[:256<<10]}}, r); err != nil {
		t.Fatal(err)
	}
	if _, err := c.handle("publish", ReportRequest{Request: Request{Entry: a, Data: w[:256<<10]}}, r); !errors.Is(err, store.ErrConflict) {
		t.Fatal("second Welcome", err)
	}
	hash := make([]byte, 48)
	head := encode([]any{uint64(6), hash, first, uint64(0), uint64(1)})
	tags := make([]byte, 33)
	tags[0] = 1
	wire := func(n int) []byte { return encode([][]byte{head, make([]byte, n), tags}) }
	n := (16 << 10) - len(wire(1024)) + 1024
	round := &active{entries: []string{a, b}, hash: hash}
	if len(wire(n)) != 16<<10 || !validChat(a, round, wire(n)) || validChat(a, round, wire(n+1)) || validChat(b, round, wire(n)) {
		t.Fatal("chat packet or sender bound")
	}
	tags[0] = 0
	if validChat(a, round, wire(n)) {
		t.Fatal("wrong recipient tag slot")
	}
}
func TestSlowPeerClearsInflightData(t *testing.T) {
	newStream := func(id string) *Stream {
		return &Stream{entry: id, wake: make(chan struct{}, 1), done: make(chan struct{})}
	}
	a, b := newStream("a"), newStream("b")
	r := &room{
		members: []store.Place{{Entry: "a", Admitted: true}, {Entry: "b", Admitted: true}},
		streams: map[string]*Stream{"a": a, "b": b},
		active:  &active{entries: []string{"a", "b"}}, next: &candidate{},
	}
	for range queueLimit {
		a.send(Event{Kind: "chat", From: "b", Data: []byte{1}})
	}
	b.send(Event{Kind: "pair", From: "a", Data: []byte{1}})
	if err := r.writable(a); !errors.Is(err, ErrBusy) {
		t.Fatal(err)
	}
	if a.queue != nil || len(b.queue) != 0 || r.active != nil || r.next != nil || r.streams["a"] != nil || !b.changed {
		t.Fatal("stale state survived slow peer removal")
	}
	select {
	case <-a.done:
	default:
		t.Fatal("blocked stream remained open")
	}
}

func TestRemovalStartsIndependentRebuildAcrossOldDeadlines(t *testing.T) {
	start := time.Now()
	a, b := store.Place{Entry: "a", Admitted: true}, store.Place{Entry: "b", Admitted: true}
	s := &Stream{entry: "a"}
	r := &room{members: []store.Place{a, b}, streams: map[string]*Stream{"a": s},
		active: &active{entries: []string{"a", "b"}, start: start, switched: start}}
	s.send(Event{Kind: "chat", From: "b"})
	r.updatePlaces([]store.Place{a, {Entry: "d"}})
	r.refreshRounds(start.Add(recoverAfter - time.Second))
	rebuild := r.next
	r.refreshRounds(start.Add(recoverAfter))
	r.refreshRounds(start.Add(hardStop))
	if rebuild == nil || r.next != rebuild || r.active != nil || len(s.queue) != 0 || len(rebuild.members) != 1 || rebuild.kind != "rebuild" {
		t.Fatal("old content, waiting entry or previous deadlines affected the rebuild")
	}
	r.refreshRounds(rebuild.start.Add(recoverAfter))
	if r.next == nil || r.next == rebuild {
		t.Fatal("rebuild did not recover on its own deadline")
	}
}

func TestRotationAndRecoveryUseDistinctDeadlines(t *testing.T) {
	start := time.Now()
	r := &room{members: []store.Place{{Entry: "a", Admitted: true}}}
	r.active = &active{start: start, switched: start.Add(12 * time.Second)}
	prepare := r.active.switched.Add(Rotate - prepareAhead)
	r.refreshRounds(prepare.Add(-time.Millisecond))
	if r.next != nil {
		t.Fatal("early rotation")
	}
	r.refreshRounds(prepare)
	if r.next == nil {
		t.Fatal("missing preparation")
	}
	r.next.readyCount = 1
	r.refreshRounds(r.active.switched.Add(Rotate - time.Millisecond))
	if r.next.verifyReady {
		t.Fatal("early cutover")
	}
	r.refreshRounds(r.active.switched.Add(Rotate))
	if !r.next.verifyReady {
		t.Fatal("ready rotation stalled")
	}

	// A round activated late would reach hard expiry before its next
	// scheduled switch. Recovery must be able to complete in that gap.
	r.active = &active{start: start, switched: start.Add(80 * time.Second)}
	r.next = nil
	recovery := start.Add(recoverAfter)
	r.refreshRounds(recovery)
	c := r.next
	if c == nil || r.active == nil {
		t.Fatal("late admission did not start recovery alongside active keys")
	}
	c.readyCount = 1
	r.refreshRounds(recovery.Add(time.Second))
	if r.next != c || !c.verifyReady {
		t.Fatal("recovery waited for the periodic cutover or restarted")
	}
	r.refreshRounds(start.Add(hardStop))
	if r.active != nil {
		t.Fatal("unfinished recovery extended old keys")
	}
}

func TestSoloPermitRequiresCanonicalEmptyArray(t *testing.T) {
	a := &active{entries: []string{"only"}}
	var missing [][]byte
	if _, err := a.audioSnapshot("only", &missing, time.Now(), time.Second); err == nil {
		t.Fatal("null accepted")
	}
	empty := [][]byte{}
	out, err := a.audioSnapshot("only", &empty, time.Now(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	wire, err := httprequest.Encode(out)
	if err != nil || !bytes.Equal(wire, []byte{0x80}) {
		t.Fatal("missing empty array")
	}
}
