package testv6

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"image"
	"image/png"
	"io"
	"net/http"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"golang.org/x/net/http2"
)

func loggedInAdmin(t *testing.T) (*nativeTunnel, nativeDevice) {
	t.Helper()
	f := startGateway(t)
	n := f.connect(t)
	root := n.c.OK(1)
	admin := rootDevice(n, root, seed(82))
	request := n.register(admin, "Robin")
	check(t, f.db.Bootstrap(t.Context(), f.instance.Site, request.ID, request.Fingerprint))
	n.activate(admin, root)
	n.login(admin)
	return n, admin
}

func TestStatusSurvivesDeniedLastAdminBan(t *testing.T) {
	n, admin := loggedInAdmin(t)
	before := n.snapshot(admin, false, false, nil)
	self := n.c.OK(7, admin.bundle(), admin.secret[:32], admin.bundle())
	n.post("/revoke", fieldsMap{"device": admin.id, "statement": self}, 403)
	for path, body := range map[string]fieldsMap{
		"/admin/ban-account": {"account": admin.account},
		"/admin/ban-device":  admin.ids(),
	} {
		n.request(path, n.intent(path, body), body, 403)
		if after := n.snapshot(admin, false, false, nil); after != before {
			t.Fatal("denied ban advanced the signed revision")
		}
	}
}

func TestNicknameChangesThroughTunnel(t *testing.T) {
	f := startGateway(t)
	admin, member := f.connect(t), f.connect(t)
	root := admin.c.OK(1)
	a := rootDevice(admin, root, seed(23))
	r := admin.register(a, "Robin")
	check(t, f.db.Bootstrap(t.Context(), f.instance.Site, r.ID, r.Fingerprint))
	admin.activate(a, root)
	admin.login(a)

	root = member.c.OK(1)
	m := rootDevice(member, root, seed(24))
	r = member.register(m, "River")
	admin.admin("/admin/approve", fieldsMap{"request": r.ID, "fingerprint": r.Fingerprint})
	member.activate(m, root)
	member.login(m)

	const edit, reset = "/profile/name", "/admin/reset-name"
	target := fieldsMap{"account": m.account}
	equal(t, member.post(edit, fieldsMap{"name": "Ａｄｍｉｎ"}, 400), must(enc.Marshal("RESERVED_NICKNAME")))
	admin.post(edit, fieldsMap{"account": m.account, "name": "Chosen"}, 400)
	member.post(reset, target, 403)
	chosen := fieldsMap{"account": m.account, "name": "Chosen"}
	admin.request(reset, admin.intent(reset, chosen), chosen, 400)
	admin.request(reset, admin.intent(reset, target), fieldsMap{"account": a.account}, 403)

	var saved, fresh store.MemberProfile
	unpackInto(t, member.post(edit, fieldsMap{"name": "ROBIN"}, 200), &saved)
	if !bytes.Equal(saved.ID, m.account) || len(saved.DisplayName) != 8 || saved.ProfileRevision != 1 {
		t.Fatal("duplicate did not save a replacement", saved)
	}
	token := admin.intent(reset, target)
	unpackInto(t, admin.request(reset, token, target, 200), &fresh)
	admin.request(reset, token, target, 403)
	if !bytes.Equal(fresh.ID, m.account) || len(fresh.DisplayName) != 8 ||
		fresh.DisplayName == saved.DisplayName || fresh.ProfileRevision != 2 {
		t.Fatal("reset did not issue a fresh nickname", fresh)
	}
	equal(t, member.post("/me", fieldsMap{}, 200), must(enc.Marshal(fieldsMap{
		"account": m.account, "device": m.id, "name": fresh.DisplayName, "is_admin": false,
	})))
	var profiles []store.MemberProfile
	unpackInto(t, admin.post("/profiles", fieldsMap{}, 200), &profiles)
	if len(profiles) != 2 || !slices.ContainsFunc(profiles, func(p store.MemberProfile) bool {
		return bytes.Equal(p.ID, m.account) && p.DisplayName == fresh.DisplayName && p.ProfileRevision == 2
	}) {
		t.Fatal("directory disagrees with the saved name")
	}
}

