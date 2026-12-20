//go:build windows && amd64

package main

import (
	"bufio"
	"context"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"golang.org/x/sys/windows"
)

// Launch this Windows protocol test executable three times. Children run
// the real control pipe, login, DPAPI vault, room actor, Rust DLL and HTTP/2
// stack. Only the disposable outer CA, clock sample and optional local SFU
// differ from main_windows.go. No production flag or test command is added.
func TestWindowsProtocolProcesses(t *testing.T) {
	if encoded := os.Getenv("CHIRP_TEST_ROOM_CERT"); encoded != "" {
		cert, err := x509.ParseCertificate(unhex(encoded, len(encoded)/2))
		check(t, err)
		dir := filepath.Join(t.TempDir(), "Windows", "RoomSecurityV1")
		lock, err := lockStore(dir)
		check(t, err)
		defer windows.CloseHandle(lock)
		if !loadNative() {
			t.Fatal("missing native core")
		}
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		w := &writer{dst: os.Stdout, stop: cancel}
		app := newApplication(dir, protect, w.event)
		app.clock = fixtureClock()
		if os.Getenv("CHIRP_TEST_SOAK_CHILD") == "1" {
			// Keep the fixture local beyond clockLifetime. Take fresh samples
			// at the normal cadence, never pin or extend the initial reading.
			_, child, _ := soakBudgets()
			checkSoakDeadline(t, child)
			go func() {
				tick := time.NewTicker(time.Second)
				defer tick.Stop()
				for {
					select {
					case <-ctx.Done():
						return
					case <-tick.C:
						if now := ticks(); app.clock.begin(now, false) {
							app.clock.finish([]timeSample{{time.Now().UTC(), now, 0}}, now)
						}
					}
				}
			}()
		}
		app.transport = func() *http.Transport {
			tr := outerTransport()
			tr.Proxy = nil
			tr.TLSClientConfig.RootCAs = x509.NewCertPool()
			tr.TLSClientConfig.RootCAs.AddCert(cert)
			return tr
		}
		if os.Getenv("CHIRP_TEST_ROOM_MEDIA") != "livekit" {
			app.media = func() roomMedia { return nil }
		}
		app.serve(ctx, os.Stdin, w)
		return
	}
	clients := registeredRoomProcesses(t)
	for n, p := range clients {
		p.enter()
		var group string
		for _, peer := range clients[:n+1] {
			peer.await(func() bool {
				return peer.view["ready"] == true && len(peer.view["peers"].([]any)) == n+1
			})
			v := peer.view
			if group != "" && group != v["group"] || v["muted"] != true || v["entry"] != peer.entry {
				t.Fatal("wrong roster, shared group or microphone intent")
			}
			group = v["group"].(string)
			s := v["security"].(obj)
			if s["done"] != float64(0) || s["total"] != float64(n*(n+1)/2) ||
				n == 0 && s["level"] != "solo" || n > 0 && s["level"] != "limited" || len(s["myPending"].([]any)) != n {
				t.Fatal("wrong initial grade", s)
			}
			for _, row := range v["peers"].([]any) {
				m := row.(obj)
				if m["confirmed"] != true || m["label"] != "" || m["name"] == "" ||
					m["self"] != true && m["trust"] != "seen" || unhex(m["fingerprint"].(string), 48) == nil {
					t.Fatal("missing or mislabeled member", m["name"], m["trust"])
				}
			}
			if len(peer.rpc("state", nil)["directory"].(obj)["friends"].([]any)) != 0 {
				t.Fatal("automatic friendship")
			}
		}
		if n == 0 {
			continue
		}
		for _, sender := range clients[:n+1] {
			body := hx(id()[:8])
			sender.rpc("chat", obj{"entry": sender.entry, "group": group, "audience": sender.view["audience"], "text": body})
			for _, receiver := range clients[:n+1] {
				receiver.await(func() bool { return receiver.last["text"] == body })
				msg := receiver.last
				if msg["sender"] != sender.entry || len(msg["audience"].([]any)) != n ||
					receiver != sender && msg["author"].(obj)["trust"] != "seen" {
					t.Fatal("bad author or audience")
				}
			}
		}
		t.Logf("%d Windows children, %d/%d pairs, same group, muted, %d remote text deliveries", n+1, 0, n*(n+1)/2, n*(n+1))
	}
	for i := len(clients) - 1; i >= 0; i-- {
		p := clients[i]
		p.rpc("leave", obj{"entry": p.entry})
		usage := p.rpc("trustUsage", nil)
		if len(usage["devices"].([]any)) != 2 {
			t.Fatal("expected both durable seen devices")
		}
		t.Logf("process %d: 2 persisted unverified devices, %v bytes, no grade event", i+1, usage["used"])
		p.rpc("shutdown", nil)
		p.close()
	}
}

