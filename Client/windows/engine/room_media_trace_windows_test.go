//go:build windows && amd64 && integration

package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
)

// Test-RoomMedia's overlay runs in each child. Buffer observations until
// shutdown so extra writes cannot compete with audio on the pipe.
var traceEpoch = time.Now()
var permitSequence atomic.Uint64

func traceUS() int64 { return time.Since(traceEpoch).Microseconds() }

type tracePath struct{ kind, entry, peer, round, source string }
type frameSeries struct {
	times []int64
	tags  []string
}

var childTrace = struct {
	sync.Mutex
	marks  []obj
	frames map[tracePath]*frameSeries
}{frames: make(map[tracePath]*frameSeries)}

func traceFrame(kind, entry, peer, round string, us int64, protected []byte, source ...string) {
	path := tracePath{kind: kind, entry: entry, peer: peer, round: round}
	if len(source) == 1 {
		path.source = source[0]
	}
	var tag string
	if protected != nil {
		// Independently verify the Rust source with the protected send,
		// never with Opus, RTP ordering or the delivery group.
		hash := sha256.Sum256(protected)
		tag = base64.RawStdEncoding.EncodeToString(hash[:16])
	}
	childTrace.Lock()
	defer childTrace.Unlock()
	s := childTrace.frames[path]
	if s == nil {
		s = &frameSeries{}
		childTrace.frames[path] = s
	}
	s.times = append(s.times, us)
	if tag != "" {
		s.tags = append(s.tags, tag)
	}
}

var writingControl atomic.Bool

func tracePipeFrame(payload obj, kind string) {
	data := payload["data"].(obj)
	traceFrame(kind, data["entry"].(string), data["peer"].(string), data["group"].(string), traceUS(), nil)
}

func traceBusy(payload obj) {
	control := writingControl.Load()
	tracePipeFrame(payload, "writeBusy")
	if control {
		tracePipeFrame(payload, "controlBusy")
	}
}

// Called at the actual serialized write boundary, in one child process.
var lastView = map[string]obj{}

func tracePipeOrder(payload obj) {
	data, ok := payload["data"].(obj)
	if !ok {
		return
	}
	entry, _ := data["entry"].(string)
	switch payload["event"] {
	case "room":
		lastView[entry] = data
	case "audio":
		tracePipeFrame(payload, "pipeWrite")
		last := lastView[entry]
		if data["deliveryGeneration"] != last["deliveryGeneration"] {
			tracePipeFrame(payload, "generationMismatch")
		} else if data["leaseRevision"] != last["leaseRevision"] {
			tracePipeFrame(payload, "revisionMismatch")
		}
	}
}

func traceMark(r *admission, kind, round string, us int64, fields obj) {
	fields["entry"], fields["kind"], fields["round"], fields["us"] = r.entry, kind, round, us
	childTrace.Lock()
	childTrace.marks = append(childTrace.marks, fields)
	childTrace.Unlock()
}

func traceDecision(r *admission, e group.Event, stage string) {
	if e.Kind == "switch" {
		traceMark(r, stage, e.Round, traceUS(), obj{"base": e.Base, "candidate": e.CandidateKind, "generation": permitSequence.Load()})
	}
}

func traceIntent(r *admission) {
	round := ""
	if r.live != nil {
		round = r.live.name
	}
	traceMark(r, "intent", round, traceUS(), obj{"muted": !r.mic, "wanted": r.wantMic})
}

func tracePermit(r *admission, a *activeRound, seq uint64, begin, post, reply int64, reason string, httpErr, renewErr error, retired string) {
	done := traceUS()
	target := ""
	var se *serviceError
	var replaced group.RoundReplaced
	if status(httpErr, 409) && errors.As(httpErr, &se) && unpack(se.wire, &replaced) == nil &&
		replaced.Code == "ROUND_REPLACED" && replaced.Round == a.name && replaced.Entry == r.entry {
		target = replaced.Replacement
	}
	traceMark(r, "permit", a.name, begin, obj{"generation": seq, "post": post, "reply": reply, "done": done,
		"reason": reason, "replacement": target, "retired": retired, "result": livePermitResult(httpErr, renewErr, retired != "")})
}

