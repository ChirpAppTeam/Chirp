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
	v := &snapshot{State: s, received: received}
	if previous != nil && previous.Revision == s.Revision {
		v.retrying = previous.retrying
	}
	return v
}

func (r *admission) viewData() obj {
	r.gate.Lock()
	defer r.gate.Unlock()
	return r.viewLocked()
}

func (r *admission) viewLocked() obj {
	s := r.view.Load()
	now := ticks()
	out := obj{
		"sampledAt": now, "room": r.room, "entry": r.entry, "ready": false, "status": "reserving",
		"muted": !r.wantMic, "listening": r.listen, "interrupted": r.interrupted,
		"leaseRevision": r.revision, "deliveryGeneration": r.delivery, "deadline": int64(0),
	}
	if s == nil {
		return out
	}
	out["security"] = r.securityView(s, now)
	ok := r.allowed() && r.live.name == s.Active
	out["ready"] = ok
	available := r.media != nil && r.media.available()
	out["mediaReady"] = ok && available && (!r.wantMic || r.mic)
	var previous int64
	if r.live != nil && r.live.name == s.Active {
		current, old := r.receiveDeadlines()
		if ok {
			out["deadline"] = current
		}
		if available {
			out["canPrepareMic"] = r.canPrepareMic()
			if r.listen && !r.interrupted {
				previous = old
				out["playbackDeadline"] = current
				out["previousPlaybackDeadline"] = previous
			}
		}
		out["scope"] = r.l.t.site.scope()
		out["rosterHash"] = hx(r.live.scopeHash)
		out["roundDeadline"] = r.live.deadline
		out["authorizationDeadline"] = now + r.l.auth.Load().remaining()
		out["continuous"] = ok && r.live.continuous
	}
	out["exhausted"] = r.txExhausted
	out["formal"] = find(s.Members, r.entry) != nil
	out["status"] = "preparing"
	if r.live != nil && r.live.name == s.Active {
		out["group"] = r.live.name
		out["previousGroup"] = r.prior
		out["audience"] = hx(r.live.audience)
		out["status"] = "waitingPermit"
		if ok {
			out["status"] = "active"
		}
		r.rotation.display(out, s, now, ok, available && !r.interrupted && r.authorizedRound())
	}
	d := r.l.auth.Load()
	row := func(i int, p store.Place) obj {
		own := p.Entry == r.entry
		profile := r.l.profile(p.Account)
		u, state := d.eligibility(p.Account, p.Device)
		confirmed := own || p.Admitted && r.live != nil && r.live.name == s.Active && r.deniedAt == 0 &&
			r.live.peers[p.Entry].same(u.friend) && d.pinned(r.live.peers[p.Entry])
		label := ""
		if !confirmed {
			profile = store.MemberProfile{}
		} else if own {
			state = "self"
		} else {
			state, label = d.deviceTrust(u)
		}
		v := obj{"id": p.Entry, "account": p.Account, "device": hx(p.Device), "self": own, "confirmed": confirmed, "name": profile.DisplayName, "avatar": profile.AvatarRevision, "label": label,
			"fingerprint": hx(u.Hash), "trust": state, "formal": p.Admitted}
		if confirmed {
			v["platform"] = group.DevicePlatform(p.Platform)
			if p.Alias != "" {
				v["alias"] = p.Alias
				if r.media != nil && !own {
					v["trackGeneration"] = r.media.trackID(p.Entry, p.Alias)
				}
			}
			if previous > now && r.previousDirection(p.Entry) {
				v["previousPlaybackDeadline"] = previous
			}
			if !own && !r.suspended && r.live.rosterRevision == s.Revision && i < len(r.security.rows) {
				row := r.security.rows[i]
				if end := r.security.sampled + row.Remaining; row.Status == "fresh" && end > now {
					if r.grant > 0 {
						end = min(end, r.grant)
					}
					v["verificationDeadline"] = min(end, r.live.deadline, out["authorizationDeadline"].(int64))
				}
			}
		}
		if own {
			v["mic"] = r.mic
			v["listening"] = r.listen
		} else {
			if confirmed {
				if target := r.sasTarget(s, p.Entry); target != nil {
					v["verification"] = target.token
				}
			}
			if a := r.audio[p.Entry]; confirmed && ok && a.until > ticks() && a.code > 0 {
				v["audioDeadline"] = min(a.until, out["deadline"].(int64))
				v["mic"] = a.code%2 == 0
				v["listening"] = a.code >= 3
			}
		}
		if !own && confirmed && ok && r.listen && !r.interrupted && r.media != nil {
			v["diagnostic"] = r.media.diagnostic(p.Entry, r.live.name)
		}
		return v
	}
	members := []obj{}
	waiting := []obj{}
	for i, p := range s.Members {
		if r.withdrawn(p.Entry) {
			continue
		}
		members = append(members, row(i, p))
	}
	for _, w := range s.Waiting {
		if r.deniedAt != 0 || r.withdrawn(w.Entry) || w.ExpiresInMS <= now-s.received {
			continue
		}
		// Technical progress only. A reservation is not a verified peer
		// or a SAS invitation. Eligibility reports stay in the engine.
		v := obj{"id": w.Entry, "self": w.Entry == r.entry, "status": w.Status,
			"retrying": slices.Contains(s.retrying, w.Entry), "expiring": w.Expiring,
			"remaining": w.ExpiresInMS - (now - s.received)}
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

// A slow desktop pipe cannot delay expiry checks or permit renewal. Only
// snapshot requests coalesce. Every grade decision remains in changes.
func (r *admission) requestView() {
	select {
	case r.dirty <- struct{}{}:
	default:
	}
}

func (r *admission) publishUpdates() {
	for {
		select {
		case <-r.ctx.Done():
			return
		case <-r.dirty:
			r.publish()
		}
	}
}

func (r *admission) publish() {
	r.render.Lock()
	defer r.render.Unlock()
	r.publishLocked()
}

func (r *admission) publishLocked() {
	if r.ctx.Err() == nil {
		r.gate.Lock()
		view := r.viewLocked()
		changes := r.security.changes
		r.security.changes = nil
		r.gate.Unlock()
		r.notify("room", view)
		r.publishedRevision = view["leaseRevision"].(uint64)
		r.publishedTracks = make(map[string]uint64)
		peers, _ := view["peers"].([]obj)
		for _, peer := range peers {
			if track, ok := peer["trackGeneration"].(uint64); ok && track != 0 {
				r.publishedTracks[peer["id"].(string)] = track
			}
		}
		for _, event := range changes {
			// Block from activation, start the bounded playback wait at
			// dispatch. Never hold the admission gate while writing IPC.
			r.gate.Lock()
			if r.ctx.Err() != nil {
				r.gate.Unlock()
				return
			}
			if event["eventId"] == r.security.warning {
				r.security.waitUntil = ticks() + 300
			}
			r.gate.Unlock()
			r.notify("securityChanged", event)
		}
	}
}

// A renewal or first packet on a new track can beat publishUpdates. Publish
// the pending snapshot first, without retaining any packet past this single
// synchronous delivery. A later publication or left must not pass this write.
func (r *admission) deliverAudio(peer string, track uint64, d voiceDelivery, current func() bool, send func()) {
	r.render.RLock()
	behind := func() bool {
		return r.publishedRevision < d.revision ||
			r.publishedRevision == d.revision && r.publishedTracks[peer] < track
	}
	if behind() {
		r.render.RUnlock()
		r.render.Lock()
		defer r.render.Unlock()
		if behind() && current() && ticks() < d.until {
			r.publishLocked()
		}
	} else {
		defer r.render.RUnlock()
	}
	if r.ctx.Err() != nil || track == 0 || r.publishedRevision != d.revision || r.publishedTracks[peer] != track ||
		!current() || ticks() >= d.until {
		return
	}
	r.gate.Lock()
	valid := r.delivery == d.generation && r.revision == d.revision && r.listen && !r.interrupted
	r.gate.Unlock()
	if valid && ticks() < d.until {
		send()
	}
}
