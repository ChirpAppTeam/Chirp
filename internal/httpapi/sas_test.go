package httpapi

import (
	"context"
	"errors"
	"fmt"
	"testing"
	"testing/synctest"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func relayMember(account string) store.Member {
	return store.Member{ID: account, LoginID: account, Device: make([]byte, 32)}
}

func relayRoom(login string, account byte, target string) (FriendInvitation, *group.FormalPair) {
	scope := &SASRoomContext{Room: "friends", Session: make([]byte, 32), FromEntry: fmt.Sprintf("%064x", 1),
		ToEntry: fmt.Sprintf("%064x", 2), FromHash: make([]byte, 48), ToHash: make([]byte, 48)}
	sender := FriendInvitation{Account: []byte{account}, Device: make([]byte, 32), Fingerprint: scope.FromHash, RoomContext: scope}
	pair := &group.FormalPair{
		From: store.Place{Entry: scope.FromEntry, Account: fmt.Sprintf("%02x", account), Login: login,
			Device: sender.Device, Fingerprint: scope.FromHash, Admitted: true},
		To: store.Place{Entry: scope.ToEntry, Account: target, Login: target,
			Device: relayMember(target).Device, Fingerprint: scope.ToHash, Admitted: true},
		FromDone: make(chan struct{}), ToDone: make(chan struct{}),
	}
	return sender, pair
}

func inviteInRoom(r *sasRelay, login string, account byte, target string) ([]byte, error) {
	sender, pair := relayRoom(login, account, target)
	return r.open(login, []byte("bundle"), sender, pair)
}

func TestSASRequiresRoomForFriends(t *testing.T) {
	var r sasRelay
	sender, pair := relayRoom("a", 0xaa, "bb")
	if _, err := r.open("a", []byte("bundle"), sender, nil); !errors.Is(err, store.ErrInvalid) {
		t.Fatal("accepted an invitation without formal positions", err)
	}
	sender.RoomContext = nil
	if _, err := r.open("a", []byte("bundle"), sender, nil); !errors.Is(err, store.ErrInvalid) {
		t.Fatal("treated an unbound invitation as device pairing", err)
	}
	if _, err := r.open("a", []byte("bundle"), sender, pair); !errors.Is(err, store.ErrDenied) || len(r.active) != 0 {
		t.Fatal("accepted an invitation without a room context", err)
	}
}

func TestSASRelayLimitsScopeAndExpiry(t *testing.T) {
	var r sasRelay
	start := time.Now()
	for i := range maxExchanges {
		login := fmt.Sprint(i)
		var sender FriendInvitation
		var pair *group.FormalPair
		if i%2 == 0 {
			sender, pair = relayRoom(login, byte(i), "friend")
		}
		ticket, err := r.open(login, []byte("public"), sender, pair)
		if err != nil {
			t.Fatal(err)
		}
		id := [32]byte(ticket)
		if _, err := r.next(t.Context(), id, "stranger", false); !errors.Is(err, store.ErrDenied) {
			t.Fatal("foreign read", err)
		}
		if _, err := r.open(login, []byte("public"), sender, pair); !errors.Is(err, group.ErrBusy) {
			t.Fatal("duplicate", err)
		}
		if _, err := r.join(id, "guest", store.Member{ID: "other"}, nil, nil, nil); !errors.Is(err, store.ErrDenied) {
			t.Fatal("wrong account or missing QR hash", err)
		}
	}
	if _, err := r.open("overflow", []byte("candidate"), FriendInvitation{}, nil); !errors.Is(err, group.ErrBusy) {
		t.Fatal(err)
	}
	r.prune(start.Add(5*time.Minute+time.Second), "")
	if len(r.active) != maxExchanges/2 {
		t.Fatal("pair TTL")
	}
	r.prune(start.Add(10*time.Minute+time.Second), "")
	if len(r.active) != 0 {
		t.Fatal("friend TTL")
	}
}
func TestSASPeerBusyOnlyWhileParticipating(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var r sasRelay
		if _, err := inviteInRoom(&r, "a", 0xaa, "bb"); err != nil {
			t.Fatal(err)
		}
		if _, err := inviteInRoom(&r, "c", 0xcc, "aa"); !errors.Is(err, errSASPeerBusy) {
			t.Fatal("initiator should be busy", err)
		}
		if _, err := inviteInRoom(&r, "d", 0xdd, "bb"); err != nil {
			t.Fatal("receiving an invitation alone must not block others", err)
		}
		time.Sleep(10 * time.Minute)
		if _, err := inviteInRoom(&r, "c", 0xcc, "aa"); err != nil {
			t.Fatal("expired exchange blocked retry", err)
		}
	})
}