func registeredRoomProcesses(t *testing.T) []*roomProcess {
	t.Helper()
	return registerProcesses(t, gateway(t), []string{"Harbor", "Reef", "Cove"}, nil)
}

func registerProcesses(t *testing.T, f *fixture, names []string, observe func(int, obj) bool) []*roomProcess {
	t.Helper()
	var clients []*roomProcess
	for i, name := range names {
		p := startRoomProcess(t, f, i, observe)
		info := p.rpc("inspect", obj{"link": authorization.Invite(f.keys.Instance)})
		p.rpc("connect", obj{"scope": info["scope"]})
		en := p.rpc("prepareIdentity", obj{"action": "register", "name": name, "secret": password})
		p.rpc("readBack", obj{"data": en["data"], "request": en["request"], "secret": password})
		sel := obj{"request": en["request"], "account": en["account"], "device": en["id"], "fingerprint": en["fingerprint"]}
		p.rpc("submitIdentity", sel)
		if i == 0 {
			check(t, f.db.Bootstrap(t.Context(), f.keys.Instance.Site, en["request"].(string), en["fingerprint"].(string)))
		} else {
			token := clients[0].rpc("challenge", obj{"form": obj{"action": "approve", "request": en["request"], "fingerprint": en["fingerprint"]}})
			clients[0].rpc("commit", obj{"id": token["id"]})
		}
		p.rpc("login", sel)
		p.identity = sel
		clients = append(clients, p)
	}
	return clients
}

func (p *roomProcess) enter() {
	state := p.rpc("state", nil)
	first := state["lobby"].(obj)["rooms"].([]any)[0].(obj)
	attempt := hx(id()[:16])
	plan := p.rpc("preflight", obj{"room": "friends", "name": first["name"], "attempt": attempt})
	p.entry = p.rpc("enter", obj{"id": plan["id"], "attempt": attempt})["entry"].(string)
}

type roomProcess struct {
	t                             *testing.T
	cmd                           *exec.Cmd
	in                            io.WriteCloser
	out                           chan obj
	seq                           int
	entry                         string
	view, last                    obj
	identity, lobby, verification obj
	grades                        []obj
	file                          obj
	wantError                     string
	onLeave                       func(obj)
}

func soakBudgets() (process, child, parent time.Duration) {
	if os.Getenv("CHIRP_TEST_SOAK_ROUNDS") == "100" {
		return 120 * time.Minute, 125 * time.Minute, 130 * time.Minute
	}
	return 15 * time.Minute, 17 * time.Minute, 20 * time.Minute
}

func checkSoakDeadline(t *testing.T, budget time.Duration) {
	t.Helper()
	deadline, ok := t.Deadline()
	if !ok || time.Until(deadline) < budget-time.Minute || time.Until(deadline) > budget {
		t.Fatal("wrong soak test deadline")
	}
	// stdout is the control pipe in a child.
	fmt.Fprintf(os.Stderr, "%s test remaining=%s\n", t.Name(), time.Until(deadline).Round(time.Second))
}

func startRoomProcess(t *testing.T, f *fixture, index int, observe func(int, obj) bool) *roomProcess {
	t.Helper()
	exe, err := os.Executable()
	check(t, err)
	timeout, media := 90*time.Second, "none"
	if observe != nil {
		timeout, media = 8*time.Minute, "livekit"
		if os.Getenv("CHIRP_TEST_PROTOCOL_RACE") == "1" {
			exe = filepath.Join(filepath.Dir(exe), "P11.protocol.race.test.exe")
		}
	}
	args := []string{"-test.run=^TestWindowsProtocolProcesses$"}
	soak := observe != nil && t.Name() == "TestLiveKitSoak"
	if soak {
		process, child, _ := soakBudgets()
		timeout = process
		args = append(args, "-test.timeout="+child.String())
	}
	ctx, cancel := context.WithTimeout(t.Context(), timeout)
	cmd := exec.CommandContext(ctx, exe, args...)
	// Parent cleanup covers a child killed before its own TempDir cleanup.
	tmp := t.TempDir()
	cmd.Env = append(os.Environ(), "CHIRP_TEST_ROOM_CERT="+hx(f.server.Certificate().Raw), "CHIRP_TEST_ROOM_MEDIA="+media,
		"TMP="+tmp, "TEMP="+tmp)
	if soak {
		deadline, _ := ctx.Deadline()
		t.Logf("endpoint %d context remaining=%s", index, time.Until(deadline).Round(time.Second))
		cmd.Env = append(cmd.Env, "CHIRP_TEST_SOAK_CHILD=1")
	}
	cmd.Stderr = os.Stderr
	in, err := cmd.StdinPipe()
	check(t, err)
	out, err := cmd.StdoutPipe()
	check(t, err)
	check(t, cmd.Start())
	p := &roomProcess{t: t, in: in, out: make(chan obj, 64), cmd: cmd}
	go func() {
		defer close(p.out)
		scan := bufio.NewScanner(out)
		scan.Buffer(nil, maxControlFrame)
		for scan.Scan() {
			var msg obj
			if json.Unmarshal(scan.Bytes(), &msg) != nil {
				return
			}
			if observe != nil && observe(index, msg) {
				continue
			}
			select {
			case p.out <- msg:
			case <-ctx.Done():
				return
			}
		}
	}()
	t.Cleanup(func() {
		cancel()
		if p.cmd != nil {
			_ = p.in.Close()
			_ = p.cmd.Wait()
		}
	})
	return p
}
func (p *roomProcess) close() {
	p.t.Helper()
	_ = p.in.Close()
	for range p.out {
	}
	err := p.cmd.Wait()
	p.cmd = nil
	check(p.t, err)
}

