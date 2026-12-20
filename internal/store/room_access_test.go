package store

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"
)

func roomMembers(t *testing.T, s *Store, n int) []Member {
	t.Helper()
	admin := registered(t, s)
	m, err := s.Current(t.Context(), "original")
	requireOK(t, err)
	people := []Member{m}
	for i := 1; i < n; i++ {
		name := fmt.Sprintf("peer%d", i)
		people = append(people, registerPeer(t, s, admin, name, name))
	}
	return people
}

func reservePlace(t *testing.T, s *Store, m Member) string {
	t.Helper()
	entry, err := s.Reserve(t.Context(), m, DefaultRoomID, 0)
	requireOK(t, err)
	return entry
}

func roomPlaces(t *testing.T, s *Store) []Place {
	t.Helper()
	places, err := s.Places(t.Context(), DefaultRoomID)
	requireOK(t, err)
	return places
}

func requireOccupancy(t *testing.T, s *Store, admitted, waiting int) {
	t.Helper()
	rooms, err := s.LobbyRooms(t.Context(), "")
	requireOK(t, err)
	if r := rooms[0]; len(r.Members) != admitted || r.WaitingCount != waiting {
		t.Fatalf("got %d admitted and %d waiting, want %d and %d", len(r.Members), r.WaitingCount, admitted, waiting)
	}
}

func requireChange(t *testing.T, ch <-chan struct{}, want bool) {
	t.Helper()
	select {
	case <-ch:
		if !want {
			t.Fatal("unexpected change notification")
		}
	default:
		if want {
			t.Fatal("missing change notification")
		}
	}
}

func TestLobbyPlacesFollowCapacityAndRelease(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	people := roomMembers(t, s, MaxRoomMembers+1)
	m := people[0]
	const room = DefaultRoomID
	check := func(viewer Member, admitted, waiting int, mine bool) {
		t.Helper()
		rooms, err := s.LobbyRooms(ctx, viewer.LoginID)
		requireOK(t, err)
		r := rooms[0]
		if r.RoomID != room || r.MaxMembers != 10 || r.Members == nil || len(r.Members) != admitted ||
			r.WaitingCount != waiting || r.HasPlace != mine {
			t.Fatalf("got %d admitted, %d waiting, mine=%t", len(r.Members), r.WaitingCount, r.HasPlace)
		}
	}
	reserve := func(p Member) string {
		t.Helper()
		rev, err := s.Preflight(ctx, p, room, "")
		requireOK(t, err)
		entry, err := s.Reserve(ctx, p, room, rev)
		requireOK(t, err)
		return entry
	}
	check(m, 0, 0, false)
	for _, p := range people[:8] {
		reserve(p)
		roster, err := s.Places(ctx, room)
		requireOK(t, err)
		requireOK(t, s.AdmitRound(ctx, room, roster, time.Now().Add(time.Minute)))
	}
	first, last, extra := people[8], people[9], people[10]
	withdraw := reserve(first)
	check(last, 8, 1, false)
	rev, err := s.Preflight(ctx, extra, room, "")
	requireOK(t, err)

	// Two clicks by the same login can race for the last place.
	type result struct {
		entry string
		err   error
	}
	results := make(chan result, 2)
	for range 2 {
		go func() {
			rev, err := s.Preflight(ctx, last, room, "")
			var entry string
			if err == nil {
				entry, err = s.Reserve(ctx, last, room, rev)
			}
			results <- result{entry, err}
		}()
	}
	a, b := <-results, <-results
	requireOK(t, a.err)
	requireOK(t, b.err)
	if a.entry == "" || a.entry != b.entry {
		t.Fatal("duplicate clicks did not reuse the last place")
	}
	check(last, 8, 2, true)
	check(m, 8, 2, true)
	check(extra, 8, 2, false)
	for _, mismatch := range []Member{
		{ID: extra.ID, LoginID: last.LoginID, Device: last.Device},
		{ID: last.ID, LoginID: last.LoginID, Device: extra.Device},
	} {
		if _, err = s.Preflight(ctx, mismatch, room, ""); !errors.Is(err, ErrDenied) {
			t.Fatal("preflight with mismatched login owner or device", err)
		}
		if _, err = s.Reserve(ctx, mismatch, room, rev); !errors.Is(err, ErrDenied) {
			t.Fatal("reuse with mismatched login owner or device", err)
		}
	}
	if _, err = s.Preflight(ctx, extra, room, ""); !errors.Is(err, ErrRoomFull) {
		t.Fatal("full preflight", err)
	}
	if _, err = s.Reserve(ctx, extra, room, rev); !errors.Is(err, ErrRoomFull) {
		t.Fatal("earlier preflight bypassed final capacity check", err)
	}
	if released, err := s.Leave(ctx, first, room, withdraw); err != nil || released != "reservation" {
		t.Fatal("expected reservation", released, err)
	}
	check(first, 8, 1, false)
	reserve(extra)
	check(extra, 8, 2, true)

	// An expired row stops counting even before maintenance deletes it.
	_, err = s.db.Exec("UPDATE room_join_reservations SET expires_at=unixepoch() WHERE entry_id=?", a.entry)
	requireOK(t, err)
	check(last, 8, 1, false)
	changed := s.Changes().State()
	_, err = s.pruneExpired(ctx)
	requireOK(t, err)
	select {
	case <-changed:
	default:
		t.Fatal("expiry did not wake lobby streams")
	}
	if reserve(last) == a.entry {
		t.Fatal("expired entry was reused")
	}
	_, err = s.SetRoomPassword(ctx, m.LoginID, room, "new-room-password")
	requireOK(t, err)
	check(last, 8, 0, false)
	check(m, 8, 0, true)
	_, err = s.db.Exec("UPDATE room_admissions SET expires_at=unixepoch() WHERE member_id=?", m.ID)
	requireOK(t, err)
	check(m, 7, 0, false)
}

