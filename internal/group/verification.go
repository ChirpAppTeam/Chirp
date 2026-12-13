package group

import (
	"context"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// Friend invitations may also pin a device. Only an accepted exchange between
// the two original room logins can affect the timer. No SAS payload crosses
// this boundary, and even a completed exchange cannot set a trust result.
type VerificationStart func(ctx context.Context, guest string, until time.Time, ended <-chan VerificationEnd)

type VerificationEnd struct {
	At        time.Time
	Delivered bool
}

type verification struct {
	peer  string
	until time.Time
	ended <-chan VerificationEnd
}

// Bind at invitation creation, then recheck on acceptance. An old invite
// cannot extend a rejoin, a different session, or a revised formal roster.
func (h *Hub) VerificationFor(login, target string) VerificationStart {
	h.mu.Lock()
	defer h.mu.Unlock()
	var start VerificationStart
	for name, r := range h.rooms {
		for _, d := range r.waiting {
			w := r.requests[d.Entry]
			if w == nil {
				continue
			}
			for _, m := range r.members {
				if !w.pairs[m.Entry].missing() {
					continue
				}
				var guest string
				switch {
				case d.Login == login && m.Account == target:
					guest = m.Login
				case m.Login == login && d.Account == target:
					guest = d.Login
				default:
					continue
				}
				if start != nil {
					return nil // Ambiguous across rooms. Keep the ordinary friend exchange.
				}
				start = h.verificationStart(name, r, d, m, guest)
			}
		}
	}
	return start
}

func (h *Hub) verificationStart(
	name string,
	r *room,
	d, m store.Place,
	guest string,
) VerificationStart {
	session, revision := string(r.session), r.revision
	return func(ctx context.Context, login string, until time.Time, ended <-chan VerificationEnd) {
		if login != guest {
			return
		}
		h.mu.Lock()
		defer h.mu.Unlock()
		current, err := h.refresh(ctx, name)
		if err != nil || string(current.session) != session || current.revision != revision {
			return
		}
		other, member := find(current.waiting, d.Entry), find(current.members, m.Entry)
		if other == nil || member == nil || !other.SameIdentity(d) || !member.SameIdentity(m) {
			return
		}
		w := current.requests[d.Entry]
		now := time.Now()
		if !w.pairs[m.Entry].missing() || !now.Before(until) || !now.Before(current.deadline(d.Entry)) {
			return
		}
		w.progress = now
		w.verifying = &verification{peer: m.Entry, until: until, ended: ended}
		current.signalRequest(d.Entry)
	}
}
