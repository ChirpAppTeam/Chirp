//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"errors"
	"testing"
)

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
