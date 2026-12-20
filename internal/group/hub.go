// Package group coordinates one ephemeral MLS group per room. The relay never
// has a pair secret, an MLS exporter or a chat decryption key.
package group

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"slices"
	"sync"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/config"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"golang.org/x/time/rate"
)

var ErrBusy = errors.New("room stream busy")

const VoiceProfile = "chirp-voice-tree-v2"
const Rotate = 60 * time.Second
const prepareAhead = 12 * time.Second
const recoverAfter = 90 * time.Second
const hardStop = 120 * time.Second

type Request struct {
	Room        string    `cbor:"room"`
	Entry       string    `cbor:"entry_id"`
	Session     []byte    `cbor:"session,omitempty"`
	Round       string    `cbor:"round,omitempty"`
	Peer        string    `cbor:"peer,omitempty"`
	Flight      int       `cbor:"flight,omitempty"`
	Data        []byte    `cbor:"data,omitempty"`
	Package     []byte    `cbor:"package,omitempty"`
	Hash        []byte    `cbor:"hash,omitempty"`
	AudioBoxes  *[][]byte `cbor:"audio_boxes,omitempty"`
	Challenge   []byte    `cbor:"challenge,omitempty"`
	RotateBoxes *[][]byte `cbor:"rotate_boxes,omitempty"`
}

// Only the endpoints interpret these packets. Route a different fixed-size
// ciphertext to each peer and discard the entire mailbox on round cutover.
type audioReport struct {
	boxes map[string][]byte
	until time.Time
}

func (a *active) expireAudio(now time.Time) {
	for id, report := range a.audio {
		if !now.Before(report.until) {
			delete(a.audio, id)
		}
	}
}

func validBoxes(boxes *[][]byte, count int) bool {
	if boxes == nil || *boxes == nil || len(*boxes) != count {
		return false
	}
	bootstrap := count == 0 || (*boxes)[0] == nil
	for _, box := range *boxes {
		if (bootstrap && box != nil) || (!bootstrap && len(box) != 37) {
			return false
		}
	}
	return true
}

func (a *active) audioSnapshot(entry string, boxes *[][]byte, now time.Time, ttl time.Duration) ([][]byte, error) {
	if !validBoxes(boxes, len(a.entries)-1) || !slices.Contains(a.entries, entry) {
		return nil, store.ErrInvalid
	}
	a.expireAudio(now)
	out := make([][]byte, 0, len(*boxes))
	packets := make(map[string][]byte, len(*boxes))
	for _, peer := range a.entries {
		if peer == entry {
			continue
		}
		p := (*boxes)[len(out)]
		if p != nil {
			packets[peer] = p
		}
		out = append(out, a.audio[peer].boxes[entry])
	}
	if len(packets) != 0 {
		if a.audio == nil {
			a.audio = make(map[string]audioReport)
		}
		a.audio[entry] = audioReport{packets, now.Add(ttl)}
	}
	// A retried bootstrap carries no report. Never renew a previous mailbox with it.
	return out, nil
}

// RoundReplaced stops an obsolete renewal without authorizing activation.
// The member must still receive the matching switch on its own stream.
type RoundReplaced struct {
	Code        string `cbor:"code"`
	Session     []byte `cbor:"session"`
	Entry       string `cbor:"entry_id"`
	Round       string `cbor:"round"`
	Replacement string `cbor:"replacement"`
	Hash        []byte `cbor:"hash"`
}

func (e *RoundReplaced) Error() string { return e.Code }

