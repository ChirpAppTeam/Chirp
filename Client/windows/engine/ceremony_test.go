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
func compareBoth(t *testing.T, x, y *application) {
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
	for _, a := range []*application{y, x} {
		advanceSAS(t, a, "confirming", true)
		if a.sas != nil {
			t.Fatal("completed SAS retained")
		}
	}
}

func TestVerificationCommands(t *testing.T) {
	f := gateway(t)
	a := activeApp(t, f, nil, "Alto")
	b := activeApp(t, f, a.l, "Breeze")
	self := func(a *application) friend {
		return friend{Account: a.l.own.Account, ID: a.l.own.ID, Hash: a.l.own.fingerprint()}
	}
	invite := func(action string) arguments {
		started := invoke(t, a, "startSAS", arguments{Action: "friend", Link: self(b).link(f.s)})
		peer := self(a)
		return arguments{Action: action, Account: hx(peer.Account), Device: hx(peer.ID), Fingerprint: hx(peer.Hash), ID: started["id"].(string)}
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

	join := func(a *application) *roomTest {
		invoke(t, a, "enter", previewRoom(t, a, "friends", ""))
		return &roomTest{admission: a.room.Load()}
	}
	ar := join(a)
	ar.liveRound(t, 1)
	br := join(b)
	br.wait(t, func(v obj) bool { return v["status"] == "verification" })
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
	peer := self(b)
	edit := arguments{Action: "rename", Label: "新备注", Previous: "朋友", Account: hx(peer.Account), Device: hx(peer.ID), Fingerprint: hx(peer.Hash)}
	invoke(t, a, "friend", edit)
	if a.l.changeFriend(t.Context(), edit) == nil {
		t.Fatal("stale edit persisted")
	}
	edit.Action = "remove"
	edit.Previous = edit.Label
	invoke(t, a, "friend", edit)
	if ar.viewData()["ready"] == true {
		t.Fatal("permission survived removal")
	}
	select {
	case <-ar.ctx.Done():
	case <-time.After(3 * time.Second):
		t.Fatal("room did not stop after lost trust")
	}
}
func TestCrossedAndBusyVerification(t *testing.T) {
	f := gateway(t)
	a := activeApp(t, f, nil, "Alto")
	b := activeApp(t, f, a.l, "Breeze")
	c := activeApp(t, f, a.l, "Cedar")
	offer := invoke(t, a, "startSAS", arguments{Action: "friend", Account: hx(b.l.own.Account)})
	invite := arguments{Action: "friend", Account: hx(a.l.own.Account)}
	other := invoke(t, c, "startSAS", invite)
	if other["conflict"] != 0 || other["incoming"] != nil || c.sas != nil {
		t.Fatal("a busy peer was mistaken for a crossed invitation")
	}
	review := invoke(t, b, "startSAS", invite)
	incoming, ok := review["incoming"].(obj)
	if !ok || incoming["id"] != offer["id"] || incoming["account"] != invite.Account ||
		incoming["device"] != hx(a.l.own.ID) || incoming["fingerprint"] != hx(a.l.own.fingerprint()) || b.sas != nil {
		t.Fatal("wrong sender or crossed invitation joined without confirmation")
	}
	invoke(t, a, "cancelSAS", arguments{ID: offer["id"].(string)})
	retry := invoke(t, c, "startSAS", invite)
	if retry["account"] != invite.Account || retry["id"] == offer["id"] {
		t.Fatal("retry did not create a new invitation")
	}
	invoke(t, c, "cancelSAS", arguments{ID: retry["id"].(string)})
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
	compareBoth(t, b, a)
	state := b.v.snapshot()
	account := state.Accounts[f.s.slot(a.l.own.Account)]
	if account == nil || account.Active != nil || account.Pending == nil || !bytes.Equal(account.Pending.Sync, a.l.own.Sync) || len(state.Pickup) != 0 {
		t.Fatal("paired identity not staged correctly")
	}
	pending := account.Pending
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

func TestWaitingVerificationStopsWhenPeerLeaves(t *testing.T) {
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
	br.wait(t, func(v obj) bool { return v["status"] == "verification" })
	peer := friend{Account: b.l.own.Account, ID: b.l.own.ID, Hash: b.l.own.fingerprint()}
	view := ar.wait(t, func(v obj) bool { return ar.verificationTarget(peer) != nil && len(v["waiting"].([]obj)) == 1 })
	row := view["waiting"].([]obj)[0]
	if row["confirmed"] == true || row["name"] != "" || row["avatar"] != "" || row["label"] != "" {
		t.Fatal("directory information presented as a confirmed room identity")
	}
	token := row["verification"].(string)
	request := arguments{Action: "friend", Account: hx(peer.Account), Device: hx(peer.ID), Fingerprint: hx(peer.Hash), Verification: token}
	start := invoke(t, a, "startSAS", request)
	joined := invoke(t, b, "startSAS", arguments{Action: "accept", ID: start["id"].(string), Account: hx(a.l.own.Account), Device: hx(a.l.own.ID), Fingerprint: hx(a.l.own.fingerprint())})
	if start["account"] != request.Account || start["verification"] != token || start["accepted"] != false ||
		joined["account"] != hx(a.l.own.Account) || joined["accepted"] != true || joined["id"] != start["id"] ||
		b.sas.x.room == nil || joined["verification"] != b.sas.x.room.token() || joined["entry"] != br.entry {
		t.Fatal("wrong identity, invitation or waiting request in verification progress")
	}
	advanceSAS(t, a, "exchanging", true)
	advanceSAS(t, b, "exchanging", true)
	if a.sas.x.room == nil || b.sas.x.room == nil {
		t.Fatal("invitation lost its associated room")
	}
	invoke(t, b, "leave", arguments{Entry: br.entry})
	ar.wait(t, func(v obj) bool { return len(v["waiting"].([]obj)) == 0 })
	a.tick(t.Context())
	b.tick(t.Context())
	if a.sas != nil || b.sas != nil || len(a.l.auth.Load().friends) != 0 || len(b.l.auth.Load().friends) != 0 {
		t.Fatal("verification survived departure")
	}
	br = join(b)
	br.wait(t, func(v obj) bool { return v["status"] == "verification" })
	ar.wait(t, func(v obj) bool { return ar.verificationTarget(peer) != nil })
	if _, err := a.startSAS(t.Context(), request); !errors.Is(err, failure("VERIFICATION_ENDED")) {
		t.Fatal("reused an old room action", err)
	}
	if ar.verificationTarget(peer).token() == token {
		t.Fatal("replacement place inherited token")
	}
}
