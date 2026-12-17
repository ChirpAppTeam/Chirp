package httpapi

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"slices"
	"sync"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

const maxExchanges = 64

var errSASPeerBusy = errors.New("peer is verifying a device")

type FriendInvitation struct {
	ID          []byte          `cbor:"id"`
	Account     []byte          `cbor:"account"`
	Device      []byte          `cbor:"device"`
	Fingerprint []byte          `cbor:"fingerprint"`
	RoomContext *SASRoomContext `cbor:"room_context"`
}

// The direction is always opener -> recipient, including on join.
type SASRoomContext struct {
	Room      string `cbor:"room"`
	Session   []byte `cbor:"session"`
	FromEntry string `cbor:"from_entry"`
	ToEntry   string `cbor:"to_entry"`
	FromHash  []byte `cbor:"from_hash"`
	ToHash    []byte `cbor:"to_hash"`
}

func (c *SASRoomContext) Valid() bool {
	return c != nil && store.ValidRoomID(c.Room) && len(c.Session) == 32 &&
		store.ValidEntryID(c.FromEntry) && store.ValidEntryID(c.ToEntry) && c.FromEntry != c.ToEntry &&
		len(c.FromHash) == 48 && len(c.ToHash) == 48
}

func (c *SASRoomContext) Equal(other *SASRoomContext) bool {
	if c == nil || other == nil {
		return c == other
	}
	return c.Room == other.Room && bytes.Equal(c.Session, other.Session) &&
		c.FromEntry == other.FromEntry && c.ToEntry == other.ToEntry &&
		bytes.Equal(c.FromHash, other.FromHash) && bytes.Equal(c.ToHash, other.ToHash)
}

type sasMessage struct {
	Kind string `cbor:"kind"`
	Wire []byte `cbor:"wire,omitempty"`
}
type sasExchange struct {
	id           [32]byte
	owner, guest string // login IDs bind both ends to their original TLS tunnels
	sender       FriendInvitation
	pair         *group.FormalPair
	guestAccount string
	initial      []byte // candidate tuple for pairing, certified initiator bundle for friends
	expires      time.Time
	step         int
	tags         [2]bool
	claimed      bool
	inbox        [2][]sasMessage
	reading      [2]bool
	watching     [2]bool
	changed      chan struct{}
}
type sasRelay struct {
	mu               sync.Mutex
	active           map[[32]byte]*sasExchange
	incomingWatchers map[string]map[chan struct{}]struct{}
}

// Subscribe before reading the first snapshot. One pending wake is enough
// because each lobby event replaces the recipient's entire invitation list.
func (r *sasRelay) watchIncoming(account string) (<-chan struct{}, func()) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.incomingWatchers == nil {
		r.incomingWatchers = make(map[string]map[chan struct{}]struct{})
	}
	if r.incomingWatchers[account] == nil {
		r.incomingWatchers[account] = make(map[chan struct{}]struct{})
	}
	ch := make(chan struct{}, 1)
	r.incomingWatchers[account][ch] = struct{}{}
	return ch, func() {
		r.mu.Lock()
		defer r.mu.Unlock()
		delete(r.incomingWatchers[account], ch)
		if len(r.incomingWatchers[account]) == 0 {
			delete(r.incomingWatchers, account)
		}
	}
}

func (r *sasRelay) incomingChanged(account string) {
	for ch := range r.incomingWatchers[account] {
		select {
		case ch <- struct{}{}:
		default:
		}
	}
}

func (x *sasExchange) wake() { close(x.changed); x.changed = make(chan struct{}) }
func (r *sasRelay) drop(x *sasExchange) {
	delete(r.active, x.id)
	if x.guest == "" && x.pair != nil {
		r.incomingChanged(x.pair.To.Account)
	}
	clear(x.initial)
	for _, q := range x.inbox {
		for _, m := range q {
			clear(m.Wire)
		}
	}
	x.wake()
}
func (r *sasRelay) prune(now time.Time, login string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.pruneLocked(now, login)
}
func (r *sasRelay) pruneLocked(now time.Time, login string) {
	for _, x := range r.active {
		if !x.live(now) || login != "" && (x.owner == login || x.guest == login || x.pair != nil && x.pair.To.Login == login) {
			r.drop(x)
		}
	}
}

func (x *sasExchange) live(now time.Time) bool {
	if x == nil || !now.Before(x.expires) {
		return false
	}
	if x.pair != nil {
		select {
		case <-x.pair.FromDone:
			return false
		case <-x.pair.ToDone:
			return false
		default:
		}
	}
	return true
}
func (r *sasRelay) engaged(login string) bool {
	for _, x := range r.active {
		if x.owner == login || x.guest == login {
			return true
		}
	}
	return false
}