// Both writers see the free seat. Exercise each serialization as well as
// the actual race in TestReserveLastPlaceAcrossWriters.
func TestReserveLastPlaceOrder(t *testing.T) {
	for first, name := range []string{"local-first", "other-first"} {
		t.Run(name, func(t *testing.T) {
			ctx := t.Context()
			s := openTestStore(t)
			people := roomMembers(t, s, MaxRoomMembers+1)
			other, err := Open(ctx, s.Path())
			requireOK(t, err)
			defer other.Close()
			const room = DefaultRoomID
			for _, m := range people[:MaxRoomMembers-1] {
				reservePlace(t, s, m)
				requireOK(t, s.AdmitRound(ctx, room, roomPlaces(t, s), time.Now().Add(time.Minute)))
			}
			writers := []*Store{s, other}
			peers := people[MaxRoomMembers-1:]
			var rev [2]int64
			for i, db := range writers {
				rev[i], err = db.Preflight(ctx, peers[i], room, "")
				requireOK(t, err)
			}
			last := 1 - first
			reserve := func(i int) (string, error) {
				return writers[i].Reserve(ctx, peers[i], room, rev[i])
			}
			entry, err := reserve(first)
			requireOK(t, err)
			if _, err = reserve(last); !errors.Is(err, ErrRoomFull) {
				t.Fatal("second writer did not see full room", err)
			}
			requireOccupancy(t, s, MaxRoomMembers-1, 1)
			if result, err := writers[first].Leave(ctx, peers[first], room, entry); err != nil || result != "reservation" {
				t.Fatal("failed to release last seat", result, err)
			}
			replacement, err := reserve(last)
			requireOK(t, err)
			if result, err := writers[first].Leave(ctx, peers[first], room, entry); err != nil || result != "absent" {
				t.Fatal("stale leave affected replacement", result, err)
			}
			target := roomPlaces(t, s)
			if !slices.ContainsFunc(target, func(p Place) bool {
				return p.Entry == replacement && p.Account == peers[last].ID && !p.Admitted
			}) {
				t.Fatal("replacement missing")
			}
			requireOK(t, s.AdmitRound(ctx, room, target, time.Now().Add(time.Minute)))
			requireOccupancy(t, other, MaxRoomMembers, 0)
		})
	}
}

func TestReserveLastPlaceAcrossWriters(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	people := roomMembers(t, s, MaxRoomMembers+1)
	other, err := Open(ctx, s.Path())
	requireOK(t, err)
	defer other.Close()
	const room = DefaultRoomID
	for _, m := range people[:MaxRoomMembers-1] {
		reservePlace(t, s, m)
		requireOK(t, s.AdmitRound(ctx, room, roomPlaces(t, s), time.Now().Add(time.Minute)))
	}
	start := make(chan struct{})
	results := make(chan error, 2)
	for i, db := range []*Store{s, other} {
		m := people[MaxRoomMembers-1+i]
		rev, err := db.Preflight(ctx, m, room, "")
		requireOK(t, err)
		go func() {
			<-start
			_, err := db.Reserve(ctx, m, room, rev)
			results <- err
		}()
	}
	close(start)
	a, b := <-results, <-results
	if !(a == nil && errors.Is(b, ErrRoomFull) || b == nil && errors.Is(a, ErrRoomFull)) {
		t.Fatalf("last place: %v / %v", a, b)
	}
	target := roomPlaces(t, s)
	if len(target) != MaxRoomMembers {
		t.Fatal("incorrect occupancy after concurrent reservations")
	}
	// Even a valid ten-person target must fail if the database is over
	// capacity. Inject the extra row because Reserve cannot create it.
	extra := people[MaxRoomMembers]
	if slices.ContainsFunc(target, func(p Place) bool { return p.Account == extra.ID }) {
		extra = people[MaxRoomMembers-1]
	}
	entry := randomEntry()
	_, err = s.db.ExecContext(ctx, "INSERT INTO room_join_reservations VALUES(?,?,?,?,2,0,unixepoch()+30)", extra.ID, extra.LoginID, room, entry)
	requireOK(t, err)
	if err = s.AdmitRound(ctx, room, target, time.Now().Add(time.Minute)); !errors.Is(err, ErrRoomFull) {
		t.Fatal("over-capacity promotion", err)
	}
	if released, err := other.Leave(ctx, extra, room, entry); err != nil || released != "reservation" {
		t.Fatal("expected reservation", released, err)
	}
	requireOK(t, s.AdmitRound(ctx, room, target, time.Now().Add(time.Minute)))
	requireOccupancy(t, s, MaxRoomMembers, 0)
}