func (p *roomProcess) await(done func() bool) obj {
	p.t.Helper()
	timer := time.NewTimer(15 * time.Second)
	defer timer.Stop()
	for !done() {
		select {
		case m, ok := <-p.out:
			if !ok {
				p.t.Fatal("protocol process exited")
			}
			switch m["event"] {
			case "room":
				p.view = m["data"].(obj)
			case "securityChanged":
				if p.grades == nil {
					p.t.Fatal("spurious grade event")
				}
				p.grades = append(p.grades, m["data"].(obj))
			case "lobby":
				p.lobby = m["data"].(obj)
			case "verification":
				p.verification = m["data"].(obj)
			case "chat":
				p.last = m["data"].(obj)
			case "file":
				p.file = m["data"].(obj)
			case "left":
				if p.onLeave != nil {
					p.onLeave(m["data"].(obj))
				} else if reason := m["data"].(obj)["reason"]; reason != "" {
					p.t.Fatal("unexpected departure", reason)
				}
			case nil:
				if m["id"] != float64(p.seq) || (p.wantError == "" && m["error"] != nil) ||
					(p.wantError != "" && m["error"] != p.wantError) {
					p.t.Fatal("bad reply", p.seq, m["error"])
				}
				if m["data"] == nil {
					return nil
				}
				return m["data"].(obj)
			}
		case <-timer.C:
			p.t.Fatal("protocol deadline", p.seq, p.view["status"])
		}
	}
	return nil
}

func (p *roomProcess) rpc(op string, args obj) obj {
	p.t.Helper()
	p.issue(op, args)
	return p.await(func() bool { return false })
}

func (p *roomProcess) issue(op string, args obj) {
	p.t.Helper()
	p.seq++
	check(p.t, json.NewEncoder(p.in).Encode(obj{"op": op, "id": p.seq, "args": args}))
}

func (p *roomProcess) token(other *roomProcess) string {
	p.t.Helper()
	if p.entry == "" || other.entry == "" {
		p.t.Fatal("both participants must be in the room")
	}
	for _, row := range p.view["peers"].([]any) {
		m := row.(obj)
		if m["id"] == other.entry && m["confirmed"] == true {
			token, _ := m["verification"].(string)
			if unhex(token, 48) != nil {
				return token
			}
		}
	}
	p.t.Fatal("no room token")
	return ""
}

func (p *roomProcess) compare(other *roomProcess) {
	p.t.Helper()
	args := func(action string, who *roomProcess, token string) obj {
		return obj{"action": action, "account": who.identity["account"], "device": who.identity["device"],
			"fingerprint": who.identity["fingerprint"], "verification": token}
	}
	p.verification, other.verification = nil, nil
	start := p.rpc("startSAS", args("friend", other, p.token(other)))
	id := start["id"]
	var offer obj
	other.await(func() bool {
		list, _ := other.lobby["invitations"].([]any)
		for _, item := range list {
			if row := item.(obj); row["id"] == id {
				offer = row
				return true
			}
		}
		return false
	})
	validate := func(m obj, me, peer *roomProcess) {
		p.t.Helper()
		if m["source"] != "room" || m["id"] != id || m["account"] != peer.identity["account"] ||
			m["verification"] != me.token(peer) || m["entry"] != me.entry || m["peerEntry"] != peer.entry ||
			m["room"] != me.view["room"] || m["session"] != me.view["security"].(obj)["session"] ||
			m["fingerprint"] != peer.identity["fingerprint"] || m["device"] != peer.identity["device"] {
			p.t.Fatal("wrong invitation origin or identity", m["stage"], m["error"])
		}
	}
	validate(start, p, other)
	validate(offer, other, p)
	accept := args("accept", p, other.token(p))
	accept["id"] = id
	validate(other.rpc("startSAS", accept), other, p)
	ends := []*roomProcess{p, other}
	var code string
	for i, me := range ends {
		me.await(func() bool { return me.verification["id"] == id })
		v := me.verification
		validate(v, me, ends[1-i])
		digits, _ := v["code"].(string)
		if v["stage"] != "compare" || v["saved"] != false || len(digits) != 14 || digits[4] != '-' || digits[9] != '-' || i == 1 && digits != code {
			p.t.Fatal("comparison mismatch", v["stage"], v["error"])
		}
		code = digits
	}
	for i, me := range ends {
		me.rpc("confirmSAS", obj{"id": id, "verification": me.token(ends[1-i]), "code": code, "label": "Friend"})
	}
	for i, me := range ends {
		me.await(func() bool { return me.verification["stage"] != "compare" })
		v := me.verification
		validate(v, me, ends[1-i])
		if v["stage"] != "complete" || v["saved"] != true || v["code"] != nil {
			p.t.Fatal("local save", v["error"])
		}
	}
}