func (r *room) permit(q ReportRequest, now time.Time) (any, error) {
	a := r.current()
	if a == nil || !slices.Contains(a.entries, q.Entry) || !now.Before(a.start.Add(hardStop)) {
		return nil, store.ErrDenied
	}
	replaced := a.base != "" && q.Round == a.base && q.Entry != a.joining
	if q.Round != a.id && !replaced {
		return nil, store.ErrDenied
	}
	if len(q.Session) != 32 || !q.validFields("permit") {
		return nil, store.ErrInvalid
	}
	if !bytes.Equal(q.Session, r.session) {
		return nil, store.ErrConflict
	}
	count := len(a.entries) - 1
	if replaced && a.joining != "" {
		count--
	}
	if !validBoxes(q.AudioBoxes, count) || !validReportBoxes(q.TrustBoxes, count, activeBoxSize) {
		return nil, store.ErrInvalid
	}
	if replaced {
		return nil, &RoundReplaced{Code: "ROUND_REPLACED", Session: r.session, Entry: q.Entry,
			Round: q.Round, Replacement: a.id, Hash: a.hash}
	}
	ttl := a.permitTTL(now).Truncate(time.Millisecond)
	if ttl <= 0 {
		return nil, store.ErrDenied
	}
	trust, err := a.trustSnapshot(q.Entry, q.TrustBoxes, now, ttl)
	if err != nil {
		return nil, err
	}
	audio, err := a.audioSnapshot(q.Entry, q.AudioBoxes, now, ttl)
	if err != nil {
		return nil, err
	}
	return map[string]any{
		"session": r.session, "entry_id": q.Entry, "round": a.id, "refresh_ms": refreshMS,
		"ttl_ms": ttl.Milliseconds(), "audio_boxes": audio, "trust_boxes": trust, "rotation": r.rotationInfo(a, now),
	}, nil
}

type Event struct {
	State   *State `cbor:"state,omitempty"`
	Kind    string `cbor:"kind"`
	From    string `cbor:"from,omitempty"`
	Session []byte `cbor:"session,omitempty"`
	Round   string `cbor:"round,omitempty"`
	Flight  int    `cbor:"flight,omitempty"`
	Data    []byte `cbor:"data,omitempty"`
	// Only a switch carries the committed identities and confirmation.
	Revision      uint64        `cbor:"roster_revision,omitempty"`
	CandidateKind string        `cbor:"candidate_kind,omitempty"`
	Target        []string      `cbor:"target,omitempty"`
	Members       []store.Place `cbor:"members,omitempty"`
	Hash          []byte        `cbor:"hash,omitempty"`
	Base          string        `cbor:"base,omitempty"`
	OldReceiveMS  int64         `cbor:"old_receive_ms,omitempty"`
	RotateInit    *RotateInit   `cbor:"rotate_init,omitempty"`
}
type Stream struct {
	room, entry string
	platform    string
	queue       []Event
	changed     bool
	beforeState int // Number of queued events ahead of the coalesced snapshot.
	wake        chan struct{}
	done        chan struct{}
	limit       *rate.Limiter
}

const queueLimit = 32

func (s *Stream) notify() {
	select {
	case s.wake <- struct{}{}:
	default:
	}
}

// State is a view for one entry. Only the ordered stream can convey cutover.
type State struct {
	VoiceProfile     string         `cbor:"voice_profile"`
	Session          []byte         `cbor:"session"`
	Revision         uint64         `cbor:"roster_revision"`
	Members          []store.Place  `cbor:"members"`
	Waiting          []WaitingEntry `cbor:"waiting"`
	Candidate        string         `cbor:"candidate,omitempty"`
	CandidateKind    string         `cbor:"candidate_kind,omitempty"`
	Target           []string       `cbor:"target,omitempty"`
	Creator          string         `cbor:"creator,omitempty"`
	Base             string         `cbor:"base,omitempty"`
	VerifyReady      bool           `cbor:"verify_ready,omitempty"`
	RotateChallenges [][]byte       `cbor:"rotate_challenges,omitempty"`
	Active           string         `cbor:"active,omitempty"`
	Hash             []byte         `cbor:"hash,omitempty"`
}
type active struct {
	accepts                acceptDigests
	rotate                 bool
	audio                  map[string]audioReport
	trust                  map[[2]string]trustReport
	id                     string
	base, joining          string // Only the immediate predecessor. The new entry never held it.
	entries                []string
	hash                   []byte
	start, switched, grace time.Time
	addAttempts            int
	rotateFirst            bool
}
type room struct {
	session   []byte
	revision  uint64
	members   []store.Place // Formal identities, even while rebuilding without an active round.
	waiting   []store.Place
	requests  map[string]*waitingRequest
	timeouts  config.RoomTimeouts
	departing []store.Place
	streams   map[string]*Stream
	paired    map[string]bool // Surviving entries of the last committed roster. Every pair was confirmed.
	next      *candidate
	active    *active
	rotation  rotationSeries
}
type Hub struct {
	mu       sync.Mutex
	db       *store.Store
	rooms    map[string]*room
	timeouts config.RoomTimeouts
}