func TestStatusTargetsIncludeBansAndExcludeInactiveAccounts(t *testing.T) {
	f := startGateway(t)
	admin, member := f.connect(t), f.connect(t)
	const path = "/status/targets"
	empty := fieldsMap{}
	admin.post(path, empty, 403)

	secret := admin.c.OK(1)
	a := rootDevice(admin, secret, seed(21))
	r := admin.register(a, "Robin")
	check(t, f.db.Bootstrap(t.Context(), f.instance.Site, r.ID, r.Fingerprint))
	admin.activate(a, secret)
	admin.login(a)
	admin.post(path, fieldsMap{"device": a.id}, 400)

	secret = member.c.OK(1)
	m := rootDevice(member, secret, seed(12))
	r = member.register(m, "Member")
	admin.admin("/admin/approve", fieldsMap{"request": r.ID, "fingerprint": r.Fingerprint})
	// Only the fresh snapshot identifier varies. Compare all bytes of each
	// deterministic item, including the counts and the end of the stream.
	snapshots := make(map[[32]byte]bool)
	verify := func(n *nativeTunnel, rows ...fieldsMap) {
		t.Helper()
		got := n.post(path, empty, 200)
		var first struct {
			Snapshot []byte `cbor:"snapshot"`
		}
		check(t, cbor.NewDecoder(bytes.NewReader(got)).Decode(&first))
		if len(first.Snapshot) != 32 || snapshots[[32]byte(first.Snapshot)] {
			t.Fatal("missing or reused directory snapshot")
		}
		snapshots[[32]byte(first.Snapshot)] = true
		var want []byte
		devices := 0
		for i, row := range rows {
			row["kind"], row["snapshot"], row["index"], row["offset"] = "account", first.Snapshot, i, 0
			devices += len(row["devices"].([][]byte))
			want = append(want, must(enc.Marshal(row))...)
		}
		want = append(want, must(enc.Marshal(fieldsMap{"kind": "end", "snapshot": first.Snapshot,
			"index": len(rows), "accounts": len(rows), "devices": devices}))...)
		equal(t, got, want)
	}
	adminRow := fieldsMap{"account": a.account, "root": a.root, "devices": [][]byte{a.id}}
	verify(admin, adminRow)
	member.activate(m, secret)
	member.login(m)
	child := newDevice(member, m.account, m.root, seed(11), m.secret[:32], m.chain)
	member.post("/pair", fieldsMap{"cert": child.chain[1], "box": sealForTest(seed(40), secret[32:64], child.id)}, 200)

	memberRow := fieldsMap{"account": m.account, "root": m.root, "devices": [][]byte{child.id, m.id}}
	want := []fieldsMap{memberRow, adminRow}
	if bytes.Compare(a.account, m.account) < 0 {
		slices.Reverse(want)
	}
	verify(admin, want...)
	verify(member, want...)
	admin.admin("/admin/ban-device", child.ids())
	admin.admin("/admin/ban-account", fieldsMap{"account": m.account})
	verify(admin, want...)
	member.post(path, empty, 403)
	admin.snapshot(child, true, true, nil)
}

func TestTunnelHeartbeatAndLogout(t *testing.T) {
	n, admin := loggedInAdmin(t)
	n.stallUpload()
	// Keep a real stream open across the one-minute idle interval.
	start := time.Now()
	for count := 0; count < 3; {
		check(t, n.ws.SetReadDeadline(time.Now().Add(30*time.Second)))
		frame, err := n.frames.ReadFrame()
		check(t, err)
		switch v := frame.(type) {
		case *http2.PingFrame:
			if v.IsAck() {
				t.Fatal("unsolicited ACK")
			}
			check(t, n.frames.WritePing(true, v.Data))
			count++
			t.Logf("HTTP/2 PING %d acknowledged after %s", count, time.Since(start).Round(time.Millisecond))
		case *http2.WindowUpdateFrame:
		default:
			t.Fatalf("unexpected frame %v", v)
		}
	}
	n.post("/me", fieldsMap{}, 200)
	n.post("/logout", fieldsMap{}, 200)
	n.expectReset()
	n.post("/me", fieldsMap{}, 403)
	n.login(admin)
	n.post("/me", fieldsMap{}, 200)
}

