//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"errors"
	"image"
	"image/color"
	"image/png"
	"testing"
)

func portraitPNG(t *testing.T, red byte) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, 240, 240))
	img.SetRGBA(0, 0, color.RGBA{R: red, A: 255})
	var data bytes.Buffer
	check(t, png.Encode(&data, img))
	return data.Bytes()
}

func TestSavedPortrait(t *testing.T) {
	g := gateway(t)
	a := activeApp(t, g, nil, "海星")
	peer := activeApp(t, g, a.l, "海豚")
	photo := portraitPNG(t, 10)
	invoke(t, a, "profile", arguments{Action: "avatar/set", Data: photo})
	invoke(t, a, "profile", arguments{Action: "name", Name: "海鸥"})
	check(t, peer.l.readProfiles(t.Context()))
	profile := peer.l.profile(hx(a.l.own.Account))
	fromServer := invoke(t, peer, "avatar", arguments{Account: hx(profile.ID), Revision: profile.AvatarRevision})
	if profile.DisplayName != "海鸥" || !bytes.Equal(fromServer["data"].([]byte), photo) {
		t.Fatal("another account did not receive the updated profile")
	}
	if invoke(t, peer, "logout", arguments{})["lastLogin"].(obj)["savedAvatar"] != nil {
		t.Fatal("cached another user's picture as our own")
	}

	restart := func(want []byte) arguments {
		t.Helper()
		invoke(t, a, "shutdown", arguments{})
		next := testApplication(t, g)
		next.dir = a.dir
		check(t, next.lock(t.Context()))
		a = next
		state := invoke(t, a, "state", arguments{})
		row := state["lastLogin"].(obj)
		got, _ := row["savedAvatar"].([]byte)
		if state["restore"] != false || a.t != nil || row["name"] != "海鸥" || !bytes.Equal(got, want) {
			t.Fatalf("offline sign-in page: name %v, picture %d bytes, want %d", row["name"], len(got), len(want))
		}
		return arguments{Scope: row["scope"].(string), Account: row["account"].(string), Device: row["id"].(string), Fingerprint: row["fingerprint"].(string)}
	}
	selection := restart(photo)
	choices := invoke(t, a, "connect", selection)["accounts"].([]obj)
	if len(choices) != 1 || !bytes.Equal(choices[0]["savedAvatar"].([]byte), photo) {
		t.Fatal("selected local account lost its picture")
	}
	invoke(t, a, "disconnect", arguments{})
	invoke(t, a, "resumeSaved", selection)
	replacement := portraitPNG(t, 80)
	// The Windows encoder and the service can produce different PNGs for
	// identical pixels. Save the preview even if we exit before downloading.
	img, err := png.Decode(bytes.NewReader(replacement))
	check(t, err)
	var buf bytes.Buffer
	encoder := png.Encoder{CompressionLevel: png.NoCompression}
	check(t, encoder.Encode(&buf, img))
	upload := bytes.Clone(buf.Bytes())
	updated := invoke(t, a, "profile", arguments{Action: "avatar/set", Data: upload})
	clear(upload) // The control pipe wipes command arguments after sending the reply.
	selection = restart(buf.Bytes())
	invoke(t, a, "resumeSaved", selection)
	invoke(t, a, "avatar", arguments{Account: selection.Account, Revision: updated["avatar"].(string)})
	selection = restart(replacement)

	// An older client saved only the launch choice. Loading the signed-in
	// account's verified portrait should populate the missing preview.
	check(t, a.v.update(func(db *database) error {
		db.Launch = &launchChoice{Slot: db.Launch.Slot, Device: db.Launch.Device}
		return nil
	}))
	selection = restart(nil)
	invoke(t, a, "resumeSaved", selection)
	invoke(t, a, "avatar", arguments{Account: selection.Account, Revision: updated["avatar"].(string)})
	selection = restart(replacement)
	invoke(t, a, "resumeSaved", selection)
	invoke(t, a, "profile", arguments{Action: "avatar/delete"})
	restart(nil)
}

func TestColdLaunch(t *testing.T) {
	g := gateway(t)
	a := activeApp(t, g, nil, "Cold launch")
	ctx := t.Context()
	if v := invoke(t, a, "state", arguments{}); v["restore"] != false {
		t.Fatal("login ignored the disabled automatic sign-in choice")
	}
	invoke(t, a, "setLaunch", arguments{Enabled: true})

	// A clean exit releases the server login. Restart with only the
	// encrypted store. Never write a continuity marker to the profile.
	invoke(t, a, "shutdown", arguments{})
	launch := func() (*application, arguments) {
		t.Helper()
		e := testApplication(t, g)
		e.dir = a.dir
		check(t, e.lock(ctx))
		state := invoke(t, e, "state", arguments{})
		row, ok := state["lastLogin"].(obj)
		if !ok || state["me"] != nil || state["site"] != nil {
			t.Fatal("lost saved selection")
		}
		return e, arguments{Enabled: true, Scope: row["scope"].(string), Account: row["account"].(string), Device: row["id"].(string), Fingerprint: row["fingerprint"].(string)}
	}
	next, q := launch()
	wrong := q
	wrong.Fingerprint = hx(digest(id()))
	if _, err := next.command(ctx, command{1, "resumeSaved", wrong}); !errors.Is(err, changed) || next.t != nil {
		t.Fatal("substituted selection", err)
	}
	result := invoke(t, next, "resumeSaved", q)
	if result["me"] == nil || next.room.Load() != nil || !next.l.automatic || result["restore"] != true {
		t.Fatal("unexpected resumed state")
	}

	// Simulate a different desktop with the same saved identity while the
	// owner is online. It must never replace that active login on launch.
	other, q2 := launch()
	if _, err := other.command(ctx, command{1, "resumeSaved", q2}); !errors.Is(err, denied) || other.l != nil || other.site != nil {
		t.Fatal("displaced an active desktop", err)
	}
	if _, err := other.command(ctx, command{2, "resumeSaved", q2}); !errors.Is(err, changed) {
		t.Fatal("repeated automatic attempt", err)
	}
	check(t, next.l.refresh(ctx))
	invoke(t, next, "logout", arguments{})
	signedOut, manual := launch()
	if _, err := signedOut.command(ctx, command{1, "resumeSaved", manual}); !errors.Is(err, changed) {
		t.Fatal("signed back in after explicit logout", err)
	}
	manual.Enabled = false
	invoke(t, signedOut, "resumeSaved", manual)
	if signedOut.l == nil || signedOut.state()["restore"] != false {
		t.Fatal("manual continuation changed preference")
	}
	invoke(t, signedOut, "setLaunch", arguments{Enabled: true})
	invoke(t, signedOut, "shutdown", arguments{})
	interrupted, args := launch()
	_ = invoke(t, interrupted, "inspect", arguments{Link: g.s.link("connect", map[string][]string{"v": {"6"}, "root": {b64(g.s.Pin)}})})
	if _, err := interrupted.command(ctx, command{1, "resumeSaved", args}); !errors.Is(err, changed) {
		t.Fatal("a new external code resumed the saved profile", err)
	}
}