func New(db *store.Store, timeouts config.RoomTimeouts) *Hub {
	return &Hub{db: db, rooms: make(map[string]*room), timeouts: timeouts}
}
func nonce() []byte { b := make([]byte, 32); rand.Read(b); return b }

func (s *Stream) markChanged() {
	if s == nil || s.changed {
		return
	}
	s.changed = true
	// Do not let a continuous run of newer chats starve a roster update.
	// An ordered decision is a barrier. Pairs after it need the latest roster.
	s.beforeState = len(s.queue)
	for i := len(s.queue) - 1; i >= 0; i-- {
		if s.queue[i].Kind == "switch" {
			break
		}
		if s.queue[i].Kind == "pair" {
			s.beforeState = i
		}
	}
	s.notify()
}

func (s *Stream) discard(remove func(Event) bool) {
	// Preserve the snapshot's position relative to the surviving events.
	kept := s.queue[:0]
	for _, e := range s.queue {
		if !remove(e) {
			kept = append(kept, e)
		} else if s.changed && len(kept) < s.beforeState {
			s.beforeState--
		}
	}
	clear(s.queue[len(kept):])
	s.queue = kept
}

func (r *room) signal(places []store.Place) {
	for _, p := range places {
		r.streams[p.Entry].markChanged()
	}
}

func ids(m []store.Place) []string {
	out := make([]string, len(m))
	for i, p := range m {
		out[i] = p.Entry
	}
	return out
}

func find(places []store.Place, entry string) *store.Place {
	for i := range places {
		if places[i].Entry == entry {
			return &places[i]
		}
	}
	return nil
}

func (r *room) place(entry string) *store.Place {
	if p := find(r.members, entry); p != nil {
		return p
	}
	return find(r.waiting, entry)
}

// A lost stream must also release its exact SQL place. Keep failed departures
// behind the same barrier as the next operation, including re-subscription.
func (r *room) drop(entry string) {
	if p := r.place(entry); p != nil && r.streams[entry] != nil {
		r.departing = append(r.departing, *p)
	}
	r.forget(entry)
}

func (r *room) forget(entry string) {
	delete(r.requests, entry)
	if s := r.streams[entry]; s != nil {
		close(s.done)
		delete(r.streams, entry)
		clear(s.queue)
		s.queue = nil
	}
	if r.active != nil && slices.Contains(r.active.entries, entry) {
		r.retire()
	}
	if r.next.includes(entry) {
		r.dropCandidate()
	}
	delete(r.paired, entry)
}

// A departure from the formal roster invalidates every content event for
// that roster, including queued cutovers. Surviving session pairs stay valid.
func (r *room) retire() {
	r.active = nil
	r.dropCandidate()
	for _, s := range r.streams {
		clear(s.queue)
		s.queue = s.queue[:0]
		s.beforeState = 0
	}
	r.signal(r.members)
}

