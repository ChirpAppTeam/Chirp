package group

import "time"

// Display only. Count committed cutovers for this roster, independently of MLS
// epochs (each candidate builds a new group) and of all authorization checks.
type rotationSeries struct {
	number      uint64
	established time.Time
	reason      string
}

func (s *rotationSeries) switched(previous, current *active) {
	switch {
	case s.number == 0:
		s.established = current.switched
	case !current.scheduledAfter(previous):
		s.reason = "recovery"
	default:
		s.reason = "scheduled_rotation"
	}
	s.number++
}

// The scheduler discards preparation and starts a fresh candidate at
// recovery. Use its creation time, never the display reason, for grants.
func (a *active) scheduledAfter(previous *active) bool {
	return previous != nil && a.start.Before(previous.start.Add(recoverAfter))
}

// Only returned with a successful permit for the exact active round. The
// candidate is the existing stream correlation ID, never a display label.
type rotationInfo struct {
	Number        uint64 `cbor:"number"`
	Reason        string `cbor:"reason"`
	EstablishedMS int64  `cbor:"established_at_ms"`
	SwitchedMS    int64  `cbor:"switched_at_ms"`
	ServerMS      int64  `cbor:"server_time_ms"`
	IntervalMS    int64  `cbor:"interval_ms"`
	NextInMS      int64  `cbor:"next_in_ms"`
	Members       int    `cbor:"members"`
	*RotationProgress
}

// RotationProgress is present as a unit only while a candidate exists.
type RotationProgress struct {
	Candidate     string `cbor:"candidate"`
	CandidateKind string `cbor:"candidate_kind"`
	Base          string `cbor:"base"`
	TargetCount   int    `cbor:"target_count"`
	Ready         int    `cbor:"ready"`
	Accepted      int    `cbor:"accepted"`
	VerifyReady   bool   `cbor:"verify_ready"`
}

func (r *room) rotationInfo(a *active, now time.Time) rotationInfo {
	// A slow setup can bring recovery forward. Reaching either target
	// only allows verification to proceed, it never commits a cutover.
	remaining := a.rotationDue().Sub(now)
	info := rotationInfo{
		Number: r.rotation.number, Reason: r.rotation.reason, EstablishedMS: r.rotation.established.UnixMilli(),
		SwitchedMS: a.switched.UnixMilli(), ServerMS: now.UnixMilli(), Members: len(a.entries),
		IntervalMS: Rotate.Milliseconds(), NextInMS: max(0, remaining.Milliseconds()),
	}
	if c := r.next; c != nil && c.base == a.id && (c.kind == "rotate" || c.kind == "add") {
		info.RotationProgress = &RotationProgress{
			Candidate: c.id, CandidateKind: c.kind, Base: c.base, TargetCount: len(c.members),
			Ready: c.readyCount, Accepted: len(c.accepts), VerifyReady: c.verifyReady,
		}
	}
	return info
}