func TestWindowsRoomSASProcesses(t *testing.T) {
	clients := registeredRoomProcesses(t)
	a, b, c := clients[0], clients[1], clients[2]
	for _, p := range clients {
		p.grades = []obj{}
	}
	a.enter()
	a.await(func() bool { return a.view["ready"] == true })
	b.enter()
	for _, p := range clients[:2] {
		p.await(func() bool {
			s, ok := p.view["security"].(obj)
			return ok && p.view["ready"] == true && s["level"] == "limited" && s["done"] == float64(0) && s["total"] == float64(1)
		})
		if len(p.grades) != 0 {
			t.Fatal("spurious initial change")
		}
	}
	a.compare(b)
	for _, p := range clients[:2] {
		p.await(func() bool { return p.view["security"].(obj)["level"] == "verified" && len(p.grades) == 1 })
	}
	c.enter()
	var group any
	for done := 1; done <= 3; done++ {
		if done > 1 {
			clients[done-2].compare(c)
		}
		for i, p := range clients {
			level := "limited"
			var expected []string
			if p != c {
				expected = []string{"verified", "limited"}
			}
			if done == 3 {
				level = "verified"
				expected = append(expected, "verified")
			}
			p.await(func() bool {
				s, ok := p.view["security"].(obj)
				return ok && p.view["ready"] == true && s["done"] == float64(done) && s["total"] == float64(3) &&
					s["level"] == level && len(p.grades) >= len(expected)
			})
			s := p.view["security"].(obj)
			if group == nil {
				group = p.view["group"]
			}
			if p.entry != s["entry"] || group != p.view["group"] || p.view["muted"] != true || p.view["listening"] != true ||
				len(p.grades) != len(expected) || len(s["pairs"].([]any)) != 3 {
				t.Fatal("call or grade changed unexpectedly")
			}
			for j, want := range expected {
				if p.grades[j]["to"] != want || p.grades[j]["eventId"] != float64(j+1) {
					t.Fatal("wrong grade sequence")
				}
			}
			pending := len(s["myPending"].([]any))
			if pending != [3][3]int{{1, 1, 2}, {0, 1, 1}, {0, 0, 0}}[done-1][i] {
				t.Fatal("wrong personal progress", i, pending)
			}
			t.Logf("process %d: %s %d/3, my pending %d, grade events %d", i+1, level, done, pending, len(p.grades))
		}
	}
	// One of three pairs loses just A's confirmation. All three processes
	// observe the downgrade without changing the group, then A and B retry.
	updated := a.rpc("friend", obj{"action": "remove", "account": b.identity["account"],
		"device": b.identity["device"], "fingerprint": b.identity["fingerprint"]})
	if len(updated["friends"].([]any)) != 1 || len(updated["blacklist"].([]any)) != 0 {
		t.Fatal("removal changed unrelated trust or the server blacklist")
	}
	for _, p := range clients {
		p.await(func() bool {
			s := p.view["security"].(obj)
			return s["level"] == "limited" && s["done"] == float64(2)
		})
		pending := p.view["security"].(obj)["myPending"].([]any)
		if p.view["group"] != group || p == a && (len(pending) != 1 || pending[0] != b.entry) || p != a && len(pending) != 0 {
			t.Fatal("unexpected roster or pending directions")
		}
	}
	a.compare(b)
	for _, p := range clients {
		p.await(func() bool { return p.view["security"].(obj)["level"] == "verified" })
		if p.view["group"] != group || len(p.rpc("state", nil)["directory"].(obj)["friends"].([]any)) != 2 {
			t.Fatal("missing durable friend")
		}
	}
	for _, p := range clients {
		p.rpc("leave", obj{"entry": p.entry})
		p.rpc("shutdown", nil)
		p.close()
	}
}