func TestReservationOrderSurvivesRetryAndChangesOnReplacement(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	people := roomMembers(t, s, 2)
	a, b := people[0], people[1]
	const room = DefaultRoomID
	// Force the opposite entry order so this test never depends on random IDs.
	first, second := strings.Repeat("ff", 32), strings.Repeat("00", 32)
	for _, p := range []struct {
		m     Member
		entry string
	}{{a, first}, {b, second}} {
		old := reservePlace(t, s, p.m)
		_, err := s.db.ExecContext(ctx, "UPDATE room_join_reservations SET entry_id=? WHERE entry_id=?", p.entry, old)
		requireOK(t, err)
	}
	before := roomPlaces(t, s)
	if len(before) != 2 || before[0].Entry != second || before[1].Entry != first ||
		before[1].ReservationOrder <= 0 || before[1].ReservationOrder >= before[0].ReservationOrder {
		t.Fatal("reservation order must be independent of group entry order")
	}
	requireOK(t, s.Heartbeat(ctx, a, room, first))
	if reservePlace(t, s, a) != first || roomPlaces(t, s)[1].ReservationOrder != before[1].ReservationOrder {
		t.Fatal("retry or heartbeat changed the original position")
	}
	_, err := s.db.ExecContext(ctx, "UPDATE room_join_reservations SET expires_at=unixepoch() WHERE entry_id=?", first)
	requireOK(t, err)
	replacement := reservePlace(t, s, a)
	after := roomPlaces(t, s)
	if replacement == first || len(after) != 2 {
		t.Fatal("expired row was not replaced")
	}
	for _, p := range after {
		if p.Entry == second && p.ReservationOrder != before[0].ReservationOrder ||
			p.Entry == replacement && p.ReservationOrder <= before[0].ReservationOrder {
			t.Fatal("replacement did not join the back of the queue")
		}
	}
	if err = s.AdmitRound(ctx, room, before[1:], time.Now().Add(time.Minute)); !errors.Is(err, ErrAdmissionChanged) {
		t.Fatal("expired first target", err)
	}
	requireOK(t, s.AdmitRound(ctx, room, before[:1], time.Now().Add(time.Minute)))
	requireOccupancy(t, s, 1, 1)
}

func TestAdmitRoundExactTarget(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	people := roomMembers(t, s, 5)
	const room = DefaultRoomID
	for _, m := range people[:3] {
		reservePlace(t, s, m)
		requireOK(t, s.AdmitRound(ctx, room, roomPlaces(t, s), time.Now().Add(time.Minute)))
	}
	abc := roomPlaces(t, s)
	d, e := people[3], people[4]
	// E arrived first but D is the one selected. E can also leave and
	// reserve again after the four-person target has been frozen.
	ee := reservePlace(t, s, e)
	de := reservePlace(t, s, d)
	all := roomPlaces(t, s)
	abcd := slices.DeleteFunc(slices.Clone(all), func(p Place) bool { return p.Entry == ee })
	reject := func(label string, target []Place) {
		t.Helper()
		changed := s.Changes().Admissions()
		if err := s.AdmitRound(ctx, room, target, time.Now().Add(time.Minute)); !errors.Is(err, ErrAdmissionChanged) {
			t.Fatalf("%s: %v", label, err)
		}
		requireChange(t, changed, false)
	}
	reject("empty", nil)
	reject("two promotions", all)
	reject("missing admission", slices.DeleteFunc(slices.Clone(abcd), func(p Place) bool { return p.Account == people[0].ID }))
	reversed := slices.Clone(abcd)
	slices.Reverse(reversed)
	reject("wrong entry order", reversed)
	for i := range abcd {
		for label, change := range map[string]func(*Place){
			"entry":   func(p *Place) { p.Entry = randomEntry() },
			"account": func(p *Place) { p.Account = e.ID },
			"login":   func(p *Place) { p.Login = e.LoginID },
			"device":  func(p *Place) { p.Device = e.Device },
			"role":    func(p *Place) { p.Admitted = !p.Admitted },
		} {
			bad := slices.Clone(abcd)
			change(&bad[i])
			reject(label, bad)
		}
	}
	if released, err := s.Leave(ctx, e, room, ee); err != nil || released != "reservation" {
		t.Fatal("expected reservation", released, err)
	}
	ee = reservePlace(t, s, e)
	// The newly reserved E is a valid alternative only until D commits.
	abce := slices.DeleteFunc(roomPlaces(t, s), func(p Place) bool { return p.Entry == de })
	dWatch, stopD := s.Changes().WatchAccess(d.ID, room)
	defer stopD()
	eWatch, stopE := s.Changes().WatchAccess(e.ID, room)
	defer stopE()
	state, changed := s.Changes().State(), s.Changes().Admissions()
	requireOK(t, s.AdmitRound(ctx, room, abc, time.Now().Add(time.Minute)))
	requireChange(t, state, false)
	requireChange(t, changed, false)
	requireOK(t, s.AdmitRound(ctx, room, abcd, time.Now().Add(time.Minute)))
	requireChange(t, state, true)
	requireChange(t, changed, true)
	requireChange(t, dWatch, true)
	requireChange(t, eWatch, false)
	requireOccupancy(t, s, 4, 1)
	if _, err := s.StreamAdmission(ctx, d, room, de); err != nil {
		t.Fatal(err)
	}
	if _, err := s.StreamAdmission(ctx, e, room, ee); !errors.Is(err, ErrAdmissionChanged) {
		t.Fatal("unselected reservation obtained admission", err)
	}
	requireOK(t, s.Heartbeat(ctx, e, room, ee))
	reject("duplicate promotion", abcd)
	reject("new formal member missing", abce)
	after := roomPlaces(t, s)
	// Removing an original member invalidates both an addition and a
	// rotation. Survivors can rebuild without promoting E.
	rotation := slices.DeleteFunc(slices.Clone(after), func(p Place) bool { return !p.Admitted })
	b := people[1]
	bi := slices.IndexFunc(abc, func(p Place) bool { return p.Account == b.ID })
	requireOK(t, s.RemoveAdmission(ctx, people[0].LoginID, b, room, abc[bi].Entry))
	reject("removed member in addition", after)
	reject("removed member in rotation", rotation)
	survivors := slices.DeleteFunc(roomPlaces(t, s), func(p Place) bool { return !p.Admitted })
	requireOK(t, s.AdmitRound(ctx, room, survivors, time.Now().Add(time.Minute)))
	requireOccupancy(t, s, 3, 1)
}