func flushMediaTrace(w *writer) {
	childTrace.Lock()
	defer childTrace.Unlock()
	// Renewals accumulate throughout a soak. Keep each write well below
	// the real control frame limit without weakening the reader.
	for batch := range slices.Chunk(childTrace.marks, 512) {
		w.event("testTrace", obj{"marks": batch})
	}
	for p, s := range childTrace.frames {
		w.event("testTrace", obj{"kind": p.kind, "entry": p.entry, "peer": p.peer, "round": p.round, "source": p.source, "times": s.times, "tags": s.tags})
	}
}

// Parent-only. Numbers are local to this test, and distinguish re-entries
// and device replacements even when the process slot is reused.
type aliases map[string]int

func (a aliases) number(value any) int {
	s, _ := value.(string)
	if s != "" && a[s] == 0 {
		a[s] = len(a) + 1
	}
	return a[s]
}

type mediaTrace struct {
	entries, rounds          aliases
	marks, snapshots, tracks []obj
	started                  time.Time
	sent, skipped            [][]int64
}

func (m *mediaTrace) start(n int) {
	m.entries, m.rounds = aliases{}, aliases{}
	m.started = time.Now()
	m.sent, m.skipped = make([][]int64, n), make([][]int64, n)
}

func (m *mediaTrace) injection(groups []string) {
	us := time.Since(m.started).Microseconds()
	for i, g := range groups {
		if g == "" {
			m.skipped[i] = append(m.skipped[i], us)
		} else {
			m.sent[i] = append(m.sent[i], us)
		}
	}
}

func (m *mediaTrace) snapshot(i int, data obj) {
	sec, _ := data["security"].(obj)
	peers, _ := data["peers"].([]any)
	members := make([]obj, 0, len(peers))
	sampled, _ := data["sampledAt"].(float64)
	left := func(value any) int64 {
		end, _ := value.(float64)
		return max(0, int64(end-sampled))
	}
	for _, item := range peers {
		row := item.(obj)
		members = append(members, obj{"id": m.entries.number(row["id"]), "mic": row["mic"], "listening": row["listening"],
			"confirmed": row["confirmed"], "audioMS": left(row["audioDeadline"]), "trustMS": left(row["verificationDeadline"])})
	}
	s := obj{"slot": i, "entry": m.entries.number(data["entry"]), "round": m.rounds.number(data["group"]),
		"us": data["traceUS"], "observerUS": time.Since(m.started).Microseconds(), "revision": data["leaseRevision"],
		"ready": data["ready"], "mediaReady": data["mediaReady"], "muted": data["muted"], "listening": data["listening"],
		"level": sec["level"], "done": sec["done"], "total": sec["total"], "members": members}
	m.snapshots = append(m.snapshots, s)
}

func (m *mediaTrace) collect(i int, data obj, counts map[string]int) {
	if batch, ok := data["marks"]; ok {
		marks, _ := batch.([]any)
		for _, item := range marks {
			row := item.(obj)
			row["slot"], row["entry"], row["round"] = i, m.entries.number(row["entry"]), m.rounds.number(row["round"])
			for _, key := range []string{"base", "replacement"} {
				if v, ok := row[key]; ok {
					row[key] = m.rounds.number(v)
				}
			}
			if row["kind"] == "permit" {
				counts[row["result"].(string)]++
			}
			m.marks = append(m.marks, row)
		}
		return
	}
	data["slot"], data["entry"], data["peer"], data["round"] = i, m.entries.number(data["entry"]), m.entries.number(data["peer"]), m.rounds.number(data["round"])
	data["source"] = m.rounds.number(data["source"])
	m.tracks = append(m.tracks, data)
}