func TestCrossedFriendInvitations(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var r sasRelay
		// Leave just one slot. The loser must still discover the winner's
		// invitation, which can be accepted without allocating another slot.
		for i := range maxExchanges - 1 {
			if _, err := r.open(fmt.Sprint(i), []byte("candidate"), FriendInvitation{}, nil); err != nil {
				t.Fatal(err)
			}
		}
		type result struct {
			sender, recipient string
			id                []byte
			err               error
		}
		results := make(chan result, 2)
		start := make(chan struct{})
		open := func(from, to string, account byte) {
			<-start
			id, err := inviteInRoom(&r, from, account, to)
			results <- result{from, to, id, err}
		}
		go open("bb", "dd", 0xbb)
		go open("dd", "bb", 0xdd)
		close(start)
		win, busy := <-results, <-results
		if win.err != nil {
			win, busy = busy, win
		}
		if win.err != nil || !errors.Is(busy.err, errSASPeerBusy) || busy.id != nil {
			t.Fatal("expected one invitation and one busy response")
		}
		list := r.incoming(relayMember(busy.sender))
		if len(list) != 1 || [32]byte(list[0].ID) != [32]byte(win.id) || len(r.incoming(relayMember(win.sender))) != 0 {
			t.Fatal("refresh did not find the original invitation")
		}
		id := [32]byte(win.id)
		if err := r.decline(id, store.Member{ID: "cc"}); !errors.Is(err, store.ErrDenied) {
			t.Fatal("unrelated account declined an invitation")
		}
		if err := r.decline(id, relayMember(win.recipient)); err != nil {
			t.Fatal(err)
		}
		if _, err := r.next(t.Context(), id, win.sender, false); !errors.Is(err, store.ErrDenied) {
			t.Fatal("decline did not end the original exchange")
		}
		next, err := inviteInRoom(&r, "bb", 0xbb, "dd")
		if err != nil {
			t.Fatal(err)
		}
		if _, err := r.join(id, "dd", relayMember("dd"), nil, nil, nil); !errors.Is(err, store.ErrDenied) {
			t.Fatal("late join reused the replacement")
		}
		time.Sleep(10 * time.Minute)
		if err := r.decline([32]byte(next), relayMember("dd")); !errors.Is(err, store.ErrDenied) || len(r.incoming(relayMember("dd"))) != 0 {
			t.Fatal("expired invite was actionable")
		}
		if _, err := r.join([32]byte(next), "dd", relayMember("dd"), nil, nil, nil); !errors.Is(err, store.ErrDenied) {
			t.Fatal("accepted expired invite")
		}
	})
}

func TestFriendInvitationStaysOnSelectedDevice(t *testing.T) {
	var r sasRelay
	selected := relayMember("dd")
	other := relayMember("dd")
	other.Device[31] = 1
	ticket, err := inviteInRoom(&r, "b", 0xbb, "dd")
	if err != nil {
		t.Fatal(err)
	}
	id := [32]byte(ticket)
	if len(r.incoming(other)) != 0 || len(r.incoming(selected)) != 1 {
		t.Fatal("invitation followed an account to another device")
	}
	if err := r.decline(id, other); !errors.Is(err, store.ErrDenied) {
		t.Fatal("different device declined", err)
	}
	if _, err := r.join(id, "dd", other, nil, nil, r.active[id].sender.RoomContext); !errors.Is(err, store.ErrDenied) {
		t.Fatal("different device joined", err)
	}
	if _, err := r.join(id, "dd", selected, nil, nil, r.active[id].sender.RoomContext); err != nil {
		t.Fatal(err)
	}
}

