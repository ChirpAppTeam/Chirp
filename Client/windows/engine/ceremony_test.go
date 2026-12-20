//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"errors"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
)

// Exercise the same event transitions as serve(). In particular, the first
// side can confirm while the second side still has the comparison on screen.
func advanceSAS(t *testing.T, e *application, from string, success bool) obj {
	t.Helper()
	c := e.sas
	if c == nil || c.stage != from {
		t.Fatalf("unexpected ceremony, expected %s", from)
	}
	select {
	case outcome := <-c.done:
		e.nextSAS(outcome)
		if success != (outcome.err == nil) {
			t.Fatalf("unexpected %s result for %s: %v", from, c.x.purpose, outcome.err)
		}
		return outcome.value
	case <-time.After(8 * time.Second):
		t.Fatalf("%s stalled in %s", c.x.purpose, from)
	}
	return nil
}
func compareBoth(t *testing.T, x, y *application) obj {
	t.Helper()
	for _, a := range []*application{x, y} {
		advanceSAS(t, a, "exchanging", true)
	}
	if x.sas.stage != "compare" || y.sas.stage != "compare" || x.sas.x.code != y.sas.x.code || len(x.sas.x.code) != 14 {
		t.Fatal("wrong comparison")
	}
	for _, a := range []*application{x, y} {
		v := a.sas.x
		args := arguments{ID: hx(v.id), Code: "0000", Label: "朋友", Replace: v.replacing}
		if v.room != nil {
			args.Verification = v.room.token
		}
		if !errors.Is(a.confirmSAS(args), changed) {
			t.Fatal("mismatch did not stop confirmation")
		}
		args.Code = v.code
		args.Replace = "stale"
		if !errors.Is(a.confirmSAS(args), changed) {
			t.Fatal("stale replacement")
		}
		args.Replace = v.replacing
		if v.purpose == "friend" {
			invalid := args
			invalid.Label = "\u200d"
			if !errors.Is(a.confirmSAS(invalid), failure("INVALID_LABEL")) {
				t.Fatal("invisible label")
			}
		}
		invoke(t, a, "confirmSAS", args)
		if a.confirmSAS(args) == nil {
			t.Fatal("duplicate confirmation")
		}
		if a == x {
			select {
			case out := <-a.sas.done:
				a.nextSAS(out)
				t.Fatalf("committed before both confirmations: %v", out.err)
			case <-time.After(125 * time.Millisecond):
			}
		}
	}
	var issued obj
	for _, a := range []*application{y, x} {
		purpose := a.sas.x.purpose
		result := advanceSAS(t, a, "confirming", true)
		if purpose == "issuer" {
			issued = result
		} else if result != nil {
			t.Fatal("unexpected device receipt")
		}
		if a.sas != nil {
			t.Fatal("completed SAS retained")
		}
	}
	return issued
}

