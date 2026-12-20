package main

import (
	"bufio"
	"bytes"
	"context"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"testing"
	"time"
)

// Use QueryInterruptTimePrecise on both sides of the pipe. The real admission and
// its switch timer run throughout, including while the desktop is reading.
func TestDesktopWarningPipe(t *testing.T) {
	checks := os.Getenv("CHIRP_WINDOWS_CORE_CHECKS")
	if checks == "" {
		t.Skip("set CHIRP_WINDOWS_CORE_CHECKS to the built CoreChecks.dll")
	}
	f := gateway(t)
	a, _ := f.register(t, "Blue", nil)
	b, _ := f.register(t, "Green", a)
	c, _ := f.register(t, "Yellow", a)
	verifyFriends(t, a, b)
	x := enterTest(t, a)
	x.liveRound(t, 1)
	y := enterTest(t, b)
	old := x.liveRound(t, 2)
	y.liveRound(t, 2)
	check(t, x.intent(old, "mute", false))

	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	app := exec.CommandContext(ctx, "dotnet", checks, "--warning")
	var timing bytes.Buffer
	app.Stderr = &timing
	output, err := app.StdoutPipe()
	check(t, err)
	input, err := app.StdinPipe()
	check(t, err)
	defer input.Close()
	check(t, app.Start())
	defer func() {
		if app.ProcessState == nil {
			cancel()
			_ = app.Wait()
		}
	}()
	w := &writer{dst: input, stop: cancel}
	read := bufio.NewScanner(output)
	w.event("room", x.viewData())
	if !read.Scan() || read.Text() != "ready" {
		t.Fatal("desktop did not prepare audio")
	}
	z := enterTest(t, c)
	next := x.liveRound(t, 3)
	change := x.expectChange(t, 1, "verified", "limited", 1, 3)
	x.gate.Lock()
	sent := x.security.waitUntil - 300
	x.gate.Unlock()
	w.event("room", x.viewData())
	w.event("securityChanged", change)
	if x.sealVoice(next, []byte{0xf8, 0xff, 0xfe}, func([]byte) { t.Error("held frame released") }) {
		t.Fatal("no barrier")
	}
	if !read.Scan() {
		t.Fatal("missing audio acknowledgement")
	}
	cmd, err := decodeCommand(read.Bytes())
	check(t, err)
	if cmd.Op != "securityAudioAck" || cmd.Args.Result != "started" {
		t.Fatal("wrong audio acknowledgement")
	}
	e := &application{}
	e.room.Store(x.admission)
	handled, err := e.immediate(cmd)
	ack := ticks()
	check(t, err)
	if !handled {
		t.Fatal("delayed acknowledgement")
	}
	w.answer(cmd.ID, nil, nil)
	var packet []byte
	var first int64
	if !x.sealVoice(next, []byte{0xf8, 0xff, 0xfe}, func(wire []byte) {
		first = ticks()
		packet = bytes.Clone(wire)
	}) {
		t.Fatal("missing first live frame")
	}
	if read.Scan() {
		t.Fatal("duplicate acknowledgement")
	}
	check(t, app.Wait())
	mixed, err := strconv.ParseInt(strings.TrimSpace(timing.String()), 10, 64)
	check(t, err)
	t.Logf("securityChanged +0 ms, first PCM +%d ms, started +%d ms, first protected frame +%d ms", mixed-sent, ack-sent, first-sent)
	if mixed < sent || ack < mixed || ack-sent >= 300 || first < ack {
		t.Fatal("warning and frame out of order")
	}
	z.liveRound(t, 3)
	if !z.openVoice(x.entry, "audio/opus", packet, func() bool { return true }, func(d voiceDelivery, data []byte) {
		group := d.source
		if group != next || !bytes.Equal(data, []byte{0xf8, 0xff, 0xfe}) {
			t.Fatal("local alert changed uplink silence")
		}
	}) {
		t.Fatal("new member could not authenticate first frame")
	}
	z.noChange(t)
}
