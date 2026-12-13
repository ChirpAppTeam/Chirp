//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// When a preparation is superseded, the same applicant can remain queued
// across a rotation. A fresh verification or another session starts over.
func orderedSnapshot(s *group.State, received int64, previous *snapshot, entry string) *snapshot {
	v := newSnapshot(s, received, nil)
	if previous != nil && bytes.Equal(previous.Session, s.Session) &&
		len(previous.Waiting) == 1 && previous.Waiting[0].Entry == entry && len(s.Waiting) == 1 && s.Waiting[0].Entry == entry {
		status := s.Waiting[0].Status
		v.retrying = (status == "queued" || status == "preparing") &&
			(previous.retrying || previous.CandidateKind == "add" && previous.Candidate != s.Candidate)
	}
	return v
}

func newSnapshot(s *group.State, received int64, previous *snapshot) *snapshot {
	v := &snapshot{State: s, received: received, reservations: []string{}}
	if previous != nil {
		for _, id := range previous.reservations {
			if find(s.Members, id) == nil {
				v.reservations = append(v.reservations, id)
			}
		}
	} else {
		for _, w := range s.Waiting {
			v.reservations = append(v.reservations, w.Entry)
		}
	}
	return v
}

func (r *admission) viewData() obj {
	r.gate.Lock()
	defer r.gate.Unlock()
	s := r.view.Load()
	now := ticks()
	out := obj{"sampledAt": now, "room": r.room, "entry": r.entry, "ready": false, "status": "reserving", "muted": !r.mic, "listening": r.listen, "interrupted": r.interrupted, "leaseRevision": r.revision, "deadline": r.grant}
	if s == nil {
		return out
	}
	ok := r.allowed() && r.live.name == s.Active
	out["ready"] = ok
	available := r.media != nil && r.media.available()
	out["mediaReady"] = ok && available
	if available && r.live != nil && r.live.name == s.Active {
		out["playbackDeadline"] = r.playbackDeadline()
		out["canPrepareMic"] = r.canPrepareMic()
	}
	if !ok {
		out["deadline"] = int64(0)
	}
	out["exhausted"] = r.txExhausted
	out["formal"] = find(s.Members, r.entry) != nil
	out["candidate"] = s.CandidateKind
	out["revision"] = s.Revision
	out["reservations"] = s.reservations
	out["status"] = "preparing"
	if r.live != nil && r.live.name == s.Active {
		out["group"] = r.live.name
		out["previousGroup"] = r.prior
		out["audience"] = hx(r.live.audience)
		out["status"] = "waitingPermit"
		if ok {
			out["status"] = "active"
		}
		r.rotation.display(out, s, now, ok, available && !r.interrupted && r.trustedRound())
	}
	d := r.l.auth.Load()
	row := func(p store.Place) obj {
		own := p.Entry == r.entry
		profile := r.l.profile(p.Account)
		u, state := d.lookup(p.Account, p.Device)
		// A directory name, photo or previous label is not proof of this
		// room identity. Only decorate members of a confirmed roster.
		confirmed := own || p.Admitted && r.live != nil && r.live.name == s.Active && r.deniedAt == 0 &&
			state == "trusted" && r.live.peers[p.Entry].same(u.friend)
		label := ""
		if !confirmed {
			profile = store.MemberProfile{}
		} else if !own {
			for _, f := range d.friends {
				if f.same(u.friend) {
					label = f.Label
					break
				}
			}
		}
		v := obj{"id": p.Entry, "account": p.Account, "device": hx(p.Device), "self": own, "confirmed": confirmed, "name": profile.DisplayName, "avatar": profile.AvatarRevision, "label": label,
			"fingerprint": hx(u.Hash), "trust": state, "formal": p.Admitted}
		if own {
			v["mic"] = r.mic
			v["listening"] = r.listen
		} else if a := r.audio[p.Entry]; ok && a.until > ticks() && a.code > 0 {
			v["mic"] = a.code%2 == 0
			v["listening"] = a.code >= 3
		}
		if !own && confirmed && ok && r.listen && !r.interrupted && r.media != nil {
			v["diagnostic"] = r.media.diagnostic(p.Entry, r.live.name)
		}
		return v
	}
	members := []obj{}
	waiting := []obj{}
	for _, p := range s.Members {
		if r.withdrawn(p.Entry) {
			continue
		}
		members = append(members, row(p))
	}
	for _, w := range s.Waiting {
		if r.deniedAt != 0 || r.withdrawn(w.Entry) || w.ExpiresInMS <= now-s.received {
			continue
		}
		v := row(w.Place)
		v["status"] = w.Status
		v["expiring"] = w.Expiring
		v["remaining"] = max(0, w.ExpiresInMS-(now-s.received))
		pairs := []obj{}
		for _, p := range w.Pairs {
			target := w.Place
			if w.Entry == r.entry {
				member := find(s.Members, p.Peer)
				if member == nil {
					continue
				}
				target = *member
			}
			item := row(target)
			item["memberResult"] = p.MemberResult
			item["waitingResult"] = p.WaitingResult
			if peer, state := d.lookup(target.Account, target.Device); state != "unavailable" {
				if vfy := r.verificationTarget(peer.friend); vfy != nil {
					item["verify"] = true
					item["verification"] = vfy.token()
					if w.Entry != r.entry {
						v["verification"] = item["verification"]
					}
				}
			}
			pairs = append(pairs, item)
		}
		v["pairs"] = pairs
		waiting = append(waiting, v)
		if w.Entry == r.entry {
			out["status"] = w.Status
			v["retrying"] = s.retrying
		}
	}
	out["peers"] = members
	out["waiting"] = waiting
	return out
}
func (r *admission) publish() {
	r.render.Lock()
	defer r.render.Unlock()
	if r.ctx.Err() == nil {
		r.notify("room", r.viewData())
	}
}
