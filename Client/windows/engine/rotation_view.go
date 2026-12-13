//go:build windows || (darwin && cgo && chirp_native)

package main

// Rotation numbers and schedules are relay hints. Timings are based on
// the beginning of the permit request, including transit and sleep. Never
// refresh an estimate merely because another room event refreshed the UI.
type rotationSample struct {
	rotation
	requested, expires int64
	historical         bool
}

func (p *rotationSample) display(out obj, s *snapshot, now int64, permitted, media bool) {
	if p == nil || now < p.requested || now >= p.expires || p.Members != len(s.Members) {
		return
	}
	progress := p.rotation
	var kind string
	if p.RotationProgress != nil {
		kind = p.CandidateKind
	}
	if p.historical {
		if permitted || kind == "add" || s.CandidateKind != "" && s.CandidateKind != "rotate" {
			return
		}
		out["switchingKeys"] = media
		if !media {
			return
		}
		progress.RotationProgress = nil
		out["rotationPrevious"] = true
	} else {
		if !permitted {
			return
		}
		matches := kind == s.CandidateKind
		if p.RotationProgress != nil {
			matches = matches && p.Candidate == s.Candidate && p.Base == s.Active && p.VerifyReady == s.VerifyReady
		}
		if !matches {
			// Either stream can report an ordinary rotation first. A change
			// in membership invalidates the displayed target entirely.
			if !media || (kind != "rotate" && kind != "") || (s.CandidateKind != "rotate" && s.CandidateKind != "") {
				return
			}
			progress.RotationProgress = nil
			out["rotationUpdating"] = true
		}
		out["rotationTarget"] = p.requested + p.Remaining
	}
	// Keep space for reports across a stream race without exposing the
	// previous round's counts as current.
	out["rotationReports"] = p.RotationProgress != nil || s.CandidateKind == "rotate"
	out["rotation"] = progress
	out["rotationUntil"] = p.expires
}