func TestLogoutDuringAvatarDecode(t *testing.T) {
	n, _ := loggedInAdmin(t)
	// Pause inside image.DecodeConfig without adding a hook to the server.
	// Only this malformed input matches. The PNG decoder rejects it on release.
	magic := "invalid-image-" + rand.Text()
	started, release := make(chan struct{}), make(chan struct{})
	defer close(release)
	image.RegisterFormat("blocked-test-input", magic, png.Decode, func(r io.Reader) (image.Config, error) {
		close(started)
		<-release
		return png.DecodeConfig(r)
	})
	n.headers("/profile/avatar/set", "", false)
	n.pending = n.stream
	check(t, n.frames.WriteData(n.stream, true, must(enc.Marshal(fieldsMap{"image": []byte(magic)}))))
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("avatar decoder was not reached")
	}
	check(t, n.ws.SetReadDeadline(time.Now().Add(3*time.Second)))
	n.post("/me", fieldsMap{}, 200)
	n.post("/logout", fieldsMap{}, 200)
	n.expectReset()
}

func TestConcurrentProofAndIntentAreSingleUse(t *testing.T) {
	n, admin := loggedInAdmin(t)
	n.post("/logout", fieldsMap{}, 200)
	race := func(path, intent string, body fieldsMap) {
		t.Helper()
		wire := must(enc.Marshal(body))
		for range 2 {
			n.headers(path, intent, false)
			check(t, n.frames.WriteData(n.stream, true, wire))
		}
		status := map[uint32]string{}
		ended := 0
		for ended < 2 {
			frame, err := n.frames.ReadFrame()
			check(t, err)
			switch v := frame.(type) {
			case *http2.MetaHeadersFrame:
				status[v.StreamID] = v.PseudoValue("status")
				if v.StreamEnded() {
					ended++
				}
			case *http2.DataFrame:
				if v.StreamEnded() {
					ended++
				}
			case *http2.WindowUpdateFrame:
			default:
				t.Fatalf("unexpected concurrent response %v", v)
			}
		}
		a, b := status[n.stream-2], status[n.stream]
		if !(a == "200" && b == "403" || a == "403" && b == "200") {
			t.Fatalf("%s replay responses %v", path, status)
		}
	}
	race("/login", "", fieldsMap{"mac": n.mac(admin, n.challenge("/login", admin))})
	body := fieldsMap{"open": false}
	race("/admin/registration", n.intent("/admin/registration", body), body)
	n.post("/me", fieldsMap{}, 200)
}

