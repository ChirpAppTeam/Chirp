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

func TestSASRelayLimitsScopeAndExpiry(t *testing.T) {
	var r sasRelay
	start := time.Now()
	for i := range maxExchanges {
		login := fmt.Sprint(i)
		var target string
		if i%2 == 0 {
			target = "friend"
		}
		ticket, err := r.open(login, FriendInvitation{Account: []byte(login)}, target, nil, []byte("public"), nil)
		if err != nil {
			t.Fatal(err)
		}
		id := [32]byte(ticket)
		if _, err := r.next(t.Context(), id, "stranger", false); !errors.Is(err, store.ErrDenied) {
			t.Fatal("foreign read", err)
		}
		if _, err := r.open(login, FriendInvitation{Account: []byte(login)}, target, nil, nil, nil); !errors.Is(err, group.ErrBusy) {
			t.Fatal("duplicate", err)
		}
		if _, err := r.join(t.Context(), id, "guest", store.Member{ID: "other"}, nil, nil); !errors.Is(err, store.ErrDenied) {
			t.Fatal("wrong account or missing QR hash", err)
		}
	}
	if _, err := r.open("overflow", FriendInvitation{}, "", nil, nil, nil); !errors.Is(err, group.ErrBusy) {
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
		if _, err := r.open("a", FriendInvitation{Account: []byte{0xaa}}, "bb", nil, nil, nil); err != nil {
			t.Fatal(err)
		}
		if _, err := r.open("c", FriendInvitation{Account: []byte{0xcc}}, "aa", nil, nil, nil); !errors.Is(err, errSASPeerBusy) {
			t.Fatal("initiator should be busy", err)
		}
		if _, err := r.open("d", FriendInvitation{Account: []byte{0xdd}}, "bb", nil, nil, nil); err != nil {
			t.Fatal("receiving an invitation alone must not block others", err)
		}
		time.Sleep(10 * time.Minute)
		if _, err := r.open("c", FriendInvitation{Account: []byte{0xcc}}, "aa", nil, nil, nil); err != nil {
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
			if _, err := r.open(fmt.Sprint(i), FriendInvitation{}, "", nil, nil, nil); err != nil {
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
			id, err := r.open(from, FriendInvitation{Account: []byte{account}}, to, nil, nil, nil)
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
		list := r.incoming(store.Member{ID: busy.sender})
		if len(list) != 1 || [32]byte(list[0].ID) != [32]byte(win.id) || len(r.incoming(store.Member{ID: win.sender})) != 0 {
			t.Fatal("refresh did not find the original invitation")
		}
		id := [32]byte(win.id)
		if err := r.decline(id, store.Member{ID: "cc"}); !errors.Is(err, store.ErrDenied) {
			t.Fatal("unrelated account declined an invitation")
		}
		if err := r.decline(id, store.Member{ID: win.recipient}); err != nil {
			t.Fatal(err)
		}
		if _, err := r.next(t.Context(), id, win.sender, false); !errors.Is(err, store.ErrDenied) {
			t.Fatal("decline did not end the original exchange")
		}
		next, err := r.open("bb", FriendInvitation{Account: []byte{0xbb}}, "dd", nil, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := r.join(t.Context(), id, "dd", store.Member{ID: "dd"}, nil, nil); !errors.Is(err, store.ErrDenied) {
			t.Fatal("late join reused the replacement")
		}
		time.Sleep(10 * time.Minute)
		if err := r.decline([32]byte(next), store.Member{ID: "dd"}); !errors.Is(err, store.ErrDenied) || len(r.incoming(store.Member{ID: "dd"})) != 0 {
			t.Fatal("expired invite was actionable")
		}
		if _, err := r.join(t.Context(), [32]byte(next), "dd", store.Member{ID: "dd"}, nil, nil); !errors.Is(err, store.ErrDenied) {
			t.Fatal("accepted expired invite")
		}
	})
}

func TestFriendInvitationStaysOnSelectedDevice(t *testing.T) {
	var r sasRelay
	selected := store.Member{ID: "dd", Device: make([]byte, 32)}
	other := store.Member{ID: "dd", Device: make([]byte, 32)}
	other.Device[31] = 1
	ticket, err := r.open("b", FriendInvitation{Account: []byte{0xbb}}, "dd", selected.Device, nil, nil)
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
	if _, err := r.join(t.Context(), id, "other", other, nil, nil); !errors.Is(err, store.ErrDenied) {
		t.Fatal("different device joined", err)
	}
	if _, err := r.join(t.Context(), id, "selected", selected, nil, nil); err != nil {
		t.Fatal(err)
	}
}

func TestSASRelayRejectsExtraFieldsAndCancellation(t *testing.T) {
	var r sasRelay
	b, _ := r.open("new", FriendInvitation{}, "", nil, []byte("candidate"), nil)
	id := [32]byte(b)
	if err := r.decline(id, store.Member{ID: "member"}); !errors.Is(err, store.ErrDenied) {
		t.Fatal("friend decline ended a device pairing")
	}
	if _, err := r.join(t.Context(), id, "old", store.Member{ID: "member"}, identity.Hash([]byte("candidate")), []byte("bundle")); err != nil {
		t.Fatal(err)
	}
	if _, err := r.open("third", FriendInvitation{Account: []byte{1}}, "member", nil, nil, nil); !errors.Is(err, errSASPeerBusy) {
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
		if _, err := r.open("owner", FriendInvitation{Account: []byte{0xff}}, "ab", nil, nil, nil); err != nil {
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
		b, err := r.open("owner", FriendInvitation{Account: []byte{0xff}}, "ab", nil, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		id := [32]byte(b)
		if _, err := r.join(t.Context(), id, "guest", store.Member{ID: "ab"}, nil, []byte("bundle")); err != nil {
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
		r.prune(time.Now(), "guest")
		if err := <-done; !errors.Is(err, store.ErrDenied) {
			t.Fatal("watch missed cancellation", err)
		}
	})
}