// A nil pair is reserved for a new device presenting its own candidate.
func (r *sasRelay) open(login string, initial []byte, sender FriendInvitation, pair *group.FormalPair) ([]byte, error) {
	c := sender.RoomContext
	if pair == nil {
		if c != nil || sender.Account != nil || sender.Device != nil || sender.Fingerprint != nil {
			return nil, store.ErrInvalid
		}
	} else {
		if !c.Valid() || !pair.From.Admitted || !pair.To.Admitted || pair.From.Login != login ||
			pair.From.Entry != c.FromEntry || pair.To.Entry != c.ToEntry ||
			pair.From.Account != hex.EncodeToString(sender.Account) || !bytes.Equal(pair.From.Device, sender.Device) ||
			!bytes.Equal(pair.From.Fingerprint, sender.Fingerprint) || !bytes.Equal(c.FromHash, sender.Fingerprint) ||
			!bytes.Equal(c.ToHash, pair.To.Fingerprint) {
			return nil, store.ErrDenied
		}
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	r.pruneLocked(time.Now(), "")
	if r.engaged(login) {
		return nil, group.ErrBusy
	}
	if pair != nil {
		target := pair.To.Account
		for _, x := range r.active {
			if x.pair != nil && x.pair.To.Account == target && x.pair.From.Account == pair.From.Account {
				return nil, group.ErrBusy
			}
			// An unanswered invitation does not occupy its recipient. Once
			// they join, either participant can be the target of a new invite.
			if x.pair != nil && x.pair.From.Account == target || x.guestAccount == target {
				return nil, errSASPeerBusy
			}
		}
	}
	// Even when the last slot was just taken by the crossed invitation,
	// its recipient can still accept it without opening another exchange.
	if len(r.active) >= maxExchanges {
		return nil, group.ErrBusy
	}
	ttl := 10 * time.Minute
	if pair == nil {
		ttl = store.PairingLifetime
	}
	x := &sasExchange{
		owner: login, sender: sender, initial: bytes.Clone(initial),
		expires: time.Now().Add(ttl), changed: make(chan struct{}), pair: pair,
	}
	rand.Read(x.id[:])
	if r.active == nil {
		r.active = make(map[[32]byte]*sasExchange)
	}
	r.active[x.id] = x
	if pair != nil {
		x.sender.ID = x.id[:]
		r.incomingChanged(pair.To.Account)
	}
	return x.id[:], nil
}
func (r *sasRelay) incoming(member store.Member) []FriendInvitation {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := []FriendInvitation{}
	for _, x := range r.active {
		if x.accepts(member, nil) && x.live(time.Now()) {
			out = append(out, x.sender)
		}
	}
	slices.SortFunc(out, func(a, b FriendInvitation) int { return bytes.Compare(a.Account, b.Account) })
	return out
}

// A recipient may decline only an unanswered friend invitation. If a join
// won the race, a late decline must not cancel the ongoing exchange.
func (r *sasRelay) decline(id [32]byte, member store.Member) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.pruneLocked(time.Now(), "")
	x := r.active[id]
	if !x.accepts(member, nil) {
		return store.ErrDenied
	}
	r.drop(x)
	return nil
}

func (x *sasExchange) accepts(member store.Member, hash []byte) bool {
	if x == nil || x.guest != "" || member.ID == "" {
		return false
	}
	if x.pair == nil {
		return len(hash) == 48 && bytes.Equal(identity.Hash(x.initial), hash)
	}
	to := x.pair.To
	return hash == nil && to.Account == member.ID && to.Login == member.LoginID && bytes.Equal(to.Device, member.Device)
}

func (r *sasRelay) join(
	id [32]byte,
	login string, member store.Member,
	hash, bundle []byte, room *SASRoomContext,
) ([]byte, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.pruneLocked(time.Now(), "")
	x := r.active[id]
	if !x.accepts(member, hash) || !x.sender.RoomContext.Equal(room) || r.engaged(login) ||
		x.pair != nil && login != x.pair.To.Login {
		return nil, store.ErrDenied
	}
	x.guest = login
	x.guestAccount = member.ID
	if x.pair != nil {
		r.incomingChanged(x.pair.To.Account)
	}
	x.inbox[0] = append(x.inbox[0], sasMessage{"peer", bytes.Clone(bundle)})
	x.wake()
	return bytes.Clone(x.initial), nil
}
func (r *sasRelay) endpoint(id [32]byte, login string) (*sasExchange, int, error) {
	x := r.active[id]
	if !x.live(time.Now()) || login == "" {
		return nil, 0, store.ErrDenied
	}
	if x.owner == login {
		return x, 0, nil
	}
	if x.guest == login {
		return x, 1, nil
	}
	return nil, 0, store.ErrDenied
}