func TestLobbyDirectoryAndAttachmentCatalogStreams(t *testing.T) {
	f := startGateway(t)
	admin := &occupant{nativeTunnel: f.open(t, true), verified: make(map[string][]byte)}
	adminRoot := admin.c.OK(1)
	admin.d = rootDevice(admin.nativeTunnel, adminRoot, seed(92))
	req := admin.register(admin.d, "Robin")
	check(t, f.db.Bootstrap(t.Context(), f.instance.Site, req.ID, req.Fingerprint))
	admin.activate(admin.d, adminRoot)
	admin.login(admin.d)

	member := &occupant{nativeTunnel: f.open(t, true), verified: make(map[string][]byte)}
	memberRoot := member.c.OK(1)
	member.d = rootDevice(member.nativeTunnel, memberRoot, seed(94))
	mReq := member.register(member.d, "Alice")
	admin.admin("/admin/approve", fieldsMap{"request": mReq.ID, "fingerprint": mReq.Fingerprint})
	member.activate(member.d, memberRoot)
	member.login(member.d)

	// Non-admin users cannot read /admin/rooms, but can read /state and watch /events.
	member.post("/admin/rooms", fieldsMap{}, 403)
	var initial httpapi.LobbyState
	unpackInto(t, member.post("/state", fieldsMap{}, 200), &initial)
	if len(initial.Rooms) != 1 || initial.Rooms[0].RoomID != store.DefaultRoomID || initial.Rooms[0].MaxMembers != store.MaxRoomMembers || len(initial.Rooms[0].Members) != 0 || initial.Maintenance.Active {
		t.Fatalf("unexpected initial lobby state: %+v", initial)
	}

	lobbyCtx, stopLobby := context.WithCancel(t.Context())
	defer stopLobby()
	lobby, err := member.roundTrip(lobbyCtx, "/events", "", must(enc.Marshal(fieldsMap{})), 200)
	check(t, err)
	lobbyUpdates := make(chan httpapi.LobbyState, 16)
	lobbyClosed := make(chan struct{})
	go func() {
		defer close(lobbyClosed)
		defer lobby.Close()
		dec := cbor.NewDecoder(lobby)
		for {
			var st httpapi.LobbyState
			if err := dec.Decode(&st); err != nil {
				return
			}
			select {
			case lobbyUpdates <- st:
			case <-lobbyCtx.Done():
				return
			}
		}
	}()
	awaitLobby := func(match func(httpapi.LobbyState) bool, label string) httpapi.LobbyState {
		t.Helper()
		deadline := time.After(5 * time.Second)
		for {
			select {
			case st, ok := <-lobbyUpdates:
				if !ok {
					t.Fatalf("lobby stream closed before %s", label)
				}
				if match(st) {
					return st
				}
			case <-deadline:
				t.Fatalf("timed out waiting for %s", label)
			}
		}
	}
	awaitLobby(func(st httpapi.LobbyState) bool { return len(st.Rooms) == 1 }, "initial stream snapshot")
	var reset store.MemberProfile
	unpackInto(t, admin.admin("/admin/reset-name", fieldsMap{"account": member.d.account}), &reset)
	awaitLobby(func(st httpapi.LobbyState) bool {
		return bytes.Equal(st.Profile.ID, member.d.account) && st.Profile.DisplayName == reset.DisplayName &&
			st.Profile.ProfileRevision == reset.ProfileRevision
	}, "nickname reset outside a room")
	member.post("/profile/name", fieldsMap{"name": "Alice"}, 200)

	var created store.RoomConfig
	unpackInto(t, admin.admin("/admin/room/create", fieldsMap{"name": "设计组"}), &created)
	admin.admin("/admin/room/password", fieldsMap{"room": created.RoomID, "password": "secret-room-password"})
	awaitLobby(func(st httpapi.LobbyState) bool {
		return len(st.Rooms) == 2 && st.Rooms[1].RoomID == created.RoomID && st.Rooms[1].DisplayName == "设计组" && st.Rooms[1].PasswordRequired
	}, "created password room")

	admin.admin("/admin/maintenance", fieldsMap{"revision": int64(0), "minutes": 15})
	maint := awaitLobby(func(st httpapi.LobbyState) bool { return st.Maintenance.Active && st.Maintenance.Revision == 1 }, "maintenance active")
	admin.admin("/admin/maintenance", fieldsMap{"revision": maint.Maintenance.Revision, "minutes": 0})
	awaitLobby(func(st httpapi.LobbyState) bool { return !st.Maintenance.Active && st.Maintenance.Revision == 2 }, "maintenance cleared")

	// Check the ordinary viewer's wire response, including the absence of
	// extra fields that a permissive decoder would silently discard.
	locked := fieldsMap{"room": created.RoomID, "voice_profile": group.VoiceProfile, "password": "secret-room-password"}
	var reserved string
	unpackInto(t, admin.post("/room/reserve", locked, 200), &reserved)
	for _, op := range []string{"preflight", "reserve"} {
		admin.post("/room/"+op, fieldsMap{"room": created.RoomID, "voice_profile": group.VoiceProfile, "password": "wrong-password"}, 403)
	}
	awaitLobby(func(st httpapi.LobbyState) bool {
		return st.Rooms[0].WaitingCount == 0 && st.Rooms[1].WaitingCount == 1 && !st.Rooms[1].HasPlace && len(st.Rooms[1].Members) == 0
	}, "anonymous reservation in the password room")
	wire := member.post("/state", fieldsMap{}, 200)
	var outside httpapi.LobbyState
	check(t, httprequest.Decode(wire, &outside))
	if r := outside.Rooms[1]; r.WaitingCount != 1 || r.HasPlace || r.Members == nil || len(r.Members) != 0 {
		t.Fatal("expected only a count for someone else's reservation")
	}
	for _, private := range [][]byte{admin.d.account, admin.d.id, []byte("Robin"), []byte(reserved)} {
		if bytes.Contains(wire, private) {
			t.Fatal("lobby disclosed a waiting identity")
		}
	}
	member.post("/admin/room/kick", fieldsMap{"room": created.RoomID, "entry_id": reserved}, 403)
	var pending string
	unpackInto(t, member.post("/room/reserve", locked, 200), &pending)
	awaitLobby(func(st httpapi.LobbyState) bool {
		r := st.Rooms[1]
		return r.WaitingCount == 2 && r.HasPlace && len(r.Members) == 0
	}, "two reservations including mine")
	selected := fieldsMap{"room": created.RoomID, "entry_id": pending}
	admin.admin("/admin/room/kick", selected)
	member.post("/room/heartbeat", selected, 403)
	awaitLobby(func(st httpapi.LobbyState) bool {
		r := st.Rooms[1]
		return r.WaitingCount == 1 && !r.HasPlace && len(r.Members) == 0
	}, "admin removed only the selected reservation")
	admin.post("/room/leave", fieldsMap{"room": created.RoomID, "entry_id": reserved}, 200)
	awaitLobby(func(st httpapi.LobbyState) bool { return st.Rooms[1].WaitingCount == 0 }, "withdrawal released the place")

	// Enter the default room with both members and verify lobby occupancy + /files/events + /files/catalog.
	sas(t, admin, member)
	ps := []*occupant{admin, member}
	admin.reserveAndSubscribe()
	establish(t, ps[:1], "", 0)
	member.reserveAndSubscribe()
	var waiting httpapi.LobbyState
	unpackInto(t, member.post("/state", fieldsMap{}, 200), &waiting)
	if r := waiting.Rooms[0]; len(r.Members) != 1 || r.Members[0].EntryID != admin.entry || r.WaitingCount != 1 || !r.HasPlace {
		t.Fatal("expected the first admission and my reservation before cutover")
	}
	awaitLobby(func(st httpapi.LobbyState) bool {
		r := st.Rooms[0]
		return r.WaitingCount == 1 && r.HasPlace && len(r.Members) == 1 && r.Members[0].EntryID == admin.entry
	}, "own reservation in the default room")

	round, _ := eligibleAddition(t, ps, 1)
	awaitLobby(func(st httpapi.LobbyState) bool {
		people := st.Rooms[0].Members
		return st.Rooms[0].WaitingCount == 0 && st.Rooms[0].HasPlace && len(people) == 2 && slices.ContainsFunc(people, func(p store.RoomMember) bool {
			return bytes.Equal(p.Account, admin.d.account) && p.DisplayName == "Robin"
		}) && slices.ContainsFunc(people, func(p store.RoomMember) bool {
			return bytes.Equal(p.Account, member.d.account) && p.DisplayName == "Alice"
		})
	}, "two active room members in lobby")

	fileCtx, stopFiles := context.WithCancel(t.Context())
	defer stopFiles()
	files, err := member.roundTrip(fileCtx, "/files/events", "", must(enc.Marshal(fieldsMap{"room": "friends", "entry_id": member.entry})), 200)
	check(t, err)
	fileRevs := make(chan uint64, 16)
	go func() {
		defer files.Close()
		dec := cbor.NewDecoder(files)
		for {
			var ev struct {
				Revision uint64 `cbor:"revision"`
			}
			if err := dec.Decode(&ev); err != nil {
				return
			}
			select {
			case fileRevs <- ev.Revision:
			case <-fileCtx.Done():
				return
			}
		}
	}()
	awaitRev := func(after uint64) uint64 {
		t.Helper()
		deadline := time.After(5 * time.Second)
		for {
			select {
			case r := <-fileRevs:
				if r > after {
					return r
				}
			case <-deadline:
				t.Fatalf("timed out waiting for file revision > %d", after)
			}
		}
	}
	rev0 := awaitRev(0)

	const fileID = "abcdef0123456789abcdef0123456789"
	payload := bytes.Repeat([]byte{0x5a}, 64)
	digest := hex.EncodeToString(identity.Hash(payload))
	var grant ticket
	unpackInto(t, admin.post("/files/reserve", fieldsMap{"room": "friends", "entry_id": admin.entry, "id": fileID, "round": round, "size": len(payload), "sha384": digest}, 200), &grant)
	rev1 := awaitRev(rev0)

	putReq := must(http.NewRequestWithContext(t.Context(), "PUT", f.server.URL+"/v6/transfers/"+grant.Transfer+"/chunks/0", bytes.NewReader(payload)))
	putReq.Header.Set("Authorization", "Bearer "+grant.Token)
	putReq.Header.Set("Content-Type", "application/octet-stream")
	putResp := must(f.server.Client().Do(putReq))
	putResp.Body.Close()
	if putResp.StatusCode != 204 {
		t.Fatalf("PUT chunk returned %d", putResp.StatusCode)
	}
	rev2 := awaitRev(rev1)
	admin.post("/files/complete", fieldsMap{"room": "friends", "entry_id": admin.entry, "id": fileID}, 200)
	_ = awaitRev(rev2)

	type catalogResponse struct {
		Revision uint64             `cbor:"revision"`
		Files    []store.Attachment `cbor:"files"`
	}
	var senderCatalog, recipientCatalog catalogResponse
	unpackInto(t, admin.post("/files/catalog", fieldsMap{"room": "friends", "entry_id": admin.entry}, 200), &senderCatalog)
	unpackInto(t, member.post("/files/catalog", fieldsMap{"room": "friends", "entry_id": member.entry}, 200), &recipientCatalog)
	if len(senderCatalog.Files) != 1 || senderCatalog.Files[0].Delivery == nil || senderCatalog.Files[0].Delivery.Pending != 1 || senderCatalog.Files[0].Delivery.Received != 0 {
		t.Fatalf("unexpected sender catalog: %+v", senderCatalog)
	}
	if len(recipientCatalog.Files) != 1 || recipientCatalog.Files[0].Delivery != nil || recipientCatalog.Files[0].State != store.AttachmentCompleted {
		t.Fatalf("unexpected recipient catalog: %+v", recipientCatalog)
	}
	var stateView struct {
		File store.Attachment `cbor:"file"`
	}
	unpackInto(t, admin.post("/files/state", fieldsMap{"room": "friends", "entry_id": admin.entry, "id": fileID}, 200), &stateView)
	if stateView.File.Delivery == nil || stateView.File.Delivery.Pending != 1 {
		t.Fatalf("sender /files/state missing delivery summary: %+v", stateView.File)
	}

	member.post("/files/received", fieldsMap{"room": "friends", "entry_id": member.entry, "id": fileID, "sha384": digest}, 200)
	unpackInto(t, admin.post("/files/catalog", fieldsMap{"room": "friends", "entry_id": admin.entry, "id": fileID}, 200), &senderCatalog)
	if senderCatalog.Files[0].State != store.AttachmentDelivered || senderCatalog.Files[0].Delivery == nil || senderCatalog.Files[0].Delivery.Received != 1 || senderCatalog.Files[0].Delivery.Pending != 0 {
		t.Fatalf("unexpected delivered catalog: %+v", senderCatalog.Files[0])
	}

	// Leaving and logging out immediately terminates the lobby stream.
	member.stop()
	member.room("leave", 200)
	admin.stop()
	admin.room("leave", 200)
	member.post("/logout", fieldsMap{}, 200)
	for _, op := range []string{"preflight", "reserve"} {
		member.post("/room/"+op, fieldsMap{"room": "friends", "voice_profile": group.VoiceProfile}, 403)
	}
	select {
	case <-lobbyClosed:
	case <-time.After(3 * time.Second):
		t.Fatal("logout did not close /events")
	}
	if !strings.HasPrefix(created.RoomID, "room_") {
		t.Fatalf("unexpected room ID %q", created.RoomID)
	}
}
