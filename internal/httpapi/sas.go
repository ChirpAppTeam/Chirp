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
	ID          []byte `cbor:"id"`
	Account     []byte `cbor:"account"`
	Device      []byte `cbor:"device"`
	Fingerprint []byte `cbor:"fingerprint"`
}

type sasMessage struct {
	Kind string `cbor:"kind"`
	Wire []byte `cbor:"wire,omitempty"`
}
type sasExchange struct {
	id                   [32]byte
	owner, guest         string // login IDs bind both ends to their original TLS tunnels
	sender               FriendInvitation
	target, guestAccount string
	targetDevice         []byte // optional for directory invitations, fixed for QR and room verification
	initial              []byte // candidate tuple for pairing, certified initiator bundle for friends
	expires              time.Time
	step                 int
	tags                 [2]bool
	claimed              bool
	inbox                [2][]sasMessage
	reading              [2]bool
	watching             [2]bool
	changed              chan struct{}
	start                group.VerificationStart
	ended                chan group.VerificationEnd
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
	if x.ended != nil {
		delivered := x.tags[0] && x.tags[1] && len(x.inbox[0])+len(x.inbox[1]) == 0
		x.ended <- group.VerificationEnd{At: time.Now(), Delivered: delivered}
	}
	if x.guest == "" {
		r.incomingChanged(x.target)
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
		if !now.Before(x.expires) || login != "" && (x.owner == login || x.guest == login) {
			r.drop(x)
		}
	}
}
func (r *sasRelay) engaged(login string) bool {
	for _, x := range r.active {
		if x.owner == login || x.guest == login {
			return true
		}
	}
	return false
}
func (r *sasRelay) open(
	login string, sender FriendInvitation, target string, targetDevice []byte,
	initial []byte,
	start group.VerificationStart,
) ([]byte, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.pruneLocked(time.Now(), "")
	if r.engaged(login) {
		return nil, group.ErrBusy
	}
	if target != "" {
		for _, x := range r.active {
			if x.target == target && bytes.Equal(x.sender.Account, sender.Account) {
				return nil, group.ErrBusy
			}
			// An unanswered invitation does not occupy its recipient. Once
			// they join, either participant can be the target of a new invite.
			if hex.EncodeToString(x.sender.Account) == target || x.guestAccount == target {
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
	if target == "" {
		ttl = store.PairingLifetime
	}
	x := &sasExchange{
		owner: login, sender: sender, target: target, targetDevice: bytes.Clone(targetDevice), initial: bytes.Clone(initial),
		expires: time.Now().Add(ttl), changed: make(chan struct{}), start: start,
	}
	rand.Read(x.id[:])
	x.sender.ID = x.id[:]
	if r.active == nil {
		r.active = make(map[[32]byte]*sasExchange)
	}
	r.active[x.id] = x
	r.incomingChanged(target)
	return x.id[:], nil
}
func (r *sasRelay) incoming(member store.Member) []FriendInvitation {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := []FriendInvitation{}
	for _, x := range r.active {
		if x.accepts(member, nil) && time.Now().Before(x.expires) {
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
	if x.target == "" {
		return len(hash) == 48 && bytes.Equal(identity.Hash(x.initial), hash)
	}
	return x.target == member.ID && hash == nil && (x.targetDevice == nil || bytes.Equal(x.targetDevice, member.Device))
}

func (r *sasRelay) join(
	ctx context.Context,
	id [32]byte,
	login string, member store.Member,
	hash, bundle []byte,
) ([]byte, error) {
	r.mu.Lock()
	r.pruneLocked(time.Now(), "")
	x := r.active[id]
	if !x.accepts(member, hash) || r.engaged(login) {
		r.mu.Unlock()
		return nil, store.ErrDenied
	}
	x.guest = login
	x.guestAccount = member.ID
	r.incomingChanged(x.target)
	x.inbox[0] = append(x.inbox[0], sasMessage{"peer", bytes.Clone(bundle)})
	x.wake()
	initial, start := bytes.Clone(x.initial), x.start
	if start != nil {
		x.start = nil
		x.ended = make(chan group.VerificationEnd, 1)
	}
	r.mu.Unlock()
	// Room eligibility can require a SQL read. Never hold the relay lock there.
	if start != nil {
		start(ctx, login, x.expires, x.ended)
	}
	return initial, nil
}
func (r *sasRelay) endpoint(id [32]byte, login string) (*sasExchange, int, error) {
	x := r.active[id]
	if x == nil || login == "" || !time.Now().Before(x.expires) {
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
		if x.target != "" || side != 1 || !x.tags[0] || !x.tags[1] || x.claimed || len(m.Wire) != 32 {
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
			if (x.claimed || x.target != "" && x.tags[0] && x.tags[1]) && len(x.inbox[0])+len(x.inbox[1]) == 0 {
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
		}
	}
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
		var a struct {
			Target       []byte `cbor:"target,omitempty"`
			TargetDevice []byte `cbor:"target_device,omitempty"`
			Candidate    []byte `cbor:"candidate,omitempty"`
		}
		if httprequest.Decode(wire, &a) != nil {
			return nil, store.ErrInvalid
		}
		if member.ID == "" {
			if a.Target != nil || a.TargetDevice != nil || t.server.keys.Instance.Site.VerifyPairCandidate(a.Candidate) != nil {
				return nil, store.ErrInvalid
			}
			return r.open(login, FriendInvitation{}, "", nil, a.Candidate, nil)
		}
		target := hex.EncodeToString(a.Target)
		if a.Candidate != nil || len(a.Target) != 32 || target == member.ID || (a.TargetDevice != nil && len(a.TargetDevice) != 32) {
			return nil, store.ErrInvalid
		}
		initial, d, err := bundle()
		if err != nil {
			return nil, err
		}
		sender := FriendInvitation{Account: d.Account[:], Device: d.Device[:], Fingerprint: identity.Hash(d.Chain[len(d.Chain)-1])}
		return r.open(login, sender, target, a.TargetDevice, initial, t.server.groups.VerificationFor(login, target))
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
			ID   []byte `cbor:"id"`
			Hash []byte `cbor:"hash,omitempty"`
		}
		if httprequest.Decode(wire, &a) != nil || len(a.ID) != 32 {
			return nil, store.ErrInvalid
		}
		b, _, err := bundle()
		if err != nil {
			return nil, err
		}
		return r.join(ctx, [32]byte(a.ID), login, member, a.Hash, b)
	case "/sas/send":
		var a struct {
			ID   []byte `cbor:"id"`
			Kind string `cbor:"kind"`
			Wire []byte `cbor:"wire"`
		}
		if httprequest.Decode(wire, &a) != nil || len(a.ID) != 32 {
			return nil, store.ErrInvalid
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