func TestAdmitRoundCompetingTargets(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	people := roomMembers(t, s, 5)
	other, err := Open(ctx, s.Path())
	requireOK(t, err)
	defer other.Close()
	const room = DefaultRoomID
	for _, p := range people[:3] {
		reservePlace(t, s, p)
		requireOK(t, s.AdmitRound(ctx, room, roomPlaces(t, s), time.Now().Add(time.Minute)))
	}
	d := reservePlace(t, s, people[3])
	e := reservePlace(t, s, people[4])
	target := func(entry string) []Place {
		return slices.DeleteFunc(roomPlaces(t, s), func(p Place) bool { return !p.Admitted && p.Entry != entry })
	}
	abcd, abce := target(d), target(e)
	start := make(chan struct{})
	done := make(chan error, 1)
	go func() { <-start; done <- other.AdmitRound(ctx, room, abce, time.Now().Add(time.Minute)) }()
	close(start)
	derr, eerr := s.AdmitRound(ctx, room, abcd, time.Now().Add(time.Minute)), <-done
	if !(derr == nil && errors.Is(eerr, ErrAdmissionChanged) || eerr == nil && errors.Is(derr, ErrAdmissionChanged)) {
		t.Fatalf("competing targets: %v / %v", derr, eerr)
	}
	requireOccupancy(t, s, 4, 1)
	for _, p := range roomPlaces(t, s) {
		if (p.Entry == d && p.Admitted != (derr == nil)) || (p.Entry == e && p.Admitted != (eerr == nil)) {
			t.Fatal("admission did not match the winning transaction")
		}
	}
	// The other reservation can still join against the new formal roster.
	requireOK(t, s.AdmitRound(ctx, room, roomPlaces(t, s), time.Now().Add(time.Minute)))
	requireOccupancy(t, s, 5, 0)
}

func TestAdmitRoundRechecksLivePlaces(t *testing.T) {
	for _, reason := range []string{"expired admission", "expired reservation", "logout", "revoked device", "revoked account", "kick", "password", "maintenance"} {
		t.Run(reason, func(t *testing.T) {
			ctx := t.Context()
			s := openTestStore(t)
			people := roomMembers(t, s, 2)
			a, d := people[0], people[1]
			const room = DefaultRoomID
			ae := reservePlace(t, s, a)
			requireOK(t, s.AdmitRound(ctx, room, roomPlaces(t, s), time.Now().Add(time.Minute)))
			solo := roomPlaces(t, s)
			de := reservePlace(t, s, d)
			target := roomPlaces(t, s)
			var err error
			switch reason {
			case "expired admission":
				_, err = s.db.ExecContext(ctx, "UPDATE room_admissions SET expires_at=unixepoch() WHERE entry_id=?", ae)
			case "expired reservation":
				_, err = s.db.ExecContext(ctx, "UPDATE room_join_reservations SET expires_at=unixepoch() WHERE entry_id=?", de)
			case "logout":
				err = s.Logout(ctx, d.LoginID)
			case "revoked device":
				// Leave the rows in place to exercise the authority check itself.
				_, err = s.db.ExecContext(ctx, "INSERT INTO revocations(member_id,device,revision) VALUES(?,?,100)", d.ID, d.Device)
			case "revoked account":
				_, err = s.db.ExecContext(ctx, "INSERT INTO revocations(member_id,revision) VALUES(?,100)", a.ID)
			case "kick":
				if err = s.RemoveAdmission(ctx, d.LoginID, d, room, de); !errors.Is(err, ErrDenied) {
					t.Fatal("non-admin removal", err)
				}
				err = s.RemoveAdmission(ctx, a.LoginID, d, room, de)
			case "password":
				watch, stop, watchErr := s.WatchCandidate(ctx, d, room, de)
				requireOK(t, watchErr)
				defer stop()
				changed := s.Changes().Admissions()
				_, err = s.SetRoomPassword(ctx, a.LoginID, room, "changed-password")
				requireOK(t, err)
				requireChange(t, changed, true)
				select {
				case <-watch.Done():
				case <-time.After(2 * time.Second):
					t.Fatal("password change did not wake the reservation")
				}
				_, err = s.ClearRoomPassword(ctx, a.LoginID, room)
				requireOK(t, err)
				if _, err := s.Reserve(ctx, d, room, 0); !errors.Is(err, ErrRoomPasswordChanged) {
					t.Fatal("accepted obsolete preflight", err)
				}
				requireOK(t, s.AdmitRound(ctx, room, solo, time.Now().Add(time.Minute)))
			case "maintenance":
				_, err = s.SetMaintenance(ctx, a.LoginID, 0, 15)
				requireOK(t, err)
				err = s.AdmitRound(ctx, room, solo, time.Now().Add(time.Minute))
			}
			requireOK(t, err)
			changed := s.Changes().Admissions()
			if err = s.AdmitRound(ctx, room, target, time.Now().Add(time.Minute)); !errors.Is(err, ErrAdmissionChanged) {
				t.Fatal("stale target", err)
			}
			requireChange(t, changed, false)
			if _, err = s.StreamAdmission(ctx, d, room, de); !errors.Is(err, ErrAdmissionChanged) {
				t.Fatal("failed promotion granted admission", err)
			}
		})
	}
}