// Always read the current SQL roster under the hub lock. A delayed watcher
// cannot issue a lease or deliver queued ciphertext against an old roster.
func (h *Hub) refresh(ctx context.Context, name string) (*room, error) {
	r := h.rooms[name]
	for r != nil && len(r.departing) != 0 {
		p := r.departing[0]
		if _, err := h.db.Leave(ctx, store.Member{ID: p.Account, LoginID: p.Login}, name, p.Entry); err != nil {
			return nil, err
		}
		r.departing = r.departing[1:]
	}
	for {
		m, err := h.db.Places(ctx, name)
		if err != nil {
			return nil, err
		}
		if len(m) > store.MaxRoomMembers {
			return nil, store.ErrRoomFull
		}
		if len(m) == 0 {
			if r != nil {
				for e := range r.streams {
					r.forget(e)
				}
				delete(h.rooms, name)
			}
			return nil, store.ErrAdmissionChanged
		}
		if r == nil {
			r = &room{streams: make(map[string]*Stream), timeouts: h.timeouts}
			h.rooms[name] = r
		}
		now := time.Now()
		expired := r.expired(m, now)
		if expired == nil {
			r.updatePlaces(m)
			r.refreshRounds(now)
			expired = r.warnWaiting(now)
		}
		if expired == nil {
			return r, nil
		}
		if err := h.db.ReleaseReservation(ctx, name, *expired); err != nil {
			return nil, err
		}
	}
}

func (r *room) updatePlaces(places []store.Place) {
	oldMembers, oldWaiting := r.members, r.waiting
	r.members, r.waiting = []store.Place{}, []store.Place{}
	for _, p := range places {
		if p.Admitted {
			r.members = append(r.members, p)
		} else {
			r.waiting = append(r.waiting, p)
		}
	}

	// Only a surviving formal identity can carry an established session.
	// Before the first admission, overlapping reservations keep their session.
	survivor := false
	for _, p := range oldMembers {
		if current := r.place(p.Entry); current != nil && current.SameIdentity(p) {
			survivor = true
		} else {
			r.forget(p.Entry)
		}
	}
	for _, p := range oldWaiting {
		if current := r.place(p.Entry); current == nil || !current.SameIdentity(p) {
			r.forget(p.Entry)
		} else if len(oldMembers) == 0 {
			survivor = true
		}
	}

	switch {
	case !survivor:
		r.retire()
		clear(r.paired)
		r.resetReports()
		r.session, r.revision = nonce(), 1
		r.rotation = rotationSeries{reason: "initial_connection"}
		r.signal(r.waiting)
	case !slices.EqualFunc(oldMembers, r.members, store.Place.SameIdentity):
		r.retire()
		r.revision++
		r.resetReports()
		r.rotation = rotationSeries{reason: "members_changed"}
		r.signal(r.waiting)
	case !slices.EqualFunc(oldWaiting, r.waiting, store.Place.SameIdentity) ||
		!slices.EqualFunc(oldMembers, r.members, func(a, b store.Place) bool { return a.Alias == b.Alias }):
		r.signal(r.members)
	}
	if r.requests == nil {
		r.requests = make(map[string]*waitingRequest)
	}
	for _, p := range r.waiting {
		if r.requests[p.Entry] == nil {
			r.requests[p.Entry] = &waitingRequest{pairs: make(map[string]pairResults), progress: time.Now()}
		}
	}
}

func (h *Hub) Run(ctx context.Context) {
	t := time.NewTicker(time.Second)
	defer t.Stop()
	for {
		changed := h.db.Changes().Admissions()
		h.mu.Lock()
		for name := range h.rooms {
			_, _ = h.refresh(ctx, name)
		}
		h.mu.Unlock()
		select {
		case <-ctx.Done():
			return
		case <-changed:
		case <-t.C:
		}
	}
}

func (h *Hub) access(ctx context.Context, m store.Member, room, entry string) (*room, error) {
	r, err := h.refresh(ctx, room)
	if err != nil {
		return nil, err
	}
	p := r.place(entry)
	if p == nil || p.Login != m.LoginID || p.Account != m.ID || !bytes.Equal(p.Device, m.Device) {
		return nil, store.ErrDenied
	}
	return r, nil
}

// FormalPair survives unrelated roster changes and key rotations. Closing
// either original subscription invalidates even an outstanding SAS read.
type FormalPair struct {
	From, To         store.Place
	FromDone, ToDone <-chan struct{}
}

