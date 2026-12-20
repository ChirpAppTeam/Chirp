package group

import (
	"bytes"
	"slices"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/config"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func rosterRoom(places ...store.Place) *room {
	r := &room{timeouts: config.RoomTimeouts{Idle: 5 * time.Minute, Build: 3 * time.Minute}, streams: make(map[string]*Stream)}
	r.updatePlaces(places)
	for _, p := range places {
		r.streams[p.Entry] = &Stream{entry: p.Entry, done: make(chan struct{})}
	}
	return r
}

func TestPlatformHintsFollowTheStreamOnly(t *testing.T) {
	t.Parallel()
	for _, platform := range []string{"windows", "ios", "macos", "android", "unrecognized"} {
		t.Run(platform, func(t *testing.T) {
			now := time.Now()
			member := store.Place{Entry: "a", Admitted: true}
			r := rosterRoom(member, store.Place{Entry: "b", Admitted: true}, store.Place{Entry: "c"})
			r.streams["a"].platform = DevicePlatform(platform)
			r.commit(&candidate{id: "round", members: r.members, start: now}, now)
			want := platform
			if platform == "unrecognized" {
				want = ""
			}
			ev, ok := r.poll(r.streams["b"], now)
			if !ok || ev.Kind != "switch" || ev.Members[0].Platform != want {
				t.Fatal("wrong platform at cutover")
			}
			if !ev.Members[0].SameIdentity(member) || r.members[0].Platform != "" {
				t.Fatal("hint affected the participant identity")
			}
			if r.state("b", now).Members[0].Platform != want || r.state("c", now).Members[0].Platform != "" {
				t.Fatal("wrong platform visibility in room snapshot")
			}
		})
	}
}

func TestFirstTargetFollowsReservationOrderAndSurvivesUnrelatedChanges(t *testing.T) {
	now := time.Now()
	a := store.Place{Entry: "z", ReservationOrder: 1}
	b := store.Place{Entry: "a", ReservationOrder: 2}
	d := store.Place{Entry: "d", ReservationOrder: 3}
	r := rosterRoom(b, a)
	r.refreshRounds(now)
	first := r.next
	session := r.session
	if st := r.state("z", now); st.CandidateKind != "first" || !slices.Equal(st.Target, []string{"z"}) || st.Creator != "z" {
		t.Fatal("entry sort won over reservation order")
	}
	r.updatePlaces([]store.Place{b, d, a})
	r.refreshRounds(now)
	if r.next != first || r.streams["a"].changed || len(r.state("a", now).Waiting) != 1 {
		t.Fatal("another request changed the target or revealed waiting activity")
	}
	r.updatePlaces([]store.Place{b, d})
	r.refreshRounds(now)
	if st := r.state("a", now); st.Candidate == first.id || st.Creator != "a" || !bytes.Equal(session, st.Session) ||
		st.Revision != 1 || !r.streams["a"].changed {
		t.Fatal("withdrawing the first reservation did not advance the next one independently")
	}
}

func TestChatOrderAcrossRosterAndCutover(t *testing.T) {
	now := time.Now()
	a, b := store.Place{Entry: "a", Admitted: true, Alias: "alias"}, store.Place{Entry: "b", Admitted: true}
	d, e := store.Place{Entry: "d"}, store.Place{Entry: "e"}
	r := rosterRoom(a, b, d, e)
	s := r.streams["b"]
	r.commit(&candidate{id: "old", members: r.members, start: now, hash: make([]byte, 48)}, now)
	old := r.active
	old.audio = map[string]audioReport{"a": {until: now.Add(time.Hour)}}
	r.startCandidate(now, nil)
	rotation := r.next
	series := r.rotation
	s.send(Event{Kind: "chat", Round: "old", From: "a"})
	// More changes than the queue can hold. Neither refreshes nor the eventual
	// stream loss may evict a chat, reset a deadline, or disturb the rotation.
	for range 2 * queueLimit {
		r.updatePlaces([]store.Place{a, b, d, e, {Entry: "f"}})
		r.updatePlaces([]store.Place{a, b, d, e})
	}
	r.drop("d")
	r.updatePlaces([]store.Place{a, b, e})
	if r.current() != old || r.next != rotation || r.rotation != series || len(old.audio) != 1 ||
		len(s.queue) != 2 || r.streams["e"].changed || len(r.streams["e"].queue) != 0 {
		t.Fatal("waiting churn touched active content, pending rotation or unrelated stream")
	}
	seedRotationRows(rotation)
	r.commit(rotation, now)
	s.send(Event{Kind: "chat", Round: rotation.id, From: "a"})
	r.updatePlaces([]store.Place{a, b})
	s.send(Event{Kind: "chat", Round: rotation.id, From: "a"})
	next := func(kind string) Event {
		t.Helper()
		ev, ok := r.poll(s, now.Add(2*time.Second))
		if !ok || ev.Kind != kind {
			t.Fatalf("wanted %s, got %q", kind, ev.Kind)
		}
		if st := ev.State; st != nil && (st.Waiting == nil || len(st.Waiting) != 0 || st.Candidate != "") {
			t.Fatal("queued decision replayed stale waiting, grace or preparation")
		}
		return ev
	}
	if next("switch").Round != "old" || next("chat").Round != "old" ||
		next("switch").Round != rotation.id || next("state").State.Active != rotation.id ||
		next("chat").Round != rotation.id || next("chat").Round != rotation.id {
		t.Fatal("display update overtook a decision or chat crossed a cutover")
	}
	if _, ok := r.poll(s, now); ok {
		t.Fatal("unexpected replay")
	}
	// The less delayed subscriber receives only the remaining portion of grace.
	r.poll(r.streams["a"], now)
	ev, _ := r.poll(r.streams["a"], now.Add(250*time.Millisecond))
	if ev.Kind != "switch" || ev.Round != rotation.id || ev.OldReceiveMS != 750 {
		t.Fatal("queue time was not deducted from same-roster grace")
	}
}

