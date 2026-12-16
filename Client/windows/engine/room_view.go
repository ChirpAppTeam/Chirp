//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"slices"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// Only one reservation is part of an addition. Keep other applicants'
// progress separate, including when a member sees several queued requests.
func (v *snapshot) withFailedAddition() *snapshot {
	if v.CandidateKind == "add" {
		for _, w := range v.Waiting {
			if w.Status == "preparing" && !slices.Contains(v.retrying, w.Entry) {
				next := *v
				next.retrying = append(slices.Clone(v.retrying), w.Entry)
				return &next
			}
		}
	}
	return v
}

func orderedSnapshot(s *group.State, received int64, previous *snapshot, entry string) *snapshot {
	v := newSnapshot(s, received, nil)
	if previous == nil || !bytes.Equal(previous.Session, s.Session) || previous.Revision != s.Revision {
		return v
	}
	if previous.Candidate != s.Candidate {
		previous = previous.withFailedAddition()
	}
	formal := find(s.Members, entry) != nil
	for _, w := range s.Waiting {
		if (formal || w.Entry == entry) && (w.Status == "queued" || w.Status == "preparing") && slices.Contains(previous.retrying, w.Entry) {
			v.retrying = append(v.retrying, w.Entry)
		}
	}
	return v
}

func newSnapshot(s *group.State, received int64, previous *snapshot) *snapshot {
	v := &snapshot{State: s, received: received, reservations: []string{}}
	if previous != nil {
		// A pure rotation preserves the same requests and verification results.
		if previous.Revision == s.Revision {
			v.retrying = previous.retrying
		}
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
		v["retrying"] = slices.Contains(s.retrying, w.Entry)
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
			out["retrying"] = v["retrying"]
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
