package group

import (
	"bytes"
	"context"
	"crypto/sha512"
	"slices"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// Keep the canonical request digest through the lifetime of this active
// round. Neither a retry nor a permit needs the original outgoing row.
type acceptDigests map[string][sha512.Size384]byte

func (q Request) acceptDigest(rotate bool, n int) ([sha512.Size384]byte, error) {
	if !q.validFields("accept") || (q.RotateBoxes != nil) != rotate ||
		(rotate && !validReportBoxes(*q.RotateBoxes, n-1, rotateBoxSize)) {
		return [sha512.Size384]byte{}, store.ErrInvalid
	}
	// Decode already required a byte-for-byte round trip of Request.
	wire, err := httprequest.Encode(q)
	if err != nil {
		return [sha512.Size384]byte{}, err
	}
	return sha512.Sum384(wire), nil
}

func (c *candidate) recordChallenge(r *room, me *material, challenge []byte) error {
	if me.challenge != nil {
		if !bytes.Equal(me.challenge, challenge) {
			return store.ErrConflict
		}
		return nil
	}
	for _, row := range c.rows {
		if bytes.Equal(row.challenge, challenge) {
			return store.ErrConflict
		}
	}
	me.challenge = bytes.Clone(challenge)
	// Publish once in roster order. Streams that already consumed
	// verify_ready need another wake for the challenge row alone.
	out := make([][]byte, len(c.members))
	for i, p := range c.members {
		out[i] = c.rows[p.Entry].challenge
		if out[i] == nil {
			return nil
		}
	}
	c.challenges = out
	r.signal(c.members)
	return nil
}

type RotateInit struct {
	Entry       string       `cbor:"entry_id"`
	Challenge   []byte       `cbor:"challenge"`
	RotateBoxes [][]byte     `cbor:"rotate_boxes"`
	Grant       *RotateGrant `cbor:"grant"` // A missing grant must encode as explicit null.
	grantUntil  time.Time
}

type RotateGrant struct {
	TTLMS     int64        `cbor:"ttl_ms"`
	RefreshMS int64        `cbor:"refresh_ms"`
	Rotation  rotationInfo `cbor:"rotation"`
}

// Each row and column skips its own diagonal. Only this recipient's
// challenge and inbound column survive in its ordered decision.
func (c *candidate) rotateInit(to int, until time.Time) *RotateInit {
	entry := c.members[to].Entry
	init := &RotateInit{
		Entry: entry, Challenge: c.rows[entry].challenge, grantUntil: until,
		RotateBoxes: make([][]byte, 0, len(c.members)-1),
	}
	for from, p := range c.members {
		if from == to {
			continue
		}
		slot := to
		if from < to {
			slot--
		}
		init.RotateBoxes = append(init.RotateBoxes, c.rows[p.Entry].rotateBoxes[slot])
	}
	return init
}

// Called at dequeue and again after the tunnel's SQL checks. Expiry of
// the optional grant leaves an otherwise valid decision consumable.
func (r *room) prepareRotation(s *Stream, ev *Event, now time.Time) bool {
	a := r.content(s.entry, ev.Round, now)
	init := ev.RotateInit
	if a == nil || !a.rotate || ev.Kind != "switch" || ev.CandidateKind != "rotate" ||
		init == nil || init.Entry != s.entry || r.streams[s.entry] != s ||
		!bytes.Equal(ev.Session, r.session) || ev.Revision != r.revision || ev.Base != a.base ||
		!slices.Equal(ev.Target, a.entries) || !bytes.Equal(ev.Hash, a.hash) ||
		!slices.EqualFunc(ev.Members, r.members, store.Place.SameIdentity) {
		return false
	}
	ev.OldReceiveMS = max(0, a.grace.Sub(now).Milliseconds())
	init.Grant = nil
	if ttl := init.grantUntil.Sub(now).Milliseconds(); ttl > 0 {
		init.Grant = &RotateGrant{TTLMS: ttl, RefreshMS: refreshMS, Rotation: r.rotationInfo(a, now)}
	}
	return true
}

// RecheckRotation accounts for checks between dequeue and writing. The
// caller must end the stream on failure, without writing any later event.
func (h *Hub) RecheckRotation(ctx context.Context, s *Stream, ev *Event) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	r, err := h.refresh(ctx, s.room)
	return err == nil && r.prepareRotation(s, ev, time.Now())
}
