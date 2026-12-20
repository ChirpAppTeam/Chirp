//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"encoding/binary"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

const reportInvalid failure = "TRUST_REPORT_INVALID"

func validTrustBoxes(boxes [][]byte, count int, active bool) bool {
	if boxes == nil || len(boxes) != count {
		return false
	}
	for _, box := range boxes {
		if active {
			if box != nil && (len(box) != 42 || binary.BigEndian.Uint64(box) == 0) {
				return false
			}
		} else if len(box) != 26 {
			return false
		}
	}
	return true
}

// Unlike the stable attachment audience, RH includes the application,
// location, roster revision and every full certificate fingerprint.
func (r *admission) scopeHash(session []byte, revision uint64, roster [][][]byte) []byte {
	s := r.l.t.site
	scope := []any{httpapi.ApplicationProfile, s.SID, s.Origin, r.room, session}
	return digest(array("roster", scope, revision, roster))
}

func (r *admission) localMask(members []store.Place, pins map[string]peer) uint16 {
	d := r.l.auth.Load()
	var mask uint16
	for i, m := range members {
		if m.Entry != r.entry && d.verified(pins[m.Entry]) {
			mask |= 1 << i
		}
	}
	return mask
}

func (r *admission) setMask(round []byte, mask uint16) error {
	rev, err := r.l.t.core.call(trustSet, round, binary.BigEndian.AppendUint16(nil, mask))
	if err != nil {
		return err
	}
	if len(rev) != 8 || binary.BigEndian.Uint64(rev) == 0 {
		return reportInvalid
	}
	return nil
}

// A later edit may advance the shared local revision, but MUST NOT reseal
// the already issued candidate boxes.
func (r *admission) setCandidateTrust(c *candidate) error {
	r.gate.Lock()
	defer r.gate.Unlock()
	return r.setCandidateTrustLocked(c)
}

func (r *admission) setCandidateTrustLocked(c *candidate) error {
	if !c.pinned || !r.trustsCandidate(c) {
		return changed
	}
	return r.setMask(c.round, r.localMask(c.roster, c.peers))
}

type trustRow struct {
	_         struct{} `cbor:",toarray"`
	Revision  uint64
	Mask      *uint16
	Remaining int64
	Status    string
}

type securityState struct {
	rows      []trustRow
	sampled   int64
	expires   int64
	stable    string
	sequence  uint64
	changes   []obj
	warning   uint64
	waitUntil int64
}

// Only consume the active Rust projection. Replay windows, high-water marks
// and tentative evidence never cross this interface.
func (a *activeRound) decodeRows(raw []byte, entry string, local uint16) ([]trustRow, error) {
	var rev uint64
	var hash []byte
	var rows []trustRow
	n := len(a.members)
	if fields(raw, &rev, &hash, &rows) != nil || rev == 0 || rev != a.rosterRevision || find(a.members, entry) == nil ||
		len(hash) != 48 || !bytes.Equal(a.scopeHash, hash) || n < 1 || n > 10 || len(rows) != n {
		return nil, reportInvalid
	}
	for i, v := range rows {
		if v.Mask != nil && (v.Revision == 0 || *v.Mask & ^uint16((1<<n)-1-(1<<i)) != 0) {
			return nil, reportInvalid
		}
		if a.members[i].Entry == entry {
			if v.Status != "local" || v.Mask == nil || *v.Mask != local || v.Remaining != 0 {
				return nil, reportInvalid
			}
			continue
		}
		switch v.Status {
		case "fresh":
			if v.Mask == nil || v.Remaining <= 0 || v.Remaining > 5000 {
				return nil, reportInvalid
			}
		case "pending", "conflict":
			if v.Mask != nil || v.Remaining != 0 {
				return nil, reportInvalid
			}
		default:
			return nil, reportInvalid
		}
	}
	return rows, nil
}

func (s *securityState) progress(members []store.Place, entry string, now int64) (string, int, []obj, []string) {
	pairs := make([]obj, 0, len(members)*(len(members)-1)/2)
	mine := []string{}
	if len(members) == 1 {
		return "solo", 0, pairs, mine
	}
	known := func(i int) bool {
		row := s.rows[i]
		return row.Status == "local" || row.Status == "fresh" && now-s.sampled < row.Remaining
	}
	level, done := "verified", 0
	for i, a := range members {
		if s.rows[i].Status == "conflict" {
			level = "unsafe"
		}
		for j := i + 1; j < len(members); j++ {
			b := members[j]
			left, right := known(i), known(j)
			state := "pending"
			if left && *s.rows[i].Mask&(1<<j) == 0 || right && *s.rows[j].Mask&(1<<i) == 0 {
				state = "incomplete"
				if level != "unsafe" {
					level = "limited"
				}
			} else if left && right {
				state = "complete"
				done++
			} else if level == "verified" {
				level = "pending"
			}
			if a.Entry == entry && *s.rows[i].Mask&(1<<j) == 0 {
				mine = append(mine, b.Entry)
			} else if b.Entry == entry && *s.rows[j].Mask&(1<<i) == 0 {
				mine = append(mine, a.Entry)
			}
			pair := obj{"a": a.Entry, "b": b.Entry, "state": state}
			// For two remote peers either (or both) may have reported
			// incomplete. Give the UI the last supporting expiry without
			// exporting either member's mask or disclosing which side.
			if state == "incomplete" && a.Entry != entry && b.Entry != entry {
				var end int64
				if left && *s.rows[i].Mask&(1<<j) == 0 {
					end = s.sampled + s.rows[i].Remaining
				}
				if right && *s.rows[j].Mask&(1<<i) == 0 {
					end = max(end, s.sampled+s.rows[j].Remaining)
				}
				pair["incompleteDeadline"] = end
			}
			pairs = append(pairs, pair)
		}
	}
	return level, done, pairs, mine
}