func TestAdmitRoundRollbackOnRoomSwitch(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	m := roomMembers(t, s, 1)[0]
	old := reservePlace(t, s, m)
	requireOK(t, s.AdmitRound(ctx, DefaultRoomID, roomPlaces(t, s), time.Now().Add(time.Minute)))
	alias, err := s.MediaAlias(ctx, m, DefaultRoomID, old)
	requireOK(t, err)
	next, err := s.CreateRoom(ctx, m.LoginID, "next")
	requireOK(t, err)
	entry, err := s.Reserve(ctx, m, next.RoomID, 0)
	requireOK(t, err)
	target, err := s.Places(ctx, next.RoomID)
	requireOK(t, err)
	_, err = s.db.ExecContext(ctx, "CREATE TRIGGER fail_admission AFTER INSERT ON room_admissions BEGIN SELECT RAISE(ABORT,'test rollback'); END")
	requireOK(t, err)
	state, changed := s.Changes().State(), s.Changes().Admissions()
	if err = s.AdmitRound(ctx, next.RoomID, target, time.Now().Add(time.Minute)); err == nil || !strings.Contains(err.Error(), "test rollback") {
		t.Fatal("expected injected insert failure", err)
	}
	requireChange(t, state, false)
	requireChange(t, changed, false)
	if places := roomPlaces(t, s); len(places) != 1 || places[0].Entry != old || places[0].Alias != alias {
		t.Fatal("rollback lost the previous admission or alias")
	}
	requireOK(t, s.Heartbeat(ctx, m, next.RoomID, entry))
	if _, err = s.StreamAdmission(ctx, m, next.RoomID, entry); !errors.Is(err, ErrAdmissionChanged) {
		t.Fatal("rollback exposed admission", err)
	}
	var n int
	requireOK(t, s.db.QueryRowContext(ctx, "SELECT count(*) FROM session_cleanup").Scan(&n))
	if n != 0 {
		t.Fatal("rollback leaked media cleanup")
	}
	_, err = s.db.ExecContext(ctx, "DROP TRIGGER fail_admission")
	requireOK(t, err)
	requireOK(t, s.AdmitRound(ctx, next.RoomID, target, time.Now().Add(time.Minute)))
	requireChange(t, state, true)
	requireChange(t, changed, true)
	requireOK(t, s.db.QueryRowContext(ctx, "SELECT count(*) FROM session_cleanup WHERE entry_id=? AND alias=?", old, alias).Scan(&n))
	if n != 1 {
		t.Fatal("successful switch did not queue previous media cleanup")
	}
}

func TestWithdrawalAndAdmissionOrder(t *testing.T) {
	for _, order := range []string{"withdraw first", "admit first", "concurrent"} {
		t.Run(order, func(t *testing.T) {
			ctx := t.Context()
			s := openTestStore(t)
			other, err := Open(ctx, s.Path())
			requireOK(t, err)
			defer other.Close()
			people := roomMembers(t, s, 2)
			a, d := people[0], people[1]
			const room = DefaultRoomID
			reservePlace(t, s, a)
			requireOK(t, s.AdmitRound(ctx, room, roomPlaces(t, s), time.Now().Add(time.Minute)))
			entry := reservePlace(t, s, d)
			target := roomPlaces(t, s)
			admit := func() error { return s.AdmitRound(ctx, room, target, time.Now().Add(time.Minute)) }
			var released string
			leave := func() error {
				var err error
				released, err = other.Leave(ctx, d, room, entry)
				return err
			}
			var admissionErr error
			switch order {
			case "withdraw first":
				requireOK(t, leave())
				admissionErr = admit()
				if !errors.Is(admissionErr, ErrAdmissionChanged) {
					t.Fatal("withdrawal did not invalidate the target", admissionErr)
				}
			case "admit first":
				admissionErr = admit()
				requireOK(t, admissionErr)
				requireOK(t, leave())
			case "concurrent":
				start := make(chan struct{})
				done := make(chan error, 1)
				go func() { <-start; done <- leave() }()
				close(start)
				admissionErr = admit()
				requireOK(t, <-done)
				if admissionErr != nil && !errors.Is(admissionErr, ErrAdmissionChanged) {
					t.Fatal(admissionErr)
				}
			}
			want := "reservation"
			if admissionErr == nil {
				want = "admission"
			}
			if released != want {
				t.Fatalf("leave returned %q, want %q", released, want)
			}
			// Only a formal departure can have queued cleanup.
			var queued bool
			requireOK(t, s.db.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM session_cleanup WHERE entry_id=?)", entry).Scan(&queued))
			if queued != (admissionErr == nil) {
				t.Fatal("cleanup does not match the committed order")
			}
			if places := roomPlaces(t, s); len(places) != 1 || places[0].Account != a.ID || !places[0].Admitted {
				t.Fatal("withdrawal changed the surviving admission or left a place behind")
			}
			fresh := reservePlace(t, s, d)
			changed := s.Changes().Admissions()
			if fresh == entry || !errors.Is(admit(), ErrAdmissionChanged) || !errors.Is(s.Heartbeat(ctx, d, room, entry), ErrAdmissionChanged) {
				t.Fatal("old entry survived rejoin")
			}
			if released, err := s.Leave(ctx, d, room, entry); err != nil || released != "absent" {
				t.Fatal("expected absent", released, err)
			}
			if err = s.RemoveAdmission(ctx, a.LoginID, d, room, entry); !errors.Is(err, ErrNotFound) {
				t.Fatal("stale admin removal", err)
			}
			requireChange(t, changed, false)
			requireOK(t, s.Heartbeat(ctx, d, room, fresh))
			requireOK(t, s.AdmitRound(ctx, room, roomPlaces(t, s), time.Now().Add(time.Minute)))
		})
	}
}

