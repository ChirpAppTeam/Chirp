package testv6

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/hex"
	"io"
	"slices"
	"strings"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func fileFields(p *occupant, id string) fieldsMap {
	return fieldsMap{"room": "friends", "entry_id": p.entry, "id": id}
}

// Previously delivered descriptors remain usable for that attachment.
// Neither an old descriptor nor a sealed but undelivered text can enter
// the new chat chain, even when the complete audience stayed the same.
func rejectOldContent(ps []*occupant, from *occupant, old, current string, packets ...[]byte) {
	for _, packet := range packets {
		from.action("chat", group.Request{Round: old, Data: packet}, 403)
		from.action("chat", group.Request{Round: current, Data: packet}, 400)
		for _, p := range ps {
			if p != from {
				p.c.Reject(59, packet)
			}
		}
	}
}

func fileTicket(t *testing.T, p *occupant, id, method string, index, want int) (g ticket) {
	t.Helper()
	q := fileFields(p, id)
	q["method"] = method
	if index != 0 {
		q["index"] = index
	}
	reply := p.post("/files/ticket", q, want)
	if want == 200 {
		unpackInto(t, reply, &g)
	}
	return
}

// Four authenticated records span two network chunks. Publish once and
// let the caller finish across a rotation or a change of audience.
func startFile(t *testing.T, f *gatewayFixture, ps []*occupant, a *occupant, round, id string) (fieldsMap, []byte, func()) {
	t.Helper()
	request := chunkRequest(t, f)
	const part = 256 << 10
	const chunk = store.AttachmentChunkBytes
	view := a.state()
	file := fileDescriptor{
		Version: 6, SID: f.instance.Site.SID[:], Session: view.Session, Room: "friends",
		Sender: a.entry, Roster: fileRoster(view.Members), ID: id, Name: "fixture.bin",
		MIME: "application/octet-stream", Size: 4 * part, Key: make([]byte, 32),
	}
	rand.Read(file.Key)
	gcm := must(cipher.NewGCM(must(aes.NewCipher(file.Key))))
	var sealed []byte
	for i := range 4 {
		sealed = gcm.Seal(sealed, fileNonce(i), bytes.Repeat([]byte{byte(i)}, part), file.aad(i))
	}
	file.Digest = identity.Hash(sealed)
	q := fileFields(a, id)
	q["round"], q["size"], q["sha384"] = round, len(sealed), hex.EncodeToString(file.Digest)
	var first ticket
	unpackInto(t, a.post("/files/reserve", q, 200), &first)
	body := must(enc.Marshal(file))
	wire := a.c.OK(58, body)
	recipients := make(map[*occupant]fileDescriptor)
	for p, opened := range deliverChat(t, ps, round, a, 1, body, wire) {
		recipients[p] = receivedDescriptor(t, opened, f.instance.Site.SID[:], p.state(), a.entry)
	}
	request(first, 0, "PUT", "", bytes.NewReader(sealed[:chunk]), 204).Body.Close()
	return q, wire, func() {
		request(fileTicket(t, a, id, "PUT", 1, 200), 1, "PUT", "", bytes.NewReader(sealed[chunk:]), 204).Body.Close()
		a.post("/files/complete", fileFields(a, id), 200)
		var report struct {
			File store.Attachment `cbor:"file"`
		}
		unpackInto(t, a.post("/files/state", fileFields(a, id), 200), &report)
		if got := report.File.Delivery; got == nil || got.Pending != len(ps)-1 || got.Skipped != 0 {
			t.Fatal("delivery changed the original audience")
		}
		for p, original := range recipients {
			var data []byte
			for i := range 2 {
				resp := request(fileTicket(t, p, id, "GET", i, 200), i, "GET", "", nil, 200)
				block, err := io.ReadAll(resp.Body)
				resp.Body.Close()
				check(t, err)
				data = append(data, block...)
			}
			equal(t, identity.Hash(data), original.Digest)
			open := must(cipher.NewGCM(must(aes.NewCipher(original.Key))))
			for i := range 4 {
				n := part + open.Overhead()
				plain, err := open.Open(nil, fileNonce(i), data[:n], original.aad(i))
				check(t, err)
				equal(t, plain, bytes.Repeat([]byte{byte(i)}, part))
				data = data[n:]
			}
		}
	}
}

// Keep an upload in progress across a normal, unanimously confirmed addition.
func TestContentAcrossAdmission(t *testing.T) {
	f := startGateway(t)
	all := enrollRoom(t, f, 4)
	// A and B have verified each other. C and D join without any SAS.
	sas(t, all[0], all[1])
	abc, d := all[:3:3], all[3]
	old, _ := admitInTurn(t, abc)
	a := abc[0]
	d.reserveAndSubscribe()
	chat(t, abc, old, 1, []byte("before admission"), false)

	waitingID := strings.Repeat("10", 16)
	_, _, whileWaiting := startFile(t, f, abc, a, old, waitingID)
	whileWaiting()
	d.post("/files/state", fileFields(d, waitingID), 404)
	fileTicket(t, d, waitingID, "GET", 0, 404)

	oldID, newID := strings.Repeat("12", 16), strings.Repeat("34", 16)
	retry, descriptor, finish := startFile(t, f, abc, a, old, oldID)

	d.post("/files/state", fileFields(d, oldID), 404)
	fileTicket(t, d, oldID, "GET", 0, 404)

	abcd := slices.Clone(all)
	state := selectAddition(t, abcd, 1)
	// Seal only after the last delivered chat. This spends the old chain
	// step even though the packet will miss the cutover.
	var late []byte
	current, _ := commitAddition(t, abcd, state, func() {
		late = a.c.OK(57, []byte("sealed before admission"))
	})

	a.post("/files/reserve", retry, 403)
	retry["round"] = current
	a.post("/files/reserve", retry, 409)
	finish()
	d.post("/files/state", fileFields(d, oldID), 404)
	fileTicket(t, d, oldID, "GET", 0, 404)
	receipt := fileFields(d, oldID)
	receipt["sha384"] = retry["sha384"]
	d.post("/files/received", receipt, 404)
	rejectOldContent(abcd, a, old, current, late, descriptor)
	chat(t, abcd, current, slices.Index(abcd, a), []byte("after admission"), false)
	chat(t, abcd, current, slices.Index(abcd, d), []byte("reply"), false)
	_, _, complete := startFile(t, f, abcd, a, current, newID)
	complete()
	var catalog struct {
		Files []store.Attachment `cbor:"files"`
	}
	unpackInto(t, d.post("/files/catalog", fieldsMap{"room": "friends", "entry_id": d.entry}, 200), &catalog)
	if len(catalog.Files) != 1 || catalog.Files[0].ID != newID {
		t.Fatal("new admission must see only the new file")
	}
}