// Validate the exact shapes on the frozen SAS wire. No optional signatures,
// general-purpose opaque messages or unbounded per-peer queues.
func (r *sasRelay) send(id [32]byte, login string, m sasMessage) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	x, side, err := r.endpoint(id, login)
	if err != nil {
		return err
	}
	if x.guest == "" || len(m.Wire) > 4096 || len(x.inbox[1-side]) >= 4 {
		return store.ErrConflict
	}
	switch m.Kind {
	case "flight":
		sizes := [][]int{{32, 48, 48, 48, 1568, 48}, {32, 32, 48}, {32, 1568, 32, 1568}, {32, 1568, 1568}}
		var fields [][]byte
		if x.step >= len(sizes) || x.step%2 != side || httprequest.Decode(m.Wire, &fields) != nil || len(fields) != len(sizes[x.step]) {
			return store.ErrInvalid
		}
		for i, n := range sizes[x.step] {
			if len(fields[i]) != n {
				return store.ErrInvalid
			}
		}
		x.step++
	case "tag":
		if x.step != 4 || x.tags[side] || len(m.Wire) != 48 {
			return store.ErrInvalid
		}
		x.tags[side] = true
	case "claim":
		if x.pair != nil || side != 1 || !x.tags[0] || !x.tags[1] || x.claimed || len(m.Wire) != 32 {
			return store.ErrDenied
		}
		x.claimed = true
	default:
		return store.ErrInvalid
	}
	x.inbox[1-side] = append(x.inbox[1-side], sasMessage{m.Kind, bytes.Clone(m.Wire)})
	x.wake()
	return nil
}
func (r *sasRelay) next(ctx context.Context, id [32]byte, login string, watch bool) (sasMessage, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	x, side, err := r.endpoint(id, login)
	if err != nil {
		return sasMessage{}, err
	}
	// While comparing codes, observe cancellation without taking an early
	// confirmation tag. A normal read can start before the watch is cancelled.
	busy := &x.reading[side]
	if watch {
		busy = &x.watching[side]
	}
	if *busy {
		return sasMessage{}, store.ErrDenied
	}
	*busy = true
	defer func() { *busy = false }()
	timer := time.NewTimer(min(20*time.Second, time.Until(x.expires)))
	defer timer.Stop()
	var left, right <-chan struct{}
	if x.pair != nil {
		left, right = x.pair.FromDone, x.pair.ToDone
	}
	for {
		if err := ctx.Err(); err != nil {
			return sasMessage{}, err
		}
		if _, _, err := r.endpoint(id, login); err != nil {
			return sasMessage{}, err
		}
		q := x.inbox[side]
		if !watch && len(q) > 0 {
			m := q[0]
			q[0] = sasMessage{}
			x.inbox[side] = q[1:]
			if (x.claimed || x.pair != nil && x.tags[0] && x.tags[1]) && len(x.inbox[0])+len(x.inbox[1]) == 0 {
				r.drop(x)
			}
			return m, nil
		}
		wake := x.changed
		r.mu.Unlock()
		select {
		case <-ctx.Done():
			r.mu.Lock()
			return sasMessage{}, ctx.Err()
		case <-timer.C:
			r.mu.Lock()
			if !time.Now().Before(x.expires) {
				return sasMessage{}, store.ErrDenied
			}
			return sasMessage{Kind: "wait"}, nil
		case <-wake:
			r.mu.Lock()
		case <-left:
			r.mu.Lock()
		case <-right:
			r.mu.Lock()
		}
	}
}

// Never hold the relay lock while reading the room or the database. The
// endpoint check under the lock also rejects a concurrent cancel or leave.
func (s *Server) recheckSAS(ctx context.Context, id [32]byte, login string) error {
	r := &s.sas
	r.mu.Lock()
	x := r.active[id]
	r.mu.Unlock()
	if x == nil || x.pair == nil {
		return nil
	}
	if login != x.owner && login != x.pair.To.Login {
		return store.ErrDenied
	}
	c := x.sender.RoomContext
	pair, err := s.groups.SASPair(ctx, c.Room, c.Session, c.FromEntry, c.ToEntry)
	if err == nil && pair.FromDone == x.pair.FromDone && pair.ToDone == x.pair.ToDone &&
		pair.From.SameIdentity(x.pair.From) && pair.To.SameIdentity(x.pair.To) {
		return nil
	}
	if err != nil && !errors.Is(err, store.ErrDenied) {
		return err
	}
	r.mu.Lock()
	if r.active[id] == x {
		r.drop(x)
	}
	r.mu.Unlock()
	return store.ErrDenied
}