func TestAttachmentReservationTracksWholeRoster(t *testing.T) {
	for _, change := range []string{"leave", "kick", "ban device", "ban account", "takeover"} {
		t.Run(change, func(t *testing.T) { checkAttachmentMembership(t, change) })
	}
}

func checkAttachmentMembership(t *testing.T, change string) {
	ctx := t.Context()
	s := openTestStore(t)
	admin := registered(t, s)
	m, err := s.Current(ctx, "original")
	requireOK(t, err)
	peer := registerPeer(t, s, admin, "peer", "peer")
	if change == "takeover" {
		// The pairing fixture adds a second device to the original account.
		m, peer = peer, m
	}

	const room = DefaultRoomID
	admit := func() {
		roster, err := s.Places(ctx, room)
		requireOK(t, err)
		requireOK(t, s.AdmitRound(ctx, room, roster, time.Now().Add(time.Minute)))
	}
	entry, err := s.Reserve(ctx, m, room, 0)
	requireOK(t, err)
	admit()
	id, digest := strings.Repeat("ab", 16), strings.Repeat("cd", 48)
	end := time.Now().Add(time.Minute)
	if _, err := s.CreateAttachment(ctx, m, room, entry, id, 64, digest, nil, time.Now()); !errors.Is(err, ErrAdmissionChanged) {
		t.Fatal("round expired before reservation", err)
	}
	// A second reservation commits between the hub read and the file write.
	joined, err := s.Reserve(ctx, peer, room, 0)
	requireOK(t, err)
	soloID := strings.Repeat("ef", 16)
	_, err = s.CreateAttachment(ctx, m, room, entry, soloID, 64, digest, nil, end)
	requireOK(t, err)
	admit()
	if _, err := s.CreateAttachment(ctx, m, room, entry, id, 64, digest, nil, end); !errors.Is(err, ErrAdmissionChanged) {
		t.Fatal("accepted the previous roster after promotion", err)
	}
	recipients := map[string]AttachmentRecipient{AdmissionIdentity(peer, joined): {Device: m.Device, Online: true}}
	if _, err := s.CreateAttachment(ctx, m, room, entry, id, 64, digest, recipients, end); !errors.Is(err, ErrAdmissionChanged) {
		t.Fatal("accepted the wrong recipient device", err)
	}
	recipients[AdmissionIdentity(peer, joined)] = AttachmentRecipient{Device: peer.Device, Online: true}
	if _, err := s.CreateAttachment(ctx, m, room, entry, soloID, 64, digest, recipients, end); !errors.Is(err, ErrAttachmentConflict) {
		t.Fatal("retry expanded the original recipients", err)
	}
	alias, err := s.MediaAlias(ctx, peer, room, joined)
	requireOK(t, err)
	file, err := s.CreateAttachment(ctx, m, room, entry, id, 64, digest, recipients, end)
	requireOK(t, err)
	_, err = s.AdvanceAttachment(ctx, file, digest)
	requireOK(t, err)
	_, err = s.SetAttachmentState(ctx, m, room, entry, id, AttachmentCompleted)
	requireOK(t, err)
	check := func(want bool) {
		allowed, err := s.AttachmentDownloadAllowed(ctx, peer, room, joined, id)
		requireOK(t, err)
		if allowed != want {
			t.Fatalf("download allowed = %v, want %v", allowed, want)
		}
	}
	check(true)
	switch change {
	case "leave":
		if released, err := s.Leave(ctx, peer, room, joined); err != nil || released != "admission" {
			t.Fatal("expected admission", released, err)
		}
	case "kick":
		requireOK(t, s.RemoveAdmission(ctx, m.LoginID, peer, room, joined))
	case "ban device":
		requireOK(t, s.Ban(ctx, m.LoginID, peer.ID, peer.Device))
	case "ban account":
		requireOK(t, s.Ban(ctx, m.LoginID, peer.ID, nil))
	case "takeover":
		next := pairSecond(t, s, admin)
		next.signIn(t, s, "new-device")
		check(false)
		wire, err := next.device.Revoke(next.signing, admin.device)
		requireOK(t, err)
		requireOK(t, s.Revoke(ctx, admin.site, "new-device", peer.Device, wire))
		_, err = s.Current(ctx, "new-device")
		requireOK(t, err)
	}
	check(false)
	if _, err := s.CreateAttachment(ctx, m, room, entry, id, 64, digest, recipients, end); !errors.Is(err, ErrAdmissionChanged) {
		t.Fatal("retry accepted after removal", err)
	}
	_, err = s.Current(ctx, peer.LoginID)
	if change == "leave" || change == "kick" {
		requireOK(t, err)
	} else if !errors.Is(err, ErrDenied) {
		t.Fatal("old login still active", err)
	}
	removed := 0
	queue := s.MediaCleanup(func(_ context.Context, name, id string) error {
		if name != room || id != alias {
			t.Fatal("cleanup targeted another admission")
		}
		removed++
		return nil
	})
	_, _, err = queue.Drain(ctx)
	requireOK(t, err)
	if removed != 1 {
		t.Fatalf("got %d media removals", removed)
	}
}