func (h *Hub) SASPair(ctx context.Context, name string, session []byte, from, to string) (*FormalPair, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	r := h.rooms[name]
	if r == nil || !bytes.Equal(session, r.session) || from == to || !r.paired[from] || !r.paired[to] ||
		r.streams[from] == nil || r.streams[to] == nil {
		return nil, store.ErrDenied
	}
	// Read both places in one snapshot. SAS never drives the scheduler,
	// renews a heartbeat or extends a reservation.
	places, err := h.db.Places(ctx, name)
	if err != nil {
		return nil, err
	}
	for _, entry := range []string{from, to} {
		old, p := find(r.members, entry), find(places, entry)
		if old == nil || p == nil || !p.Admitted || !p.SameIdentity(*old) {
			return nil, store.ErrDenied
		}
	}
	return &FormalPair{*find(r.members, from), *find(r.members, to), r.streams[from].done, r.streams[to].done}, nil
}

// DevicePlatform restricts the untrusted display hint to known client families.
func DevicePlatform(value string) string {
	switch value {
	case "windows", "ios", "macos", "android":
		return value
	default:
		return ""
	}
}

func (h *Hub) Subscribe(ctx context.Context, m store.Member, name, entry, platform string) (*Stream, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	r, err := h.access(ctx, m, name, entry)
	if err != nil {
		return nil, err
	}
	if r.streams[entry] != nil {
		return nil, store.ErrConflict
	}
	s := &Stream{
		platform: DevicePlatform(platform),
		room:     name, entry: entry, queue: make([]Event, 0, queueLimit),
		wake: make(chan struct{}, 1), done: make(chan struct{}), limit: rate.NewLimiter(32, 48),
	}
	r.streams[entry] = s
	s.markChanged()
	if r.next.includes(entry) {
		r.signal(r.next.members)
	}
	return s, nil
}
func (h *Hub) Unsubscribe(s *Stream) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if r := h.rooms[s.room]; r != nil && r.streams[s.entry] == s {
		r.drop(s.entry)
		// Wake the lobby and release the slot even without another group request.
		// Run retries failed writes; refresh also gates every subsequent grant.
		_, _ = h.refresh(context.Background(), s.room)
	}
}

func (h *Hub) Next(ctx context.Context, s *Stream) (Event, error) {
	for {
		if err := ctx.Err(); err != nil {
			return Event{}, err
		}
		h.mu.Lock()
		r, err := h.refresh(ctx, s.room)
		if err != nil || r.streams[s.entry] != s {
			h.mu.Unlock()
			return Event{}, store.ErrAdmissionChanged
		}
		ev, ok := r.poll(s, time.Now())
		h.mu.Unlock()
		if ok {
			return ev, nil
		}
		select {
		case <-ctx.Done():
			return Event{}, ctx.Err()
		case <-s.done:
			return Event{}, store.ErrAdmissionChanged
		case <-s.wake:
		}
	}
}

// Pair messages need the latest roster first. Accepted chat must precede a
// subsequent join or periodic cutover. Removal purges affected events first.
func (r *room) poll(s *Stream, now time.Time) (Event, bool) {
	if s.changed && (s.beforeState == 0 || len(s.queue) == 0) {
		s.changed = false
		st := r.state(s.entry, now)
		return Event{Kind: "state", State: &st}, true
	}
	if len(s.queue) == 0 {
		return Event{}, false
	}
	if s.changed {
		s.beforeState--
	}
	ev := s.queue[0]
	s.queue = slices.Delete(s.queue, 0, 1)
	if ev.CandidateKind == "rotate" {
		if !r.prepareRotation(s, &ev, now) {
			// A superseded decision cannot be replaced by a later switch
			// or a snapshot. Terminate this subscription at the barrier.
			r.drop(s.entry)
			return Event{}, false
		}
	} else if ev.Kind == "switch" && ev.Base != "" {
		if a := r.current(); a != nil && a.id == ev.Round {
			ev.OldReceiveMS = max(0, a.grace.Sub(now).Milliseconds())
		}
	}
	return ev, true
}

