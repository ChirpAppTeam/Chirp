//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"
)

// Exercise the same incremental reader, argument serialization and JSON
// accessors used by WinUI against an application with a real temporary site.
// Reverse the two inherited streams so Go's test runner can own the fixture.
func TestDesktopPipe(t *testing.T) {
	checks := os.Getenv("CHIRP_WINDOWS_CORE_CHECKS")
	if checks == "" {
		t.Skip("set CHIRP_WINDOWS_CORE_CHECKS to the built CoreChecks.dll")
	}
	if !filepath.IsAbs(checks) {
		t.Fatal("use an absolute CoreChecks.dll path")
	}
	g := gateway(t)
	first := activeApp(t, g, nil, "北海")
	invoke(t, first, "profile", arguments{Action: "avatar/set", Data: portraitPNG(t, 150)})
	invoke(t, first, "setLaunch", arguments{Enabled: true})
	invoke(t, first, "shutdown", arguments{})
	e := testApplication(t, g)
	e.dir = first.dir
	check(t, e.lock(t.Context()))

	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()
	var diagnostic bytes.Buffer
	app := exec.CommandContext(ctx, "dotnet", checks, "--protocol")
	app.Stderr = &diagnostic
	commands, err := app.StdoutPipe()
	check(t, err)
	replies, err := app.StdinPipe()
	check(t, err)
	check(t, app.Start())
	w := &writer{dst: replies, stop: cancel}
	e.notify = w.event
	e.serve(ctx, commands, w)
	_ = replies.Close()
	if err := app.Wait(); err != nil {
		t.Fatalf("C# protocol check: %v (%v)\n%s", err, ctx.Err(), diagnostic.String())
	}
	if e.l != nil || e.room.Load() != nil {
		t.Fatal("desktop closed with an active login or call")
	}
}