func TestRoomQueriesRejectStaleAdmissionAndReservation(t *testing.T) {
	for _, reason := range []string{"inactive", "revoked device", "revoked account"} {
		t.Run(reason, func(t *testing.T) {
			ctx := t.Context()
			s := openTestStore(t)
			registered(t, s)
			m, err := s.Current(ctx, "original")
			requireOK(t, err)
			rev, err := s.Preflight(ctx, m, "friends", "")
			requireOK(t, err)
			entry, err := s.Reserve(ctx, m, "friends", rev)
			requireOK(t, err)
			roster, err := s.Places(ctx, "friends")
			requireOK(t, err)
			requireOK(t, s.AdmitRound(ctx, "friends", roster, time.Now().Add(time.Minute)))
			id := strings.Repeat("4a", 16)
			_, err = s.CreateAttachment(ctx, m, "friends", entry, id, 64, strings.Repeat("1b", 48), nil, time.Now().Add(time.Minute))
			requireOK(t, err)
			_, err = s.db.Exec("UPDATE room_attachments SET state='completed',completed_at=unixepoch() WHERE id=?", id)
			requireOK(t, err)
			candidate := randomEntry()
			_, err = s.db.Exec("INSERT INTO room_join_reservations VALUES(?,?,?,?,?,?,unixepoch()+30)", m.ID, m.LoginID, "friends", candidate, 2, rev)
			requireOK(t, err)
			checkView := func(allowed bool) {
				t.Helper()
				want := 0
				if allowed {
					want = 1
				}
				rooms, err := s.LobbyRooms(ctx, m.LoginID)
				requireOK(t, err)
				r := rooms[0]
				if len(r.Members) != want || r.WaitingCount != want || r.HasPlace != allowed {
					t.Fatal("lobby retained a stale place or hid a live one")
				}
				if allowed && r.Members[0].EntryID != entry {
					t.Fatal("lobby exposed the reservation instead of the admitted entry")
				}
				roster, err := s.Places(ctx, "friends")
				requireOK(t, err)
				if len(roster) != 2*want {
					t.Fatalf("visible places %d, want %d", len(roster), 2*want)
				}
				ok, err := s.AttachmentDownloadAllowed(ctx, m, "friends", entry, id)
				requireOK(t, err)
				if ok != allowed {
					t.Fatal("stale attachment access", ok)
				}
				_, err = s.StreamAdmission(ctx, m, "friends", entry)
				if (err == nil) != allowed {
					t.Fatal("admission", err)
				}
				_, cancel, err := s.WatchCandidate(ctx, m, "friends", candidate)
				if cancel != nil {
					cancel()
				}
				if (err == nil) != allowed {
					t.Fatal("reservation", err)
				}
			}
			checkView(true)
			// Freeze a valid rotation target. The extra fixture reservation
			// belongs to the same account and cannot be a second group member.
			roster = slices.DeleteFunc(roomPlaces(t, s), func(p Place) bool { return !p.Admitted })
			requireOK(t, s.AdmitRound(ctx, "friends", roster, time.Now().Add(time.Minute)))
			// Each reader must exclude stale entry rows even before cleanup.
			switch reason {
			case "inactive":
				if _, err = s.db.Exec("UPDATE members SET active=0 WHERE id=?", m.ID); err == nil {
					t.Fatal("SQLite allowed an inactive account to keep a live login")
				}
				_, err = s.db.Exec("UPDATE members SET active=0,login_id='',login_device=NULL WHERE id=?", m.ID)
				requireOK(t, err)
				// The login trigger deleted its rows. Even independently restored
				// obsolete rows cannot make an inactive account visible.
				_, err = s.db.Exec("INSERT INTO room_admissions VALUES(?,?,?,'friends',1,unixepoch()+6)", m.ID, m.LoginID, entry)
				requireOK(t, err)
				_, err = s.db.Exec("INSERT INTO room_join_reservations VALUES(?,?,?,?,?,?,unixepoch()+30)", m.ID, m.LoginID, "friends", candidate, 2, rev)
			case "revoked device":
				_, err = s.db.Exec("INSERT INTO revocations(member_id,device,revision) VALUES(?,?,100)", m.ID, m.Device)
			case "revoked account":
				_, err = s.db.Exec("INSERT INTO revocations(member_id,revision) VALUES(?,100)", m.ID)
			}
			requireOK(t, err)
			checkView(false)
			if _, err = s.Current(ctx, m.LoginID); !errors.Is(err, ErrDenied) {
				t.Fatal("stale login", err)
			}
			if _, err = s.Preflight(ctx, m, "friends", ""); !errors.Is(err, ErrDenied) {
				t.Fatal("stale preflight", err)
			}
			if _, err = s.Reserve(ctx, m, "friends", rev); !errors.Is(err, ErrDenied) {
				t.Fatal("stale reservation", err)
			}
			if err = s.AdmitRound(ctx, "friends", roster, time.Now().Add(time.Minute)); !errors.Is(err, ErrAdmissionChanged) {
				t.Fatal("stale promotion", err)
			}
		})
	}
}

