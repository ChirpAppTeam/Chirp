package group

import (
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestRotationInfoTracksCommittedRoundsOnly(t *testing.T) {
	start := time.Unix(1_800_000_000, 0)
	r := &room{rotation: rotationSeries{reason: "initial_connection"}}
	a := &active{id: "old", start: start, switched: start.Add(time.Second), entries: []string{"a", "b"}}
	r.rotation.switched(nil, a)
	info := r.rotationInfo(a, a.switched)
	if info.Number != 1 || info.Reason != "initial_connection" || info.EstablishedMS != a.switched.UnixMilli() ||
		info.SwitchedMS != info.EstablishedMS || info.ServerMS != info.SwitchedMS || info.IntervalMS != 60_000 ||
		info.NextInMS != 60_000 || info.Members != 2 || info.RotationProgress != nil {
		t.Fatalf("unexpected first round: %+v", info)
	}
	r.next = &candidate{id: "next", kind: "rotate", base: a.id, members: make([]store.Place, 2), readyCount: 2, accepts: acceptDigests{"a": {}}, verifyReady: true}
	at := a.switched.Add(Rotate + time.Second)
	pending := r.rotationInfo(a, at)
	if pending.NextInMS != 0 || pending.Number != 1 || pending.SwitchedMS != info.SwitchedMS ||
		pending.Candidate != "next" || pending.Base != a.id || pending.CandidateKind != "rotate" || pending.TargetCount != 2 || !pending.VerifyReady || pending.Ready != 2 || pending.Accepted != 1 {
		t.Fatalf("a due candidate is still pending: %+v", pending)
	}
	// Keep the wire surface limited to the documented scalar fields.
	wire, err := httprequest.Encode(pending)
	if err != nil {
		t.Fatal(err)
	}
	var fields map[string]any
	if err := httprequest.Decode(wire, &fields); err != nil {
		t.Fatal(err)
	}
	for _, key := range []string{"number", "reason", "established_at_ms", "switched_at_ms", "server_time_ms",
		"interval_ms", "next_in_ms", "members", "candidate", "candidate_kind", "base", "target_count", "ready", "accepted", "verify_ready"} {
		if _, ok := fields[key]; !ok {
			t.Fatalf("missing %q", key)
		}
		delete(fields, key)
	}
	if len(fields) != 0 {
		t.Fatal("unexpected rotation fields")
	}
	b := &active{start: at.Add(-prepareAhead), switched: at, entries: a.entries}
	r.rotation.switched(a, b)
	r.next = nil
	updated := r.rotationInfo(b, at)
	if updated.Number != 2 || updated.Reason != "scheduled_rotation" || updated.EstablishedMS != info.EstablishedMS ||
		updated.SwitchedMS != at.UnixMilli() || updated.RotationProgress != nil {
		t.Fatalf("unexpected cutover: %+v", updated)
	}
}

func TestRotationInfoIncludesRecoveryDeadline(t *testing.T) {
	start := time.Now()
	a := &active{start: start, switched: start.Add(80 * time.Second)}
	r := &room{rotation: rotationSeries{reason: "initial_connection"}}
	r.rotation.switched(nil, a)
	if got := r.rotationInfo(a, a.switched).NextInMS; got != 10_000 {
		t.Fatalf("recovery is due before routine rotation, got %d ms", got)
	}
	b := &active{start: start.Add(recoverAfter), switched: start.Add(recoverAfter + time.Second)}
	r.rotation.switched(a, b)
	if r.rotation.reason != "recovery" || r.rotation.number != 2 {
		t.Fatal("missing recovery cutover")
	}
}