func (r *room) writable(s *Stream) error {
	if s == nil {
		return store.ErrConflict
	}
	limit := queueLimit
	if c := r.next; c != nil && c.committing && c.includes(s.entry) {
		limit-- // Reserved for the decision while the writer is busy.
	}
	if len(s.queue) >= limit {
		r.drop(s.entry)
		return ErrBusy
	}
	return nil
}

func (s *Stream) send(e Event) { s.queue = append(s.queue, e); s.notify() }

// Successive roster changes can consume a whole burst preparing candidates.
// Keep two tokens for the first grant and chat after cutover. Waiting reports
// and queries have independent limits at the HTTP boundary.
func (s *Stream) allow(op string) bool {
	if op != "permit" && op != "chat" && s.limit.Tokens() < 3 {
		return false
	}
	return s.limit.Allow()
}

func (r *room) current() *active {
	a := r.active
	if a == nil || len(a.entries) != len(r.members) {
		return nil
	}
	for i, p := range r.members {
		if p.Entry != a.entries[i] || !p.Admitted || r.streams[p.Entry] == nil {
			return nil
		}
	}
	return a
}

func (r *room) content(entry, round string, now time.Time) *active {
	a := r.current()
	if a == nil || a.id != round || !slices.Contains(a.entries, entry) || !now.Before(a.start.Add(hardStop)) {
		return nil
	}
	return a
}

// Decorate only the outgoing roster. The stored and candidate identities
// never depend on the platform, and applicants don't get these hints.
func (r *room) memberView(formal bool) []store.Place {
	members := slices.Clone(r.members)
	for i := range members {
		p := &members[i]
		if !formal {
			p.Alias = ""
		} else if s := r.streams[p.Entry]; s != nil {
			p.Platform = s.platform
		}
	}
	return members
}

func (r *room) state(entry string, now time.Time) State {
	formal := find(r.members, entry) != nil
	st := State{VoiceProfile: VoiceProfile, Session: r.session, Revision: r.revision, Members: r.memberView(formal)}
	if !formal {
		if find(r.waiting, entry) == nil {
			return State{}
		}
	} else if a := r.current(); a != nil {
		st.Active = a.id
		st.Hash = a.hash
	}
	st.Waiting = r.waitingView(entry, now)
	if c := r.next; c.includes(entry) {
		st.Candidate, st.CandidateKind = c.id, c.kind
		if st.Active != "" {
			st.Base = c.base
		}
		st.Target = ids(c.members)
		st.Creator = st.Target[0]
		st.VerifyReady = c.verifyReady
		if formal && c.kind == "rotate" && c.verifyReady && c.challenges != nil {
			st.RotateChallenges = cloneBoxes(c.challenges)
		}
	}
	return st
}