func TestVerificationCommands(t *testing.T) {
	f := gateway(t)
	a := activeApp(t, f, nil, "Alto")
	b := activeApp(t, f, a.l, "Breeze")
	peer := b.l.own
	outside := arguments{Action: "friend", Account: hx(peer.Account), Device: hx(peer.ID), Fingerprint: hx(peer.fingerprint())}
	if _, err := a.startSAS(t.Context(), outside); !errors.Is(err, verificationEnded) || a.sas != nil {
		t.Fatal("opened a comparison outside a room", err)
	}
	link := f.s.link("verify", map[string][]string{"account": {b64(peer.Account)}, "device": {b64(peer.ID)}, "fingerprint": {b64(peer.fingerprint())}})
	if _, err := a.command(t.Context(), command{1, "inspectPeer", arguments{Link: link}}); err == nil {
		t.Fatal("accepted an out-of-room verification link")
	}
	join := func(app *application) *sasMember {
		invoke(t, app, "enter", previewRoom(t, app, "friends", ""))
		return &sasMember{roomTest: &roomTest{admission: app.room.Load()}, app: app}
	}
	ar := join(a)
	ar.liveRound(t, 1)
	br := join(b)
	if br.liveRound(t, 2) != ar.liveRound(t, 2) || len(a.l.auth.Load().friends)+len(b.l.auth.Load().friends) != 0 {
		t.Fatal("first contact required or produced a friendship")
	}
	invite := func(action string) arguments {
		started := invoke(t, a, "startSAS", ar.target(t, br))
		request := br.target(t, ar)
		request.Action, request.ID = action, started["id"].(string)
		return request
	}
	request := invite("decline")
	swapped := request
	swapped.Device = hx(id())
	if _, err := b.startSAS(t.Context(), swapped); err == nil {
		t.Fatal("stale target")
	}
	invoke(t, b, "startSAS", request)
	advanceSAS(t, a, "exchanging", false)
	request = invite("accept")
	invoke(t, b, "startSAS", request)
	advanceSAS(t, a, "exchanging", true)
	advanceSAS(t, b, "exchanging", true)
	invoke(t, b, "cancelSAS", arguments{ID: request.ID})
	advanceSAS(t, a, "compare", false)
	if len(a.l.auth.Load().friends)+len(b.l.auth.Load().friends) != 0 {
		t.Fatal("cancellation persisted trust")
	}

	request = invite("accept")
	invoke(t, b, "startSAS", request)
	compareBoth(t, a, b)
	if br.liveRound(t, 2) != ar.liveRound(t, 2) {
		t.Fatal("mismatched admission")
	}
	for _, v := range []*application{a, b} {
		if len(v.l.auth.Load().friends) != 1 {
			t.Fatal("missing trust")
		}
	}
	edit := arguments{Action: "rename", Label: "新备注", Previous: "朋友", Account: outside.Account, Device: outside.Device, Fingerprint: outside.Fingerprint}
	invoke(t, a, "friend", edit)
	if a.l.changeFriend(t.Context(), edit) == nil {
		t.Fatal("stale edit persisted")
	}
	edit.Action = "remove"
	edit.Previous = edit.Label
	invoke(t, a, "friend", edit)
	if len(a.l.auth.Load().friends) != 0 || len(b.l.auth.Load().friends) != 1 || ar.liveRound(t, 2) != br.liveRound(t, 2) {
		t.Fatal("removal affected the room or the other user's trust")
	}
}
func TestCrossedAndBusyVerification(t *testing.T) {
	f := gateway(t)
	a, _ := f.register(t, "Alto", nil)
	b, _ := f.register(t, "Breeze", a)
	c, _ := f.register(t, "Cedar", a)
	x, y := sasPair(t, a, b)
	z := sasClient(t, enterTest(t, c))
	for _, p := range []*sasMember{x, y, z} {
		p.liveRound(t, 3)
	}
	offer := invoke(t, x.app, "startSAS", x.target(t, y))
	other := invoke(t, z.app, "startSAS", z.target(t, x))
	if other["busy"] != true || other["incoming"] != nil || z.app.sas != nil {
		t.Fatal("a busy peer was mistaken for a crossed invitation")
	}
	invite := y.target(t, x)
	review := invoke(t, y.app, "startSAS", invite)
	incoming, ok := review["incoming"].(obj)
	if !ok || incoming["id"] != offer["id"] || incoming["account"] != invite.Account ||
		incoming["device"] != hx(a.own.ID) || incoming["fingerprint"] != hx(a.own.fingerprint()) || y.app.sas != nil {
		t.Fatal("wrong sender or crossed invitation joined without confirmation")
	}
	invoke(t, x.app, "cancelSAS", arguments{ID: offer["id"].(string)})
	retry := invoke(t, z.app, "startSAS", z.target(t, x))
	if retry["account"] != invite.Account || retry["id"] == offer["id"] {
		t.Fatal("retry did not create a new invitation")
	}
	invoke(t, z.app, "cancelSAS", arguments{ID: retry["id"].(string)})
}
func TestDeviceCommands(t *testing.T) {
	f := gateway(t)
	a := activeApp(t, f, nil, "Alto")
	b := testApplication(t, f)
	site := invoke(t, b, "inspect", arguments{Link: authorization.Invite(f.keys.Instance)})
	invoke(t, b, "connect", arguments{Scope: site["scope"].(string)})
	start := invoke(t, b, "startSAS", arguments{Action: "candidate"})
	link := start["qr"].(string)
	peer := invoke(t, a, "inspectPeer", arguments{Link: link})
	if peer["purpose"] != "issuer" || peer["fingerprint"] != start["fingerprint"] {
		t.Fatal("wrong device to authorize")
	}
	invoke(t, a, "startSAS", arguments{Action: "issuer", Link: link})
	issued := compareBoth(t, b, a)
	state := b.v.snapshot()
	account := state.Accounts[f.s.slot(a.l.own.Account)]
	if account == nil || account.Active != nil || account.Pending == nil || !bytes.Equal(account.Pending.Sync, a.l.own.Sync) || len(state.Pickup) != 0 {
		t.Fatal("paired identity not staged correctly")
	}
	pending := account.Pending
	if issued["id"] != hx(pending.ID) || issued["fingerprint"] != hx(pending.fingerprint()) {
		t.Fatal("issuer did not receive the paired device identity")
	}
	reminder := b.state()["pairAttempt"].(obj)
	if reminder["saved"] != true || reminder["device"] != hx(pending.ID) || reminder["fingerprint"] != hx(pending.fingerprint()) {
		t.Fatal("paired identity was not linked to its reminder")
	}
	invoke(t, b, "login", arguments{Account: hx(pending.Account), Device: hx(pending.ID), Fingerprint: hx(pending.fingerprint())})
	if b.l == nil || !bytes.Equal(b.l.own.ID, pending.ID) || b.state()["pairAttempt"] != nil {
		t.Fatal("wrong identity after pickup")
	}
}

