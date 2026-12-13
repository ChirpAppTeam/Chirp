package group

import (
	"bytes"
	"context"
	"errors"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// Report has its own wire shape. In particular, a report cannot carry an
// arbitrary group payload, a friend record or any verification material.
type Report struct {
	Room      string         `cbor:"room"`
	Entry     string         `cbor:"entry_id"`
	Session   []byte         `cbor:"session"`
	Revision  uint64         `cbor:"roster_revision"`
	RequestID string         `cbor:"request_id"`
	Results   []ReportResult `cbor:"results"`
}

type ReportResult struct {
	Peer   string `cbor:"peer"`
	Device []byte `cbor:"device"`
	Seq    uint64 `cbor:"seq"`
	Result string `cbor:"result"`
}

type WaitingEntry struct {
	store.Place
	Status      string     `cbor:"status"`
	Pairs       []PairView `cbor:"pairs"`
	ExpiresInMS int64      `cbor:"expires_in_ms"`
	Expiring    bool       `cbor:"expiring"`
}

type PairView struct {
	Peer          string `cbor:"peer"` // Always the formal entry, even for its own view.
	MemberResult  string `cbor:"member_result,omitempty"`
	WaitingResult string `cbor:"waiting_result,omitempty"`
}

type answer struct {
	seq   uint64
	value string
}

type pairResults struct {
	member, waiting answer
	completed       bool // Flipping a result back and forth is not new progress.
}

func (p pairResults) missing() bool {
	return p.member.value == "missing" || p.waiting.value == "missing"
}

func (p pairResults) trusted() bool {
	return p.member.value == "trusted" && p.waiting.value == "trusted"
}

// The room owns these records only for the current session and roster
// revision. The entry and peer keys thus fix both logins and devices.
type waitingRequest struct {
	pairs      map[string]pairResults
	progress   time.Time
	verifying  *verification
	queuedOnce bool
	stage      buildStage
	warned     bool
}

func (r *room) resetReports() {
	for _, w := range r.requests {
		clear(w.pairs)
		w.verifying = nil
		w.queuedOnce = false
		w.stage = 0
	}
}

func (r *room) signalRequest(entry string) {
	r.streams[entry].markChanged()
	r.signal(r.members)
}

func (r *room) waitingStatus(entry string) string {
	if r.next.includes(entry) {
		return "preparing"
	}
	return r.reportStatus(entry)
}

// Recheck both directions even while the public status says "preparing".
func (r *room) reportStatus(entry string) string {
	w := r.requests[entry]
	ready := len(r.members) > 0
	for _, m := range r.members {
		p := w.pairs[m.Entry]
		if p.missing() {
			return "verification"
		}
		ready = ready && p.trusted()
	}
	if ready {
		return "queued"
	}
	return "checking"
}

func (r *room) deadline(entry string) time.Time {
	w := r.requests[entry]
	switch r.waitingStatus(entry) {
	case "preparing":
		end := w.progress.Add(r.timeouts.Build)
		// A first candidate times out with its reservation. An addition
		// can yield to rotation and keep the original request deadline.
		if hard := r.next.start.Add(recoverAfter); r.next.kind == "first" && hard.Before(end) {
			return hard
		}
		return end
	case "queued":
		return w.progress.Add(r.timeouts.Build)
	default:
		if v := w.verifying; v != nil {
			return v.until
		}
		return w.progress.Add(r.timeouts.Idle)
	}
}

func (w *waitingRequest) expiring(now, end time.Time) bool {
	lead := min(30*time.Second, end.Sub(w.progress)/2)
	return !now.Before(end.Add(-lead))
}

func (r *room) waitingView(entry string, now time.Time) []WaitingEntry {
	formal := find(r.members, entry) != nil
	out := []WaitingEntry{}
	for _, p := range r.waiting {
		if !formal && p.Entry != entry {
			continue
		}
		w := r.requests[p.Entry]
		end := r.deadline(p.Entry)
		row := WaitingEntry{
			Place: p, Status: r.waitingStatus(p.Entry), Pairs: []PairView{},
			ExpiresInMS: max(0, end.Sub(now).Milliseconds()), Expiring: w.expiring(now, end),
		}
		for _, m := range r.members {
			if formal && m.Entry != entry {
				continue
			}
			pair := w.pairs[m.Entry]
			row.Pairs = append(row.Pairs, PairView{
				Peer: m.Entry, MemberResult: pair.member.value, WaitingResult: pair.waiting.value,
			})
		}
		out = append(out, row)
	}
	return out
}

// Sync applies timeouts before capacity checks and heartbeats.
func (h *Hub) Sync(ctx context.Context, name string) error {
	h.mu.Lock()
	defer h.mu.Unlock()
	_, err := h.refresh(ctx, name)
	if errors.Is(err, store.ErrAdmissionChanged) {
		return nil
	}
	return err
}

// Reserve starts tracking a place even if nobody opens an event stream.
// Recheck after the write so a retry crossing expiry cannot return a dead ID.
func (h *Hub) Reserve(ctx context.Context, m store.Member, name string, revision int64) (string, error) {
	if err := h.Sync(ctx, name); err != nil {
		return "", err
	}
	entry, err := h.db.Reserve(ctx, m, name, revision)
	if err != nil {
		return "", err
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	_, err = h.access(ctx, m, name, entry)
	return entry, err
}

// Check the old deadline before a roster change or a new candidate can
// change the timer. Only release an exact reservation, never an admission.
func (r *room) expired(places []store.Place, now time.Time) *store.Place {
	for _, p := range r.waiting {
		current := find(places, p.Entry)
		if current == nil || !current.SameIdentity(p) {
			continue
		}
		w := r.requests[p.Entry]
		if v := w.verifying; v != nil {
			select {
			case finished := <-v.ended:
				if !finished.At.Before(v.until) {
					return current
				}
				// A finished exchange needs time to save and report on both
				// devices. Cancellation gives no extra time beyond its start.
				if finished.Delivered {
					w.progress = finished.At
				}
				w.verifying = nil
				r.signalRequest(p.Entry)
			default:
			}
		}
		if !now.Before(r.deadline(p.Entry)) {
			return current
		}
	}
	return nil
}

// Rebinding to a new roster can shorten a previously queued or verifying
// request's deadline. Never publish that request for one more operation.
func (r *room) warnWaiting(now time.Time) *store.Place {
	for i := range r.waiting {
		entry := r.waiting[i].Entry
		w := r.requests[entry]
		end := r.deadline(entry)
		if !now.Before(end) {
			return &r.waiting[i]
		}
		warn := w.expiring(now, end)
		if warn != w.warned {
			w.warned = warn
			r.signalRequest(entry)
		}
	}
	return nil
}

type buildStage int

const (
	selectedStage buildStage = iota + 1
	pairedStage
	offeredStage
	consentedStage
	publishedStage
	readyStage
	verifyingStage
)

// Progress on this attempt can keep its slot, but retrying the same stages
// must not keep the reservation alive indefinitely across rotations.
func (r *room) buildProgress(c *candidate, stage buildStage, now time.Time) {
	if w := r.requests[c.joining]; w != nil && stage > w.stage {
		w.stage, w.progress = stage, now
		r.signalRequest(c.joining)
	}
}

func (h *Hub) Report(ctx context.Context, m store.Member, q Report) error {
	if !store.ValidRoomID(q.Room) || !store.ValidEntryID(q.Entry) || !store.ValidEntryID(q.RequestID) {
		return store.ErrInvalid
	}
	if len(q.Session) != 32 || q.Revision == 0 || len(q.Results) == 0 || len(q.Results) >= store.MaxRoomMembers {
		return store.ErrInvalid
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	r, err := h.access(ctx, m, q.Room, q.Entry)
	if err != nil {
		return err
	}
	if r.streams[q.Entry] == nil {
		return store.ErrDenied
	}
	return r.report(q, time.Now())
}

func (r *room) report(q Report, now time.Time) error {
	if q.Revision != r.revision || !bytes.Equal(q.Session, r.session) {
		return store.ErrConflict
	}
	w := r.requests[q.RequestID]
	fromWaiting := q.Entry == q.RequestID
	if w == nil || (!fromWaiting && find(r.members, q.Entry) == nil) {
		return store.ErrDenied
	}
	if !now.Before(r.deadline(q.RequestID)) {
		return store.ErrDenied
	}

	// Validate the entire batch before making even one direction visible.
	updates := make(map[string]pairResults, len(q.Results))
	for _, item := range q.Results {
		if !store.ValidEntryID(item.Peer) || len(item.Device) != 32 || item.Seq == 0 {
			return store.ErrInvalid
		}
		switch item.Result {
		case "trusted", "missing", "unavailable":
		default:
			return store.ErrInvalid
		}
		member := q.Entry
		peer := find(r.waiting, q.RequestID)
		if fromWaiting {
			member = item.Peer
			peer = find(r.members, member)
		}
		if peer == nil || peer.Entry != item.Peer || !bytes.Equal(peer.Device, item.Device) {
			return store.ErrDenied
		}
		if _, duplicate := updates[member]; duplicate {
			return store.ErrInvalid
		}
		p := w.pairs[member]
		side := &p.member
		if fromWaiting {
			side = &p.waiting
		}
		if item.Seq == side.seq && item.Result != side.value {
			return store.ErrConflict
		}
		if item.Seq > side.seq {
			*side = answer{seq: item.Seq, value: item.Result}
		}
		updates[member] = p
	}

	status, end := r.waitingStatus(q.RequestID), r.deadline(q.RequestID)
	for member, p := range updates {
		old := w.pairs[member]
		if p.trusted() && !p.completed {
			p.completed = true
			w.progress = now
		}
		if v := w.verifying; v != nil && v.peer == member && p.trusted() {
			w.verifying = nil
		}
		w.pairs[member] = p
		if old.member.value != p.member.value || old.waiting.value != p.waiting.value {
			r.streams[member].markChanged()
			r.streams[q.RequestID].markChanged()
		}
	}
	if r.reportStatus(q.RequestID) == "queued" && !w.queuedOnce {
		// Different pairs can first complete at different, non-overlapping times.
		w.queuedOnce = true
		w.progress = now
	}
	if r.active != nil {
		r.refreshRounds(now)
	}
	if r.waitingStatus(q.RequestID) != status || !r.deadline(q.RequestID).Equal(end) {
		r.signalRequest(q.RequestID)
	}
	return nil
}