func (h *Hub) Handle(ctx context.Context, m store.Member, op string, q ReportRequest) (any, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	r, err := h.access(ctx, m, q.Room, q.Entry)
	if err != nil {
		return nil, err
	}
	if op == "state" {
		if q.Round != "" || !q.validFields(op) {
			return nil, store.ErrInvalid
		}
		return r.state(q.Entry, time.Now()), nil
	}
	s := r.streams[q.Entry]
	if s == nil {
		return nil, store.ErrDenied
	}
	if !s.allow(op) {
		return nil, ErrBusy
	}
	switch op {
	case "pair":
		return nil, r.pair(q.Request)
	case "permit":
		return r.permit(q, time.Now())
	case "chat":
		a := r.content(q.Entry, q.Round, time.Now())
		if a == nil {
			return nil, store.ErrDenied
		}
		if !q.validFields(op) || !validChat(q.Entry, a, q.Data) {
			return nil, store.ErrInvalid
		}
		for _, e := range a.entries {
			if e != q.Entry {
				if err := r.writable(r.streams[e]); err != nil {
					return nil, err
				}
			}
		}
		for _, e := range a.entries {
			if e != q.Entry {
				r.streams[e].send(Event{Kind: "chat", From: q.Entry, Round: a.id, Data: q.Data})
			}
		}
		return nil, nil
	default:
		if op == "accept" {
			if a := r.content(q.Entry, q.Round, time.Now()); a != nil {
				digest, err := q.acceptDigest(a.rotate, len(a.entries))
				if err != nil {
					return nil, err
				}
				if prior, ok := a.accepts[q.Entry]; !ok || prior != digest {
					return nil, store.ErrConflict
				}
				return nil, nil // Retry after a lost reply. Never enqueue another switch.
			}
		}
		c := r.next
		// A waiting caller cannot probe whether somebody else has a candidate.
		if !c.includes(q.Entry) {
			if find(r.waiting, q.Entry) != nil {
				return nil, store.ErrDenied
			}
			return nil, store.ErrConflict
		}
		if c.id != q.Round {
			return nil, store.ErrConflict
		}
		for _, p := range c.members {
			if r.streams[p.Entry] == nil {
				return nil, store.ErrConflict
			}
		}
		if !q.validFields(op) {
			return nil, store.ErrInvalid
		}
		if op == "abort" {
			if c.kind != "add" {
				return nil, store.ErrConflict
			}
			r.dropCandidate()
			r.refreshRounds(time.Now())
			return nil, nil
		}
		out, err := c.handle(op, q, r)
		if err != nil || op != "accept" || len(c.accepts) != len(c.members) || c.committing {
			return out, err
		}
		r.refreshRounds(time.Now())
		if r.next != c || !r.canCommit(c) {
			return nil, store.ErrConflict
		}
		// Reserve one ordered commit slot on each target stream before writing.
		for _, p := range c.members {
			if err := r.writable(r.streams[p.Entry]); err != nil {
				return nil, err
			}
		}
		if err := h.admitAndCommit(ctx, q.Room, r, c); err != nil {
			if errors.Is(err, store.ErrAdmissionChanged) {
				// The target or its deadline changed during acceptance.
				return nil, store.ErrConflict
			}
			return nil, err
		}
		return out, nil
	}
}

// Called and returned with h.mu held. Promotion changes SQL membership and
// remains serialized with the hub. A rotation only validates the frozen
// roster, so permit, chat and departures can proceed during the writer wait.
func (h *Hub) admitAndCommit(ctx context.Context, name string, r *room, c *candidate) error {
	end := r.commitDeadline(c)
	if c.kind != "rotate" {
		if err := h.db.AdmitRound(ctx, name, c.members, end); err != nil {
			return err
		}
		r.commit(c, time.Now())
		return nil
	}
	c.committing = true
	h.mu.Unlock()
	err := h.db.AdmitRound(ctx, name, c.members, end)
	h.mu.Lock()
	c.committing = false
	if err != nil {
		return err
	}
	current, err := h.refresh(ctx, name)
	if err != nil {
		return err
	}
	if current != r || r.next != c || !r.canCommit(c) {
		return store.ErrAdmissionChanged
	}
	now := time.Now()
	if !now.Before(end) {
		return store.ErrAdmissionChanged
	}
	r.commit(c, now)
	return nil
}

func (r *room) commit(c *candidate, now time.Time) {
	entries := ids(c.members)
	if c.joining != "" {
		joined := *find(r.waiting, c.joining)
		joined.Admitted, joined.ReservationOrder = true, 0
		// Preserve aliases allocated since selection. Do not mutate any
		// roster already queued for an earlier switch.
		r.members = slices.Insert(slices.Clone(r.members), slices.Index(entries, joined.Entry), joined)
		r.waiting = slices.DeleteFunc(r.waiting, func(p store.Place) bool { return p.Entry == joined.Entry })
		delete(r.requests, joined.Entry)
		r.revision++
		r.resetReports()
		r.signal(r.waiting)
		if c.kind == "add" {
			r.rotation = rotationSeries{reason: "members_changed"}
		}
	}
	a := &active{id: c.id, base: c.base, joining: c.joining, hash: c.hash, entries: entries, start: c.start, switched: now,
		rotate: c.kind == "rotate", accepts: c.accepts}
	var grantUntil time.Time
	if a.rotate && a.scheduledAfter(r.active) {
		grantUntil = now.Add(a.permitTTL(now))
	}
	if a.base != "" {
		a.grace = now.Add(time.Second)
		if end := r.active.start.Add(hardStop); end.Before(a.grace) {
			a.grace = end
		}
	}
	r.rotation.switched(r.active, a)
	r.paired = make(map[string]bool, len(a.entries))
	for _, entry := range a.entries {
		r.paired[entry] = true
	}
	r.dropCandidate()
	r.active = a
	// A coalesced view is always delivered after the newest queued decision.
	// It can describe later waiting activity without changing that decision.
	members := r.memberView(true)
	for i, entry := range a.entries {
		s := r.streams[entry]
		ev := Event{Kind: "switch", Session: r.session, Revision: r.revision, Round: a.id,
			CandidateKind: c.kind, Target: a.entries, Members: members, Hash: a.hash}
		if entry != a.joining {
			ev.Base = a.base
		}
		if a.rotate {
			ev.RotateInit = c.rotateInit(i, grantUntil)
		}
		s.send(ev)
		s.changed = false
		s.markChanged()
	}
}