// Called with gate held both at switch (before waking permits) and after
// each authenticated refresh. Missing evidence never erases a stable grade.
func (r *admission) sampleSecurity() error {
	return r.sampleSecurityAtSwitch(false, 0)
}

func (r *admission) sampleSecurityAtSwitch(rotating bool, proof int64) error {
	a := r.live
	now := ticks()
	raw, err := r.l.t.core.call(trustView, key(a.name))
	if err != nil {
		return err
	}
	defer clear(raw)
	if !r.authorizedRound() {
		return changed
	}
	rows, err := a.decodeRows(raw, r.entry, r.localMask(a.members, a.peers))
	if err != nil {
		return err
	}
	end := min(a.deadline, now+r.l.auth.Load().remaining())
	if r.grant > 0 {
		end = min(end, r.grant)
	}
	if rotating {
		end = min(end, proof)
	}
	for i := range rows {
		if rows[i].Status == "fresh" {
			rows[i].Remaining = max(0, min(rows[i].Remaining, end-now))
		}
	}
	s := &r.security
	s.rows, s.sampled = rows, now
	s.setExpiry(now)
	r.rearmExpiry()
	level, done, pairs, _ := s.progress(a.members, r.entry, ticks())
	return r.recordLevel(level, done, len(pairs))
}

// Can expire before the next permit, including while a renewal is stalled.
func (s *securityState) setExpiry(now int64) {
	s.expires = 0
	for _, row := range s.rows {
		end := s.sampled + row.Remaining
		if row.Status == "fresh" && end > now && (s.expires == 0 || end < s.expires) {
			s.expires = end
		}
	}
}

func (r *admission) recordLevel(level string, done, total int) error {
	s := &r.security
	if level == "solo" {
		s.stable = ""
	}
	if level != "limited" && level != "verified" {
		return nil
	}
	from := s.stable
	s.stable = level
	if from == "" || from == level {
		return nil
	}
	if s.sequence == ^uint64(0) {
		return reportInvalid
	}
	s.sequence++
	a := r.live
	s.changes = append(s.changes, obj{"room": r.room, "session": hx(a.session), "entry": r.entry,
		"rosterRevision": a.rosterRevision, "eventId": s.sequence, "from": from, "to": level, "done": done, "total": total})
	if level == "limited" {
		// The order applies only to subsequent live voice frames. No audio
		// is buffered, and neither release path grants a permit or unmutes.
		s.warning, s.waitUntil = s.sequence, 0
	}
	return nil
}

func (r *admission) securityAck(arg arguments) error {
	r.gate.Lock()
	defer r.gate.Unlock()
	a, s := r.live, &r.security
	if a == nil || r.ctx.Err() != nil || arg.Room != r.room || arg.Session != hx(a.session) ||
		arg.Entry != r.entry || arg.RosterRevision != a.rosterRevision || arg.EventID == 0 || arg.EventID != s.warning ||
		ticks() >= s.waitUntil {
		return noRoom
	}
	switch arg.Result {
	case "started", "muted", "unavailable", "failed":
		s.warning, s.waitUntil = 0, 0
		return nil
	}
	return invalid
}

// Consume local saves on the same boundary as permit generation/finish.
// A sync refresh that merely changes a label must not create a new report.
func (r *admission) syncLocalMask() (bool, error) {
	a := r.live
	if !r.authorizedRound() {
		return false, changed
	}
	mask := r.localMask(a.members, a.peers)
	for _, v := range r.security.rows {
		if v.Status == "local" && *v.Mask == mask {
			return false, nil
		}
	}
	if err := r.setMask(key(a.name), mask); err != nil {
		return false, err
	}
	return true, r.sampleSecurity()
}

func (r *admission) securityView(v *snapshot, now int64) obj {
	level, done, pairs, mine := "pending", 0, []obj{}, []string{}
	a := r.live
	if r.deniedAt != 0 || r.l.auth.Load().remaining() <= 0 {
		level = "unsafe"
	} else if a != nil && a.name == v.Active && a.rosterRevision == v.Revision && bytes.Equal(v.Session, a.session) {
		if !r.authorizedRound() {
			level = "unsafe"
		} else if !r.suspended && (r.grant == 0 || now < r.grant) && len(r.security.rows) == len(a.members) {
			level, done, pairs, mine = r.security.progress(a.members, r.entry, now)
		}
	}
	var deadline int64
	if a != nil && a.name == v.Active && level != "unsafe" && !r.suspended {
		deadline = min(a.deadline, now+r.l.auth.Load().remaining())
		if r.grant > 0 {
			deadline = min(deadline, r.grant)
		}
		for _, row := range r.security.rows {
			if end := r.security.sampled + row.Remaining; row.Status == "fresh" && end > now {
				deadline = min(deadline, end)
			}
		}
	}
	return obj{"session": hx(v.Session), "entry": r.entry, "rosterRevision": v.Revision, "level": level, "deadline": deadline,
		"done": done, "total": len(pairs), "pairs": pairs, "myPending": mine}
}
