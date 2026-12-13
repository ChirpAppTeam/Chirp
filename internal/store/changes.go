package store

import (
	"context"
	"database/sql"
	"sync"
	"time"
)

// RecheckInterval also covers writes by a different process and missed media events.
const RecheckInterval = 10 * time.Second

// Changes carries invalidations only. Subscribers take a watch before reading
// authority, so a commit racing their read leaves a pending notification.
type Changes struct {
	mu         sync.Mutex
	state      chan struct{}
	admissions chan struct{}
	watchers   map[string]map[chan struct{}]struct{}
}

func (s *Store) Changes() *Changes { return &s.changes }

func watchGeneration(ch *chan struct{}) <-chan struct{} {
	if *ch == nil {
		*ch = make(chan struct{})
	}
	return *ch
}

func invalidate(ch *chan struct{}) {
	if *ch != nil {
		close(*ch)
		*ch = nil
	}
}

func (c *Changes) State() <-chan struct{} {
	c.mu.Lock()
	defer c.mu.Unlock()
	return watchGeneration(&c.state)
}

func (c *Changes) Admissions() <-chan struct{} {
	c.mu.Lock()
	defer c.mu.Unlock()
	return watchGeneration(&c.admissions)
}

// StateChanged also accepts presence hints from the signaling and media layers.
func (c *Changes) StateChanged() {
	c.mu.Lock()
	defer c.mu.Unlock()
	invalidate(&c.state)
}

// WatchAccess wakes streams for this member across room switches, and streams
// for this room when it ends. Only live subscriptions occupy the index.
func (c *Changes) WatchAccess(memberID, roomID string) (<-chan struct{}, func()) {
	keys := []string{"member/" + memberID}
	if roomID != "" {
		keys = append(keys, "room/"+roomID)
	}
	ch := make(chan struct{}, 1)
	c.mu.Lock()
	if c.watchers == nil {
		c.watchers = make(map[string]map[chan struct{}]struct{})
	}
	for _, key := range keys {
		if c.watchers[key] == nil {
			c.watchers[key] = make(map[chan struct{}]struct{})
		}
		c.watchers[key][ch] = struct{}{}
	}
	c.mu.Unlock()
	return ch, func() {
		c.mu.Lock()
		defer c.mu.Unlock()
		for _, key := range keys {
			delete(c.watchers[key], ch)
			if len(c.watchers[key]) == 0 {
				delete(c.watchers, key)
			}
		}
	}
}

func (c *Changes) accessChanged(key string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	invalidate(&c.state)
	invalidate(&c.admissions)
	c.wakeLocked(key)
}

func (c *Changes) connectionsReset() {
	c.mu.Lock()
	defer c.mu.Unlock()
	invalidate(&c.state)
	invalidate(&c.admissions)
	for key := range c.watchers {
		c.wakeLocked(key)
	}
}

func (c *Changes) wakeLocked(key string) {
	for ch := range c.watchers[key] {
		select {
		case ch <- struct{}{}:
		default:
		}
	}
}

// An empty scope means only the public directory needs refreshing.
func (s *Store) commitChange(tx *sql.Tx, scope string) error {
	if err := tx.Commit(); err != nil {
		return err
	}
	if scope == "" {
		s.changes.StateChanged()
	} else {
		s.changes.accessChanged(scope)
	}
	return nil
}

func (s *Store) notifyAccessRows(result sql.Result, err error, scope string) error {
	if err != nil {
		return err
	}
	count, err := result.RowsAffected()
	if err == nil && count > 0 {
		s.changes.accessChanged(scope)
	}
	return err
}

// WatchSession binds a stream to the original login and optionally one exact
// room admission. Subscribe before checking so a racing commit stays visible.
// Notifications handle local writes immediately. The timer covers expiry
// and changes made through a different database handle.
func (s *Store) WatchSession(parent context.Context, m Member, room, entry string) (context.Context, context.CancelFunc, error) {
	return s.watchSession(parent, m, room, entry, false)
}

// A reservation may participate in candidate key exchange, but cannot consume media.
func (s *Store) WatchCandidate(parent context.Context, m Member, room, entry string) (context.Context, context.CancelFunc, error) {
	return s.watchSession(parent, m, room, entry, true)
}
func (s *Store) watchSession(parent context.Context, m Member, room, entry string, candidate bool) (context.Context, context.CancelFunc, error) {
	if (room == "") != (entry == "") {
		return nil, nil, ErrAdmissionChanged
	}
	changed, unwatch := s.changes.WatchAccess(m.ID, room)
	ctx, cancel := context.WithCancel(parent)
	check := func() (time.Duration, error) {
		if candidate {
			var until int64
			err := s.db.QueryRowContext(ctx, "SELECT expires_at FROM ("+places+") WHERE member_id=? AND login_id=? AND entry_id=?", room, room, m.ID, m.LoginID, entry).Scan(&until)
			if err == sql.ErrNoRows {
				err = ErrAdmissionChanged
			}
			return min(RecheckInterval, time.Until(time.Unix(until, 0))), err
		}
		if room != "" {
			until, err := s.StreamAdmission(ctx, m, room, entry)
			return min(RecheckInterval, time.Until(until)), err
		}
		owner, err := s.Current(ctx, m.LoginID)
		if err == nil && owner.ID != m.ID {
			err = ErrDenied
		}
		return RecheckInterval, err
	}
	delay, err := check()
	if err != nil {
		unwatch()
		cancel()
		return nil, nil, err
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer unwatch()
		defer cancel()
		timer := time.NewTimer(delay)
		defer timer.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-changed:
			case <-timer.C:
			}
			next, err := check()
			if err != nil {
				return
			}
			timer.Reset(next)
		}
	}()
	return ctx, func() { cancel(); <-done }, nil
}