// ReserveAttachment keeps cutover serialized with the metadata transaction.
// SQLite rechecks the complete roster. File and network IO stay outside.
func (h *Hub) ReserveAttachment(ctx context.Context, m store.Member, name, entry, round, id string, size int64, digest string, online func(string) bool) (store.Attachment, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	r, err := h.access(ctx, m, name, entry)
	if err != nil {
		return store.Attachment{}, err
	}
	a := r.content(entry, round, time.Now())
	if a == nil {
		return store.Attachment{}, store.ErrDenied
	}
	available := make(map[string]store.AttachmentRecipient)
	for _, p := range r.members {
		if p.Entry != entry {
			peer := p.AdmissionIdentity()
			available[peer] = store.AttachmentRecipient{Device: p.Device, Online: online(peer)}
		}
	}
	return h.db.CreateAttachment(
		ctx, m, name, entry, id, size, digest, available, a.start.Add(hardStop),
	)
}

func pairKey(a, b *store.Place) [2]string {
	if bytes.Compare(a.Device, b.Device) > 0 {
		a, b = b, a
	}
	return [2]string{a.Entry, b.Entry}
}

func (r *room) pair(q Request) error {
	if len(q.Session) != 32 || !q.validFields("pair") {
		return store.ErrInvalid
	}
	if r.next == nil {
		return store.ErrDenied
	}
	from, to := find(r.next.members, q.Entry), find(r.next.members, q.Peer)
	if from == nil || to == nil {
		return store.ErrDenied
	}
	if !store.ValidEntryID(q.Round) {
		return store.ErrInvalid
	}
	if !bytes.Equal(q.Session, r.next.session) || q.Round != r.next.id {
		return store.ErrConflict
	}
	if bytes.Equal(from.Device, to.Device) {
		return store.ErrDenied
	}
	k := pairKey(from, to)
	if r.paired[k[0]] && r.paired[k[1]] {
		return store.ErrConflict
	}
	c := r.next
	sent := c.flights[k]
	if q.Flight < 1 || q.Flight > 3 || (q.Flight == 2) != (q.Entry == k[1]) {
		return store.ErrInvalid
	}
	if q.Flight <= len(sent) {
		if bytes.Equal(sent[q.Flight-1], q.Data) {
			return nil
		}
		return store.ErrConflict
	}
	if q.Flight != len(sent)+1 || !flightLength(q.Flight, q.Data) {
		return store.ErrInvalid
	}
	dest := r.streams[q.Peer]
	if err := r.writable(dest); err != nil {
		return err
	}
	dest.send(Event{Kind: "pair", Session: c.session, Round: c.id, From: q.Entry, Flight: q.Flight, Data: q.Data})
	c.flights[k] = append(sent, q.Data)
	if q.Flight == 3 {
		c.progress = time.Now()
		if r.pairsReady(c) {
			// A third party may already have tried to offer and received
			// a conflict. It will never see the final pair packet itself.
			r.buildProgress(c, pairedStage, c.progress)
			r.signal(c.members)
		}
	}
	return nil
}