func (t *Tunnel) sasAction(ctx context.Context, login, path string, session context.Context, wire []byte) (any, error) {
	r := &t.server.sas
	var member store.Member
	if session != nil {
		if session.Err() != nil {
			return nil, store.ErrDenied
		}
		var err error
		member, err = t.server.store.Current(ctx, login)
		if err != nil {
			return nil, err
		}
	}
	bundle := func() ([]byte, identity.DeviceStatus, error) {
		if member.ID == "" {
			return nil, identity.DeviceStatus{}, store.ErrDenied
		}
		d, err := t.server.store.Status(ctx, login, member.ID, member.Device)
		if err != nil {
			return nil, d, err
		}
		if d.AccountBanned || d.DeviceRevoked || len(d.Chain) == 0 {
			return nil, d, store.ErrDenied
		}
		wire, err := httprequest.Encode([]any{d.Account[:], d.Root, d.Chain})
		return wire, d, err
	}
	// Serialize admission to a relay with login replacement and socket teardown.
	if path != "/sas/next" {
		t.mu.Lock()
		defer t.mu.Unlock()
		if t.closed || t.login != login || ctx.Err() != nil || session != nil && session.Err() != nil {
			return nil, store.ErrDenied
		}
	}
	switch path {
	case "/sas/open":
		if member.ID == "" {
			var a struct {
				Candidate []byte `cbor:"candidate"`
			}
			if httprequest.Decode(wire, &a) != nil || t.server.keys.Instance.Site.VerifyPairCandidate(a.Candidate) != nil {
				return nil, store.ErrInvalid
			}
			return r.open(login, a.Candidate, FriendInvitation{}, nil)
		}
		var a struct {
			Target       []byte         `cbor:"target"`
			TargetDevice []byte         `cbor:"target_device"`
			RoomContext  SASRoomContext `cbor:"room_context"`
		}
		c := &a.RoomContext
		if httprequest.Decode(wire, &a) != nil || !c.Valid() || len(a.Target) != 32 || len(a.TargetDevice) != 32 ||
			hex.EncodeToString(a.Target) == member.ID {
			return nil, store.ErrInvalid
		}
		pair, err := t.server.groups.SASPair(ctx, c.Room, c.Session, c.FromEntry, c.ToEntry)
		if err != nil {
			return nil, err
		}
		if pair.To.Account != hex.EncodeToString(a.Target) || !bytes.Equal(pair.To.Device, a.TargetDevice) {
			return nil, store.ErrDenied
		}
		initial, d, err := bundle()
		if err != nil {
			return nil, err
		}
		sender := FriendInvitation{Account: d.Account[:], Device: d.Device[:], Fingerprint: identity.Hash(d.Chain[len(d.Chain)-1]), RoomContext: c}
		return r.open(login, initial, sender, pair)
	case "/sas/decline":
		var a struct {
			ID []byte `cbor:"id"`
		}
		if httprequest.Decode(wire, &a) != nil || len(a.ID) != 32 {
			return nil, store.ErrInvalid
		}
		return nil, r.decline([32]byte(a.ID), member)
	case "/sas/join":
		var a struct {
			ID          []byte          `cbor:"id"`
			Hash        []byte          `cbor:"hash,omitempty"`
			RoomContext *SASRoomContext `cbor:"room_context,omitempty"`
		}
		if httprequest.Decode(wire, &a) != nil || len(a.ID) != 32 ||
			(a.RoomContext == nil && a.Hash == nil) || (a.RoomContext != nil && (!a.RoomContext.Valid() || a.Hash != nil)) {
			return nil, store.ErrInvalid
		}
		b, _, err := bundle()
		if err != nil {
			return nil, err
		}
		if err = t.server.recheckSAS(ctx, [32]byte(a.ID), login); err != nil {
			return nil, err
		}
		return r.join([32]byte(a.ID), login, member, a.Hash, b, a.RoomContext)
	case "/sas/send":
		var a struct {
			ID   []byte `cbor:"id"`
			Kind string `cbor:"kind"`
			Wire []byte `cbor:"wire"`
		}
		if httprequest.Decode(wire, &a) != nil || len(a.ID) != 32 {
			return nil, store.ErrInvalid
		}
		if err := t.server.recheckSAS(ctx, [32]byte(a.ID), login); err != nil {
			return nil, err
		}
		return nil, r.send([32]byte(a.ID), login, sasMessage{a.Kind, a.Wire})
	case "/sas/next", "/sas/cancel":
		var a struct {
			ID    []byte `cbor:"id"`
			Watch bool   `cbor:"watch,omitempty"`
		}
		if httprequest.Decode(wire, &a) != nil || len(a.ID) != 32 || (path == "/sas/cancel" && a.Watch) {
			return nil, store.ErrInvalid
		}
		id := [32]byte(a.ID)
		if path == "/sas/next" {
			if err := t.server.recheckSAS(ctx, id, login); err != nil {
				return nil, err
			}
			return r.next(ctx, id, login, a.Watch)
		}
		r.mu.Lock()
		defer r.mu.Unlock()
		x, _, err := r.endpoint(id, login)
		if err == nil {
			r.drop(x)
		}
		return nil, err
	}
	return nil, store.ErrNotFound
}