func TestHeartbeatAcrossRoundAdmission(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	registered(t, s)
	m, err := s.Current(ctx, "original")
	requireOK(t, err)
	rev, err := s.Preflight(ctx, m, "friends", "")
	requireOK(t, err)
	entry, err := s.Reserve(ctx, m, "friends", rev)
	requireOK(t, err)
	events, stop, err := s.WatchCandidate(ctx, m, "friends", entry)
	requireOK(t, err)
	defer stop()
	requireOK(t, s.Heartbeat(ctx, m, "friends", entry))
	roster, err := s.Places(ctx, "friends")
	requireOK(t, err)
	if len(roster) != 1 || roster[0].Admitted {
		t.Fatal("expected a reservation")
	}
	done := make(chan error, 1)
	go func() { done <- s.Heartbeat(ctx, m, "friends", entry) }()
	err = s.AdmitRound(ctx, "friends", roster, time.Now().Add(time.Minute))
	requireOK(t, <-done)
	requireOK(t, err)
	requireOK(t, s.Heartbeat(ctx, m, "friends", entry))
	roster, err = s.Places(ctx, "friends")
	requireOK(t, err)
	if len(roster) != 1 || !roster[0].Admitted || roster[0].Entry != entry {
		t.Fatal("cutover must preserve the exact entry")
	}
	signal, closeSignal, err := s.WatchSession(ctx, m, "friends", entry)
	requireOK(t, err)
	defer closeSignal()
	alias, err := s.MediaAlias(ctx, m, "friends", entry)
	requireOK(t, err)
	// Allocating an alias after reading the roster must not break rotation.
	requireOK(t, s.AdmitRound(ctx, "friends", roster, time.Now().Add(time.Minute)))
	after, err := s.Places(ctx, "friends")
	requireOK(t, err)
	if len(after) != 1 || alias == "" || after[0].Alias != alias || events.Err() != nil || signal.Err() != nil {
		t.Fatal("rotation interrupted the existing streams or changed the alias")
	}
}

// The hub's check can precede a wait for the writer. A late transaction must
// leave the reservation intact, with no admission notification.
func TestAdmitRoundDeadlineAfterWriterWait(t *testing.T) {
	ctx := t.Context()
	s := openTestStore(t)
	people := roomMembers(t, s, 2)
	reservePlace(t, s, people[0])
	requireOK(t, s.AdmitRound(ctx, DefaultRoomID, roomPlaces(t, s), time.Now().Add(time.Minute)))
	reservePlace(t, s, people[1])
	target := roomPlaces(t, s)
	changed := s.Changes().Admissions()
	s.db.SetMaxOpenConns(1)
	tx, err := s.beginWrite(ctx)
	requireOK(t, err)
	defer tx.Rollback()
	waits := s.db.Stats().WaitCount
	before := time.Now().Add(150 * time.Millisecond)
	result := make(chan error, 1)
	go func() { result <- s.AdmitRound(ctx, DefaultRoomID, target, before) }()
	time.Sleep(time.Until(before))
	if s.db.Stats().WaitCount == waits {
		t.Fatal("did not exercise writer wait")
	}
	requireOK(t, tx.Rollback())
	if err := <-result; !errors.Is(err, ErrAdmissionChanged) {
		t.Fatal("late writer admitted candidate", err)
	}
	requireChange(t, changed, false)
	requireOccupancy(t, s, 1, 1)
}

func TestAdmitRoundRotationRechecksAfterWait(t *testing.T) {
	for _, mode := range []string{"unchanged", "deadline", "fingerprint", "revocation", "expired"} {
		t.Run(mode, func(t *testing.T) {
			ctx := t.Context()
			s := openTestStore(t)
			people := roomMembers(t, s, 3)
			for _, p := range people[:2] {
				reservePlace(t, s, p)
				requireOK(t, s.AdmitRound(ctx, DefaultRoomID, roomPlaces(t, s), time.Now().Add(time.Minute)))
			}
			target := roomPlaces(t, s)
			reservePlace(t, s, people[2])
			changed := s.Changes().Admissions()
			// Hold the sole connection and change SQL authority before the
			// rotation transaction can inspect the frozen all-formal roster.
			s.db.SetMaxOpenConns(1)
			tx, err := s.beginWrite(ctx)
			requireOK(t, err)
			defer tx.Rollback()
			waits := s.db.Stats().WaitCount
			before := time.Now().Add(time.Minute)
			if mode == "deadline" {
				before = time.Now().Add(150 * time.Millisecond)
			}
			result := make(chan error, 1)
			go func() { result <- s.AdmitRound(ctx, DefaultRoomID, target, before) }()
			limit := time.Now().Add(2 * time.Second)
			for s.db.Stats().WaitCount == waits {
				if !time.Now().Before(limit) {
					t.Fatal("did not wait for transaction")
				}
				time.Sleep(time.Millisecond)
			}
			switch mode {
			case "deadline":
				time.Sleep(time.Until(before))
			case "fingerprint":
				_, err = tx.ExecContext(ctx, "UPDATE devices SET cert=randomblob(48) WHERE member_id=? AND id=?", target[0].Account, target[0].Device)
			case "revocation":
				_, err = tx.ExecContext(ctx, "INSERT INTO revocations(member_id,device,revision) VALUES(?,?,100)", target[0].Account, target[0].Device)
			case "expired":
				_, err = tx.ExecContext(ctx, "UPDATE room_admissions SET expires_at=unixepoch() WHERE entry_id=?", target[0].Entry)
			}
			requireOK(t, err)
			requireOK(t, tx.Commit())
			want := ErrAdmissionChanged
			if mode == "unchanged" {
				want = nil
			}
			if err := <-result; !errors.Is(err, want) {
				t.Fatal("rotation transaction", err)
			}
			requireChange(t, changed, false)
			// Even a successful rotation never promotes an unrelated reservation.
			var formal, pending int
			requireOK(t, s.db.QueryRowContext(ctx, "SELECT (SELECT count(*) FROM room_admissions),(SELECT count(*) FROM room_join_reservations)").Scan(&formal, &pending))
			if formal != 2 || pending != 1 {
				t.Fatal("rotation changed places")
			}
		})
	}
}
