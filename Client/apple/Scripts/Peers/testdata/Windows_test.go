//go:build darwin && cgo && chirp_native

// Compiled as a temporary test overlay in Client/windows/engine. No changes
// to the engine, Windows vault or server are needed.
package main

import (
	"bytes"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestApplePeers(t *testing.T) {
	root := os.Getenv("CHIRP_TEST_TRIO")
	if root == "" {
		t.Skip()
	}
	path := func(name string) string { return filepath.Join(root, name) }
	put := func(name string, data []byte) {
		t.Helper()
		check(t, os.WriteFile(path(name+".tmp"), data, 0600))
		check(t, os.Rename(path(name+".tmp"), path(name)))
	}
	get := func(name string) []byte {
		t.Helper()
		limit := time.Now().Add(90 * time.Second)
		for {
			b, e := os.ReadFile(path(name))
			if e == nil {
				return b
			}
			if !os.IsNotExist(e) || time.Now().After(limit) {
				t.Fatalf("waiting for %s", name)
			}
			time.Sleep(15 * time.Millisecond)
		}
	}
	clients := []string{"apple", "android"}
	sync := func(stage string) {
		t.Helper()
		put(stage+"-windows", nil)
		for _, name := range clients {
			get(stage + "-" + name)
		}
	}
	f := gateway(t)
	user, _ := f.register(t, "Pine", nil)
	put("anchor.der", f.server.Certificate().Raw)
	put("invite", []byte(authorization.Invite(f.keys.Instance)))
	for _, name := range clients {
		fields := bytes.Fields(get("request-" + name))
		if len(fields) != 2 || len(fields[0]) != 64 || len(fields[1]) != 96 {
			t.Fatal("invalid enrollment receipt")
		}
		f.approve(t, user, store.Request{ID: string(fields[0]), Fingerprint: string(fields[1])})
		put("approved-"+name, nil)
	}
	sync("signed")
	user.watch(func(string, any) {})
	p := sasClient(t, enterTest(t, user))
	p.liveRound(t, 1)
	put("entry-windows", []byte(p.entry))
	entries := map[string]string{}
	for _, name := range clients {
		entries[name] = string(get("entry-" + name))
	}
	round := p.liveRound(t, 3)
	p.expectSecurity(t, "limited", 0, 3)
	check(t, p.intent(round, "mute", false))
	sync("active")
	t.Log("admitted with two unverified peers")
	exchange := func(stage string) {
		t.Helper()
		round = p.liveRound(t, 3)
		text := "hello-" + stage + "-windows"
		check(t, p.sendMessage(t.Context(), round, chatText, []byte(text)))
		received := map[string]bool{}
		for range 3 {
			select {
			case msg := <-p.chat:
				if len(msg["audience"].([]obj)) != 2 {
					t.Fatal("chat audience")
				}
				received[msg["text"].(string)] = true
			case <-time.After(8 * time.Second):
				t.Fatal("chat timeout")
			}
		}
		for _, n := range []string{"apple", "android", "windows"} {
			if !received["hello-"+stage+"-"+n] {
				t.Fatal("missing chat from " + n)
			}
		}
		opus := []byte{0xf8, 0xff, 0xfe}
		if !p.sealVoice(round, opus, func(wire []byte) { put("voice-"+stage+"-windows", wire) }) {
			t.Fatal("no protected uplink")
		}
		for _, n := range clients {
			packet := get("voice-" + stage + "-" + n)
			receive := func() bool {
				return p.openVoice(entries[n], "audio/opus", packet, func() bool { return true }, func(d voiceDelivery, data []byte) {
					if d.source != round || !bytes.Equal(data, opus) {
						t.Fatal("wrong decoded frame or source")
					}
				})
			}
			if !receive() || receive() {
				t.Fatal("voice delivery or replay from " + n)
			}
		}
		sync("done-" + stage)
		t.Log("two peers, chat, voice and replay passed", stage)
	}
	exchange("initial")
	verify := func(name, pair string, start bool) {
		t.Helper()
		var a arguments
		for _, m := range p.viewData()["peers"].([]obj) {
			if m["id"] == entries[name] {
				a = arguments{Action: "friend", Verification: m["verification"].(string), Account: m["account"].(string), Device: m["device"].(string), Fingerprint: m["fingerprint"].(string)}
			}
		}
		if a.Verification == "" {
			t.Fatal("no room verification token")
		}
		if !start {
			a.Action = "accept"
			a.ID = string(get(pair + "-invite"))
		}
		opened := invoke(t, p.app, "startSAS", a)
		if start {
			a.ID = opened["id"].(string)
			put(pair+"-invite", []byte(a.ID))
		}
		advanceSAS(t, p.app, "exchanging", true)
		a.Code = p.event["code"].(string)
		if len(a.Code) != 14 {
			t.Fatal("wrong short code length")
		}
		// Keep the FIFO open until the reader acknowledges the fixed-width
		// code. No SAS is written to disk.
		if start {
			pipe, err := os.OpenFile(path(pair+"-compare"), os.O_WRONLY, 0)
			check(t, err)
			_, err = pipe.WriteString(a.Code)
			check(t, err)
			get(pair + "-match")
			check(t, pipe.Close())
		} else {
			pipe, err := os.Open(path(pair + "-compare"))
			check(t, err)
			received := make([]byte, len(a.Code))
			_, err = io.ReadFull(pipe, received)
			check(t, err)
			check(t, pipe.Close())
			if string(received) != a.Code {
				t.Fatal("short codes differ")
			}
			put(pair+"-match", nil)
		}
		a.Label = "Test friend"
		invoke(t, p.app, "confirmSAS", a)
		advanceSAS(t, p.app, "confirming", true)
		if p.event["stage"] != "complete" || p.event["saved"] != true {
			t.Fatal("uncommitted friend")
		}
	}
	verify("apple", "aw", false)
	sync("aw")
	sync("ak")
	verify("android", "wk", true)
	p.expectSecurity(t, "verified", 3, 3)
	sync("verified")
	t.Log("three room-bound SAS comparisons complete")
	exchange("trusted")
	var count int
	_, err := fmt.Sscanf(os.Getenv("CHIRP_TRIO_ROTATIONS"), "%d", &count)
	check(t, err)
	for n := 1; n <= count; n++ {
		stage := fmt.Sprint(n)
		get("switched-" + stage + "-apple")
		if p.liveRound(t, 3) == round {
			p.wait(t, func(v obj) bool { return v["ready"] == true && v["group"] != round })
		}
		p.expectSecurity(t, "verified", 3, 3)
		sync("switched-" + stage)
		exchange(stage)
	}
	sync("finish")
	get("closed-android")
	get("closed-apple")
	p.liveRound(t, 1)
	check(t, p.leave(t.Context()))
}