func TestSASRelayRejectsExtraFieldsAndCancellation(t *testing.T) {
	var r sasRelay
	b, _ := r.open("new", []byte("candidate"), FriendInvitation{}, nil)
	id := [32]byte(b)
	if err := r.decline(id, store.Member{ID: "member"}); !errors.Is(err, store.ErrDenied) {
		t.Fatal("friend decline ended a device pairing")
	}
	if _, err := r.join(id, "old", store.Member{ID: "member"}, identity.Hash([]byte("candidate")), []byte("bundle"), nil); err != nil {
		t.Fatal(err)
	}
	if _, err := inviteInRoom(&r, "third", 1, "member"); !errors.Is(err, errSASPeerBusy) {
		t.Fatal("device pairing should occupy the authorizing account", err)
	}
	if err := r.send(id, "old", sasMessage{"claim", make([]byte, 32)}); !errors.Is(err, store.ErrDenied) {
		t.Fatal("early claim", err)
	}
	for _, m := range []sasMessage{{"signature", make([]byte, 4627)}, {"flight", make([]byte, 4627)}, {"flight", []byte{0x80}}, {"tag", make([]byte, 48)}} {
		if err := r.send(id, "new", m); err == nil {
			t.Fatal("unexpected flight accepted")
		}
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := r.next(ctx, id, "old", false); err == nil {
		t.Fatal("cancel ignored")
	}
	r.prune(time.Now(), "old")
	if _, err := r.next(t.Context(), id, "new", false); !errors.Is(err, store.ErrDenied) {
		t.Fatal("disconnect did not revoke", err)
	}
}

func TestInvitationWakesOnlyRecipientAndCleansUp(t *testing.T) {
	var r sasRelay
	incoming, stop := r.watchIncoming("ab")
	other, stopOther := r.watchIncoming("cd")
	defer stopOther()
	for _, disconnect := range []bool{false, true} {
		if _, err := inviteInRoom(&r, "owner", 0xff, "ab"); err != nil {
			t.Fatal(err)
		}
		select {
		case <-incoming:
		default:
			t.Fatal("open did not wake recipient")
		}
		if disconnect {
			r.prune(time.Now(), "owner")
		} else {
			r.prune(time.Now().Add(11*time.Minute), "")
		}
		select {
		case <-incoming:
		default:
			t.Fatal("removal did not wake recipient")
		}
	}
	select {
	case <-other:
		t.Fatal("unrelated account was woken")
	default:
	}
	stop()
	if len(r.incomingWatchers) != 1 {
		t.Fatal("closed stream retained a subscription")
	}
}

func TestSASWatchPreservesMessagesAndWakesOnCancellation(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var r sasRelay
		b, err := inviteInRoom(&r, "owner", 0xff, "ab")
		if err != nil {
			t.Fatal(err)
		}
		id := [32]byte(b)
		if _, err := r.join(id, "ab", relayMember("ab"), nil, []byte("bundle"), r.active[id].sender.RoomContext); err != nil {
			t.Fatal(err)
		}
		if m, err := r.next(t.Context(), id, "owner", true); err != nil || m.Kind != "wait" {
			t.Fatal("watch consumed queued message", m.Kind, err)
		}
		done := make(chan error, 1)
		go func() {
			_, err := r.next(t.Context(), id, "owner", true)
			done <- err
		}()
		synctest.Wait()
		if m, err := r.next(t.Context(), id, "owner", false); err != nil || m.Kind != "peer" {
			t.Fatal("regular read failed during watch", m.Kind, err)
		}
		r.prune(time.Now(), "ab")
		if err := <-done; !errors.Is(err, store.ErrDenied) {
			t.Fatal("watch missed cancellation", err)
		}
	})
}

func TestSASRoomLifetime(t *testing.T) {
	for _, name := range []string{"from leaves", "to leaves", "timeout"} {
		t.Run(name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				var r sasRelay
				left, right := make(chan struct{}), make(chan struct{})
				sender, pair := relayRoom("a", 0xab, "cd")
				pair.FromDone, pair.ToDone = left, right
				pair.To.Login = "b"
				scope := sender.RoomContext
				raw, err := r.open("a", []byte("bundle"), sender, pair)
				if err != nil {
					t.Fatal(err)
				}
				id := [32]byte(raw)
				replacement := relayMember("cd")
				replacement.LoginID = "later"
				if len(r.incoming(replacement)) != 0 || r.decline(id, replacement) == nil {
					t.Fatal("replacement login inherited the invitation")
				}
				if _, err = r.join(id, "later", replacement, nil, nil, scope); err == nil {
					t.Fatal("replacement login joined the exchange")
				}
				guest := relayMember("cd")
				guest.LoginID = "b"
				time.Sleep(9*time.Minute + 59*time.Second)
				if _, err = r.join(id, "b", guest, nil, nil, scope); err != nil {
					t.Fatal(err)
				}
				done := make(chan error, 1)
				go func() {
					_, err := r.next(t.Context(), id, "b", true)
					done <- err
				}()
				synctest.Wait()
				switch name {
				case "from leaves":
					close(left)
				case "to leaves":
					close(right)
				case "timeout":
					time.Sleep(time.Second)
				}
				synctest.Wait()
				select {
				case err := <-done:
					if !errors.Is(err, store.ErrDenied) {
						t.Fatal(err)
					}
				default:
					t.Fatal("comparison survived departure or original deadline")
				}
				if _, err := inviteInRoom(&r, "a", 0xab, "cd"); err != nil {
					t.Fatal("dead exchange kept a busy slot", err)
				}
			})
		})
	}
}