func TestIdentityReplacementPurgesQueuedContentAndOnlyAffectedPairs(t *testing.T) {
	for _, change := range []string{"login", "device", "fingerprint", "account", "entry"} {
		t.Run(change, func(t *testing.T) {
			now := time.Now()
			a := store.Place{Entry: "a", Admitted: true}
			b := store.Place{Entry: "b", Admitted: true}
			c := store.Place{Entry: "c", Admitted: true}
			d := store.Place{Entry: "d"}
			r := rosterRoom(a, b, c, d)
			r.commit(&candidate{id: "old", members: r.members, start: now}, now)
			r.startCandidate(now, nil)
			invalid := r.next
			s := r.streams["b"]
			s.send(Event{Kind: "chat", From: "a", Round: "old"})
			for _, peer := range []string{"a", "c"} {
				s.send(Event{Kind: "pair", From: peer, Round: invalid.id})
			}
			switch change {
			case "login":
				c.Login = "new"
			case "device":
				c.Device = nonce()
			case "fingerprint":
				c.Fingerprint = bytes.Repeat([]byte{1}, 48)
			case "account":
				c.Account = "new"
			case "entry":
				c.Entry = "cc"
			}
			r.updatePlaces([]store.Place{a, b, c, d})
			r.refreshRounds(now)
			st, ok := r.poll(s, now)
			if !ok || st.State == nil || st.State.Active != "" || st.State.Revision != 2 ||
				st.State.CandidateKind != "rebuild" || r.next == invalid || r.streams["c"] != nil || len(r.paired) != 2 || !r.paired["a"] || !r.paired["b"] {
				t.Fatal("replacement left old authority or did not start a formal rebuild")
			}
			if _, ok := r.poll(s, now); ok {
				t.Fatal("replacement retained a packet from the abandoned candidate")
			}
		})
	}
}

func TestWaitingCBORHasNoHiddenRoundOrPlaceholderFields(t *testing.T) {
	now := time.Now()
	r := rosterRoom(store.Place{Entry: "a", Admitted: true, Alias: "media"}, store.Place{Entry: "d"}, store.Place{Entry: "e"})
	r.commit(&candidate{id: "active", members: r.members, hash: make([]byte, 48), start: now}, now)
	r.startCandidate(now, nil)
	for _, entry := range []string{"d", "e"} {
		s := r.streams[entry]
		s.markChanged()
		event, ok := r.poll(s, now)
		if !ok || event.State == nil {
			t.Fatal("no initial event")
		}
		query, err := httprequest.Encode(r.state(entry, now))
		if err != nil {
			t.Fatal(err)
		}
		wire, err := httprequest.Encode(event.State)
		if err != nil || !bytes.Equal(query, wire) {
			t.Fatal("query and subscription differ")
		}
		var fields map[string]any
		if err := httprequest.Decode(wire, &fields); err != nil {
			t.Fatal(err)
		}
		if len(fields) != 5 || fields["voice_profile"] != VoiceProfile || fields["roster_revision"] != uint64(1) ||
			event.State.Members[0].Alias != "" || len(event.State.Waiting) != 1 || event.State.Waiting[0].Entry != entry {
			t.Fatal("non-target received hidden fields")
		}
	}
	st := r.state("a", now)
	if st.Members[0].Alias != "media" || len(st.Waiting) != 2 || st.Base != "active" || st.CandidateKind != "rotate" {
		t.Fatal("redacting waiting views mutated the formal view")
	}
}