// Only frame times and anonymous source/delivery numbers can leave memory.
// Missing/ambiguous matches are measurement failures, never guessed sources.
func (m *mediaTrace) resolve(t *testing.T) []obj {
	type origin struct{ entry, round int }
	next := map[origin]int{}
	for _, mark := range m.marks {
		if mark["kind"] == "switch" && mark["candidate"] == "rotate" {
			next[origin{mark["entry"].(int), mark["base"].(int)}] = mark["round"].(int)
		}
	}
	send := map[any]origin{}
	for _, row := range m.tracks {
		if row["kind"] != "send" {
			continue
		}
		for _, tag := range row["tags"].([]any) {
			if _, dup := send[tag]; dup {
				t.Error("ambiguous protected sample")
			}
			send[tag] = origin{row["entry"].(int), row["round"].(int)}
		}
	}
	var result []obj
	for _, row := range m.tracks {
		tags, _ := row["tags"].([]any)
		delete(row, "tags")
		if row["kind"] == "nativeOpenReject" {
			// Only count an early packet when its exact protected send is
			// known. Never guess from a rejection code or the time alone.
			target := next[origin{row["entry"].(int), row["round"].(int)}]
			var early []any
			for i, tag := range tags {
				if from, ok := send[tag]; ok && from.entry == row["peer"] && from.round == target {
					early = append(early, row["times"].([]any)[i])
				}
			}
			if len(early) > 0 {
				result = append(result, obj{"kind": "earlyNew", "entry": row["entry"], "peer": row["peer"],
					"round": row["round"], "times": early})
			}
		}
		if row["kind"] != "auth" {
			result = append(result, row)
			continue
		}
		times := row["times"].([]any)
		bySource := map[int][]any{}
		for j, tag := range tags {
			from := send[tag]
			if from.entry != row["peer"] || from.round != row["source"] {
				t.Error("unmatched authenticated sample", row["slot"])
				continue
			}
			bySource[from.round] = append(bySource[from.round], times[j])
		}
		for source, at := range bySource {
			result = append(result, obj{"kind": "auth", "entry": row["entry"], "peer": row["peer"], "round": source, "delivery": row["round"], "times": at})
		}
	}
	return result
}

func (m *mediaTrace) save(t *testing.T) {
	dir := os.Getenv("CHIRP_TEST_TRACE")
	if dir == "" {
		return
	}
	if len(m.marks) == 0 || len(m.snapshots) == 0 {
		t.Error("missing protocol trace")
	}
	file, err := os.Create(filepath.Join(dir, strings.ReplaceAll(t.Name(), "/", "-")+".json"))
	check(t, err)
	defer file.Close()
	check(t, json.NewEncoder(file).Encode(obj{"marks": m.marks, "snapshots": m.snapshots, "tracks": m.resolve(t),
		"injectedUS": m.sent, "heldUS": m.skipped, "failed": t.Failed()}))
}

func TestLiveMediaTrace(t *testing.T) {
	var m mediaTrace
	m.start(1)
	m.snapshot(0, obj{"entry": "self", "group": "new", "mediaReady": false, "sampledAt": 120.0, "security": obj{"level": "pending", "done": 0, "total": 1},
		"peers": []any{obj{"id": "remote", "mic": false, "verification": "private", "audioDeadline": 120.0, "verificationDeadline": 250.0}}})
	s := m.snapshots[0]
	p := s["members"].([]obj)[0]
	if s["level"] != "pending" || s["mediaReady"] != false || p["mic"] != false || p["listening"] != nil ||
		p["audioMS"] != int64(0) || p["trustMS"] != int64(130) {
		t.Fatal("lost unready snapshot or conflated missing and off")
	}
	// An old authenticated packet delivered under the next group can arrive
	// before the sender's trace. Both sources may use the same Opus bytes.
	for i, source := range []string{"old", "new"} {
		m.collect(0, obj{"kind": "auth", "entry": "self", "peer": "remote", "round": "new", "source": source, "times": []any{10 + i*10}, "tags": []any{[]string{"opaque1", "opaque2"}[i]}}, nil)
	}
	for round, tag := range map[string]string{"old": "opaque1", "new": "opaque2"} {
		m.collect(1, obj{"kind": "send", "entry": "remote", "peer": "", "round": round, "times": []any{1}, "tags": []any{tag}}, nil)
	}
	m.collect(0, obj{"marks": []any{obj{"kind": "switch", "candidate": "rotate", "entry": "self", "base": "old", "round": "new"}}}, nil)
	m.collect(0, obj{"kind": "nativeOpenReject", "entry": "self", "peer": "remote", "round": "old",
		"times": []any{1, 2, 3}, "tags": []any{"opaque1", "opaque2", "unknown"}}, nil)
	rows := m.resolve(t)
	var late, early int
	for _, row := range rows {
		if row["kind"] == "auth" && row["round"] != row["delivery"] && row["times"].([]any)[0] == 10 {
			late++
		}
		if row["kind"] == "earlyNew" && slices.Equal(row["times"].([]any), []any{2}) {
			early++
		}
	}
	b, err := json.Marshal([]any{rows, s})
	check(t, err)
	if late != 1 || early != 1 || strings.Contains(string(b), "opaque") || strings.Contains(string(b), "private") || strings.Contains(string(b), "remote") {
		t.Fatal("wrong source or unredacted evidence")
	}
}