func TestInterruptedCandidate(t *testing.T) {
	f := gateway(t)
	a := activeApp(t, f, nil, "岛")
	b := testApplication(t, f)
	site := invoke(t, b, "inspect", arguments{Link: authorization.Invite(f.keys.Instance)})
	connect := arguments{Scope: site["scope"].(string)}
	invoke(t, b, "connect", connect)
	start := invoke(t, b, "startSAS", arguments{Action: "candidate"})
	invoke(t, a, "startSAS", arguments{Action: "issuer", Link: start["qr"].(string)})
	advanceSAS(t, a, "exchanging", true)
	advanceSAS(t, b, "exchanging", true)
	x := b.sas.x
	expected := arguments{Account: hx(a.l.own.Account), Device: hx(x.device)}
	invoke(t, b, "confirmSAS", arguments{ID: hx(x.id), Code: x.code})
	deadline := time.Now().Add(3 * time.Second)
	for b.state()["pairAttempt"] == nil {
		if time.Now().After(deadline) {
			t.Fatal("no reminder before issuer reply")
		}
		time.Sleep(time.Millisecond * 5)
	}
	invoke(t, b, "cancelSAS", arguments{ID: hx(x.id)})
	invoke(t, b, "lock", arguments{})
	status := invoke(t, b, "connect", connect)
	row := status["pairAttempt"].(obj)
	if row["saved"] == true || status["pickup"] == true || row["account"] != expected.Account || row["device"] != expected.Device {
		t.Fatal("interrupted candidate confused with an issued identity")
	}
	if _, err := b.startSAS(t.Context(), arguments{Action: "candidate"}); !errors.Is(err, failure("PICKUP_PENDING")) {
		t.Fatal("new pairing overwrote an unresolved attempt", err)
	}
	if _, err := b.command(t.Context(), command{1, "dismissPairing", arguments{Account: expected.Account, Device: hx(id())}}); !errors.Is(err, changed) {
		t.Fatal("dismissed a different reminder", err)
	}
	if invoke(t, b, "dismissPairing", expected)["pairAttempt"] != nil {
		t.Fatal("could not clear reminder")
	}
}

func TestWaitingVerificationTokenRejected(t *testing.T) {
	f := gateway(t)
	a := activeApp(t, f, nil, "山")
	b := activeApp(t, f, a.l, "溪")
	join := func(app *application) *roomTest {
		invoke(t, app, "enter", previewRoom(t, app, "friends", ""))
		return &roomTest{admission: app.room.Load()}
	}
	ar := join(a)
	ar.liveRound(t, 1)
	br := join(b)
	br.liveRound(t, 2)
	peer := b.l.own
	request := arguments{Action: "friend", Account: hx(peer.Account), Device: hx(peer.ID), Fingerprint: hx(peer.fingerprint()), Verification: hx(digest(array(br.entry, ar.entry)))}
	reject := func() {
		if _, err := a.startSAS(t.Context(), request); !errors.Is(err, failure("VERIFICATION_ENDED")) || a.sas != nil {
			t.Fatal("retired waiting token opened a general invitation", err)
		}
	}
	reject()
	invoke(t, b, "leave", arguments{Entry: br.entry})
	ar.liveRound(t, 1)
	next := join(b)
	next.liveRound(t, 2)
	if next.entry == br.entry || len(a.l.auth.Load().friends)+len(b.l.auth.Load().friends) != 0 {
		t.Fatal("replacement place inherited an action or verification")
	}
	reject()
}
