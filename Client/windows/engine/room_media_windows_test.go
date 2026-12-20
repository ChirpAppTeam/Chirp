//go:build windows && amd64 && integration

package main

import (
	"bufio"
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime/debug"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/room"
	"golang.org/x/sys/windows"
)

// Test-RoomMedia.ps1 compiles the gateway with just its two Compose
// addresses pointing at this disposable loopback SFU.
func localSFU(t *testing.T, f *fixture) {
	t.Helper()
	port, err := strconv.ParseUint(os.Getenv("CHIRP_TEST_PORT"), 10, 16)
	check(t, err)
	if port == 0 {
		t.Fatal("missing gateway override")
	}
	udp, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	check(t, err)
	mediaPort := udp.LocalAddr().(*net.UDPAddr).Port
	check(t, udp.Close())
	dir := t.TempDir()
	path := filepath.Join(dir, "livekit.yaml")
	issuer, err := room.LoadIssuer(f.db)
	check(t, err)
	config := fmt.Sprintf(`port: %d
bind_addresses: ["127.0.0.1"]
logging:
  level: error
rtc:
  node_ip: "127.0.0.1"
  enable_loopback_candidate: true
  ips:
    includes: ["127.0.0.1/32"]
  use_external_ip: false
  udp_port: %d
  tcp_port: 0
  port_range_start: 0
  port_range_end: 0
  allow_tcp_fallback: false
  allow_udp_unstable_fallback: false
room:
  max_participants: 10
  enabled_codecs:
    - mime: audio/opus
    - mime: audio/red
turn:
  enabled: false
`, port, mediaPort)
	check(t, os.WriteFile(path, []byte(config), 0600))
	cmd := exec.CommandContext(t.Context(), os.Getenv("CHIRP_TEST_LIVEKIT"), "--config", path)
	cmd.Dir = dir
	cmd.SysProcAttr = &windows.SysProcAttr{HideWindow: true}
	// Pass just this test's generated key pair and no host LiveKit settings.
	// Never forward the server's signalling logs.
	cmd.Env = []string{"SystemRoot=" + os.Getenv("SystemRoot"), "TEMP=" + dir, "TMP=" + dir,
		"LIVEKIT_KEYS=" + issuer.APIKey + ": " + issuer.APISecret}
	check(t, cmd.Start())
	done := make(chan error, 1)
	go func() { done <- cmd.Wait(); close(done) }()
	t.Cleanup(func() {
		_ = cmd.Process.Kill()
		<-done
		if t.Name() == "TestLiveKitSoak" {
			t.Log("local SFU reaped")
		}
	})
	addr := net.JoinHostPort("127.0.0.1", strconv.Itoa(int(port)))
	for limit := time.Now().Add(10 * time.Second); time.Now().Before(limit); {
		select {
		case err := <-done:
			t.Fatalf("LiveKit did not start: %v", err)
		case <-time.After(40 * time.Millisecond):
		}
		c, err := net.DialTimeout("tcp4", addr, 100*time.Millisecond)
		if err == nil {
			_ = c.Close()
			return
		}
	}
	t.Fatal("LiveKit not listening on loopback")
}

type mediaPath struct{ group, from, to string }

// Called only by the temporary, instrumented build. No audio is copied.
var sentGroups sync.Map

func traceLiveSend(r *admission, group string, packet []byte, at, us int64, err error) {
	if err != nil {
		r.notify("testWriteError", obj{})
		return
	}
	traceFrame("send", r.entry, "", group, us, packet)
	if _, sent := sentGroups.LoadOrStore(group, true); !sent {
		r.notify("testFirstSend", obj{"group": group, "at": at})
	}
}

func livePermitResult(httpErr, renewErr error, retired bool) string {
	code := "ok"
	if httpErr != nil {
		code = errorCode(httpErr)
		if status(httpErr, 409) {
			code = "409"
		} else if status(httpErr, 403) {
			code = "403"
		}
	}
	if renewErr != nil {
		return "failed_" + code + "_" + errorCode(renewErr)
	}
	if retired {
		return "retired_" + code
	}
	// The real renewal can only handle a current 409 after validating the
	// replacement. A current 403 must suspend sending and require a decision.
	if code == "409" || code == "403" {
		return "suspended_" + code
	}
	if httpErr != nil {
		return "failed_" + code
	}
	return "applied"
}

func TestLivePermitResults(t *testing.T) {
	replaced := &serviceError{status: 409, code: "REQUEST_FAILED"}
	rejected := &serviceError{status: 403, code: denied}
	for _, tc := range []struct {
		httpErr, renewErr error
		retired           bool
		want              string
	}{
		{nil, nil, false, "applied"},
		{nil, nil, true, "retired_ok"},
		{offline, nil, true, "retired_CONNECTION_LOST"},
		{replaced, nil, false, "suspended_409"},
		{replaced, nil, true, "retired_409"},
		{rejected, nil, false, "suspended_403"},
		{replaced, invalid, false, "failed_409_INVALID"},
		{offline, offline, false, "failed_CONNECTION_LOST_CONNECTION_LOST"},
		{nil, invalid, false, "failed_ok_INVALID"},
	} {
		if got := livePermitResult(tc.httpErr, tc.renewErr, tc.retired); got != tc.want {
			t.Errorf("got %s, want %s", got, tc.want)
		}
	}
}

type mediaStats struct {
	first, last, gap int64
	packets          int
	sample           []string
}
type mediaRoom struct {
	t                    *testing.T
	f                    *fixture
	clients              []*roomProcess
	room, name, password string
	codec                *exec.Cmd
	input                io.WriteCloser
	output               *json.Decoder
	tones                [][]string
	mu                   sync.Mutex
	send                 []string
	delivered            []obj
	paths                map[mediaPath]*mediaStats
	changes              map[gradeKey]int64
	firstSend            map[string]int64
	permits              map[string]int
	views                map[string]map[string]int64
	trace                mediaTrace
}

// Event IDs restart with each admission, including a switch to another room.
type gradeKey struct {
	entry string
	id    int
}

func newMediaRoom(t *testing.T, n int, password bool) *mediaRoom {
	t.Helper()
	f := gateway(t)
	localSFU(t, f)
	m := &mediaRoom{t: t, f: f, room: "friends", paths: map[mediaPath]*mediaStats{}, send: make([]string, n), changes: map[gradeKey]int64{}}
	m.firstSend = map[string]int64{}
	m.permits = map[string]int{}
	m.views = map[string]map[string]int64{}
	m.trace.start(n)
	m.delivered = make([]obj, n)
	t.Cleanup(func() {
		m.mu.Lock()
		defer m.mu.Unlock()
		m.trace.save(t)
	})
	m.codec = exec.CommandContext(t.Context(), "dotnet", os.Getenv("CHIRP_TEST_CODEC"), "--room-codec")
	var err error
	m.input, err = m.codec.StdinPipe()
	check(t, err)
	out, err := m.codec.StdoutPipe()
	check(t, err)
	m.output = json.NewDecoder(out)
	check(t, m.codec.Start())
	t.Cleanup(func() { _ = m.input.Close(); _ = m.codec.Wait() })
	check(t, m.output.Decode(&m.tones))
	if len(m.tones) != 10 {
		t.Fatal("expected ten independent Opus sources")
	}
	names := []string{"Harbor", "Reef", "Cove", "Lake", "Moss", "Forest", "Spring", "Dawn", "Pine", "Hill", "Creek"}
	m.clients = registerProcesses(t, f, names[:n], m.observe)
	a := m.clients[0]
	if password {
		m.name = "Valley"
		m.password = "synthetic-valley-room"
		m.admin(obj{"action": "room/create", "name": m.name})
		for _, r := range a.rpc("admin", nil)["rooms"].([]any) {
			if row := r.(obj); row["name"] == m.name {
				m.room = row["room"].(string)
			}
		}
		if m.room == "friends" {
			t.Fatal("missing separate room")
		}
		m.admin(obj{"action": "room/password", "room": m.room, "password": m.password})
	} else {
		m.name = a.rpc("state", nil)["lobby"].(obj)["rooms"].([]any)[0].(obj)["name"].(string)
	}
	for _, p := range m.clients {
		p.grades = []obj{}
		p.lobby = p.rpc("state", nil)["lobby"].(obj)
		p.await(func() bool {
			for _, r := range p.lobby["rooms"].([]any) {
				if row := r.(obj); row["room"] == m.room && row["password"] == password {
					return true
				}
			}
			return false
		})
	}
	if password {
		m.reject(a, "preflight", obj{"room": m.room, "name": m.name, "password": "incorrect-test-room", "attempt": hx(id()[:16])}, "DENIED")
	}
	return m
}

func (m *mediaRoom) admin(form obj) {
	p := m.clients[0]
	token := p.rpc("challenge", obj{"form": form})
	p.rpc("commit", obj{"id": token["id"]})
}
func (m *mediaRoom) reject(p *roomProcess, op string, args obj, code string) {
	p.wantError = code
	defer func() { p.wantError = "" }()
	p.rpc(op, args)
}

// Consume high-rate events on the pipe reader, independently of the
// controller's SAS/dialog sequence. Sample only synthetic packets in memory.
func (m *mediaRoom) observe(i int, msg obj) bool {
	now := ticks()
	data, _ := msg["data"].(obj)
	m.mu.Lock()
	defer m.mu.Unlock()
	switch msg["event"] {
	case "testFirstSend":
		m.firstSend[fmt.Sprint(i, data["group"])] = int64(data["at"].(float64))
		return true
	case "testWriteError":
		m.t.Error("failed to deliver protected sample to SDK", i)
		return true
	case "testTrace":
		m.trace.collect(i, data, m.permits)
		return true
	case "room":
		m.delivered[i] = data
		m.trace.snapshot(i, data)
		if group, ok := data["group"].(string); ok && group != "" {
			key := fmt.Sprint(i, group)
			if m.views[key] == nil {
				m.views[key] = map[string]int64{"switch": now, "at": m.trace.snapshots[len(m.trace.snapshots)-1]["observerUS"].(int64)}
			}
			s := data["security"].(obj)
			level := s["level"].(string)
			if m.views[key][level] == 0 {
				m.views[key][level] = now
			}
		}
		m.send[i] = ""
		if data["mediaReady"] == true && data["muted"] == false {
			m.send[i] = data["group"].(string)
		}
	case "left":
		m.delivered[i] = nil
		m.send[i] = ""
	case "securityChanged":
		key := gradeKey{data["entry"].(string), int(data["eventId"].(float64))}
		if _, exists := m.changes[key]; exists {
			m.t.Error("duplicate grade event", i)
		}
		m.changes[key] = now
	case "audio":
		last := m.delivered[i]
		var track any
		people, _ := last["peers"].([]any)
		for _, p := range people {
			if p.(obj)["id"] == data["peer"] {
				track = p.(obj)["trackGeneration"]
			}
		}
		if last["entry"] != data["entry"] || last["group"] != data["deliveryGroup"] ||
			last["deliveryGeneration"] != data["deliveryGeneration"] || last["leaseRevision"] != data["leaseRevision"] ||
			track != data["trackGeneration"] {
			m.t.Error("audio crossed the published desktop binding", i)
		}
		if len(data) != 11 || data["deliveryGroup"] == "" || data["deliveryGeneration"].(float64) < 1 || data["trackGeneration"].(float64) < 1 ||
			data["rtpSequence"] == nil || data["rtpTimestamp"] == nil || data["deadline"].(float64) > float64(now+160) {
			m.t.Error("invalid checked audio metadata")
		}
		key := mediaPath{data["group"].(string), data["peer"].(string), data["entry"].(string)}
		row := m.paths[key]
		if row == nil {
			row = &mediaStats{first: now, last: now}
			m.paths[key] = row
		}
		row.gap = max(row.gap, now-row.last)
		row.last = now
		row.packets++
		if len(row.sample) < 12 {
			row.sample = append(row.sample, data["packet"].(string))
		}
		return true
	}
	return false
}

func (m *mediaRoom) join(i int) {
	p := m.clients[i]
	attempt := hx(id()[:16])
	plan := p.rpc("preflight", obj{"room": m.room, "name": m.name, "password": m.password, "attempt": attempt})
	m.enter(p, attempt, plan)
}
func (m *mediaRoom) enter(p *roomProcess, attempt string, plan obj) {
	p.view, p.last, p.file = nil, nil, nil
	p.entry = p.rpc("enter", obj{"id": plan["id"], "attempt": attempt})["entry"].(string)
}
func (m *mediaRoom) ready(n, done int) string {
	m.t.Helper()
	return m.readyRoster(m.clients[:n], done)
}
func (m *mediaRoom) readyRoster(clients []*roomProcess, done int) string {
	m.t.Helper()
	n := len(clients)
	level := "limited"
	total := n * (n - 1) / 2
	if n == 1 {
		level = "solo"
	} else if done == total {
		level = "verified"
	}
	group := ""
	for i, p := range clients {
		p.await(func() bool {
			s, _ := p.view["security"].(obj)
			return p.view["mediaReady"] == true && p.view["entry"] == p.entry && s["entry"] == p.entry &&
				s["done"] == float64(done) && s["total"] == float64(total) && s["level"] == level &&
				len(p.view["peers"].([]any)) == n
		})
		if group == "" {
			group = p.view["group"].(string)
		}
		s := p.view["security"].(obj)
		pairs := s["pairs"].([]any)
		good := 0
		for _, pair := range pairs {
			if pair.(obj)["state"] == "complete" {
				good++
			}
		}
		if len(pairs) != total || good != done || p.view["group"] != group {
			m.t.Fatal("inconsistent active roster", i)
		}
	}
	m.t.Logf("%d endpoints with media: %s %d/%d", n, level, done, total)
	return group
}
func (m *mediaRoom) mic(i int, enabled bool) {
	p := m.clients[i]
	p.rpc("mute", obj{"group": p.view["group"], "entry": p.entry, "enabled": !enabled})
	p.await(func() bool { return p.view["muted"] == !enabled && p.view["mediaReady"] == true })
}

// Inject packets through the same one-line voice commands as the desktop.
// os.File serializes each complete line with control requests. The observer
// follows the actual lease, microphone choice and group on every snapshot.
func (m *mediaRoom) play(n int, silence bool) func() {
	ctx, cancel := context.WithCancel(m.t.Context())
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		tick := time.NewTicker(20 * time.Millisecond)
		defer tick.Stop()
		for seq := 0; ; seq++ {
			select {
			case <-ctx.Done():
				return
			case <-tick.C:
			}
			m.mu.Lock()
			groups := append([]string(nil), m.send[:n]...)
			m.trace.injection(groups)
			m.mu.Unlock()
			for i, group := range groups {
				if group == "" {
					continue
				}
				frames := m.tones[i]
				packet, level := frames[seq%len(frames)], 30
				if silence {
					packet, level = "+P/+", 127
				}
				err := json.NewEncoder(m.clients[i].in).Encode(obj{"id": 0, "op": "voice", "args": obj{"group": group, "packet": packet, "audioLevel": level}})
				if err != nil {
					m.t.Error("failed to send synthetic voice", i)
					return
				}
			}
		}
	}()
	stop := sync.OnceFunc(func() { cancel(); <-stopped })
	m.t.Cleanup(stop)
	return stop
}

func (m *mediaRoom) decode(n int, group string, silence bool) {
	m.t.Helper()
	var total, minCount int
	var maxGap int64
	clients := m.clients[:n]
	for i, from := range clients {
		for j, to := range clients {
			if i == j {
				continue
			}
			path := mediaPath{group, from.entry, to.entry}
			m.mu.Lock()
			var s mediaStats
			if row := m.paths[path]; row != nil {
				s = *row
			}
			m.mu.Unlock()
			if len(s.sample) != 12 {
				m.t.Fatalf("missing audio %d->%d: %d packets", i, j, s.packets)
			}
			for _, packet := range s.sample {
				if silence && packet != "+P/+" || !silence && !slices.Contains(m.tones[i], packet) {
					m.t.Fatal("received unexpected Opus content", i, j)
				}
			}
			check(m.t, json.NewEncoder(m.input).Encode(s.sample))
			var peak int
			check(m.t, m.output.Decode(&peak))
			if silence && peak > 1 || !silence && peak < 500 {
				m.t.Fatal("unexpected decoded peak", i, j, peak)
			}
			if n <= 3 {
				m.t.Logf("  %d->%d: %d authenticated, decoded 12 x 960 samples, peak %d, largest gap %dms", i, j, s.packets, peak, s.gap)
			}
			total += s.packets
			if minCount == 0 || s.packets < minCount {
				minCount = s.packets
			}
			maxGap = max(maxGap, s.gap)
		}
	}
	m.t.Logf("%d directions, authenticated=%d min/path=%d decoded=%d largest gap=%dms", n*(n-1), total, minCount, n*(n-1)*12, maxGap)
}

func (m *mediaRoom) leave(i int) {
	p := m.clients[i]
	p.rpc("leave", obj{"entry": p.entry})
	p.entry = ""
}

func (m *mediaRoom) end() {
	// Release all remaining seats before waiting for process exits. With
	// the race detector each exit can take another second. Waiting between
	// departures would stop draining the other control pipes mid-rebuild.
	for _, p := range m.clients {
		if p.entry != "" {
			p.issue("leave", obj{"entry": p.entry})
		}
	}
	for _, p := range m.clients {
		if p.entry != "" {
			p.await(func() bool { return false })
			p.entry = ""
		}
	}
	for i := len(m.clients) - 1; i >= 0; i-- {
		p := m.clients[i]
		p.rpc("shutdown", nil)
		p.close()
	}
	places, err := m.f.db.Places(m.t.Context(), m.room)
	check(m.t, err)
	if len(places) != 0 {
		m.t.Fatal("places leaked", len(places))
	}
	db, err := sql.Open("sqlite", m.f.db.Path())
	check(m.t, err)
	defer db.Close()
	for limit := time.Now().Add(8 * time.Second); ; {
		var pending int
		check(m.t, db.QueryRowContext(m.t.Context(), "SELECT (SELECT count(*) FROM session_cleanup)+(SELECT count(*) FROM room_media_aliases)").Scan(&pending))
		if pending == 0 {
			break
		}
		if time.Now().After(limit) {
			m.t.Fatal("media cleanup stalled", pending)
		}
		time.Sleep(50 * time.Millisecond)
	}
	m.t.Log("permit HTTP results", m.permits, "no remaining seats, aliases or pending SFU removals")
	if m.permits["applied"] == 0 {
		m.t.Fatal("no permit applied")
	}
	for result := range m.permits {
		if strings.HasPrefix(result, "failed_") {
			m.t.Fatal("live renewal error", m.permits)
		}
	}
}

func (m *mediaRoom) text(n int) {
	for i, p := range m.clients[:n] {
		body := hx(id()[:8])
		p.rpc("chat", obj{"entry": p.entry, "group": p.view["group"], "audience": p.view["audience"], "text": body})
		for _, q := range m.clients[:n] {
			q.await(func() bool { return q.last["text"] == body })
			if q.last["sender"] != p.entry || len(q.last["audience"].([]any)) != n-1 {
				m.t.Fatal("bad chat audience", i)
			}
		}
	}
	m.t.Logf("%d cross-process text deliveries", n*(n-1))
}

func (m *mediaRoom) file(n, sender int) string {
	p := m.clients[sender]
	data := bytes.Repeat([]byte("P11-fixture"), 25000)
	path := filepath.Join(m.t.TempDir(), "fixture.bin")
	check(m.t, os.WriteFile(path, data, 0600))
	cache := p.rpc("cache", obj{"entry": p.entry})
	upload := p.rpc("sendFile", obj{"entry": p.entry, "path": path, "audience": p.view["audience"], "epoch": cache["epoch"], "maintenance": p.lobby["maintenance"].(obj)["revision"]})
	id := upload["id"].(string)
	for _, q := range m.clients[:n] {
		if q == p {
			continue
		}
		q.await(func() bool { return q.file["id"] == id && q.file["cached"] == true && q.file["reported"] == true })
		dir := m.t.TempDir()
		name := q.rpc("saveFile", obj{"entry": q.entry, "id": id, "path": dir})["name"].(string)
		b, err := os.ReadFile(filepath.Join(dir, name))
		check(m.t, err)
		if !bytes.Equal(b, data) {
			m.t.Fatal("exported content changed")
		}
	}
	m.t.Logf("sender %d: %d byte file verified by %d recipients", sender, len(data), n-1)
	return id
}

func (m *mediaRoom) checkEvents(i int, levels ...string) {
	m.t.Helper()
	p := m.clients[i]
	// Drain earlier notifications, including any duplicate change.
	p.rpc("state", nil)
	if len(p.grades) != len(levels) {
		m.t.Fatal("unexpected grade count", i, len(p.grades), len(levels))
	}
	for j, level := range levels {
		v := p.grades[j]
		if v["to"] != level || v["eventId"] != float64(j+1) || v["entry"] != p.entry {
			m.t.Fatal("out-of-order grade", i, j)
		}
	}
}

// Preload both language files before the new reservation. The real desktop
// mixer reads one 10 ms block. No speaker or physical microphone is used.
func (m *mediaRoom) prepareWarning(i int) func() (int64, int64) {
	t, p := m.t, m.clients[i]
	arg := "--warning"
	if i == 1 {
		arg = "--warning-en"
	}
	ctx, cancel := context.WithTimeout(t.Context(), 25*time.Second)
	cmd := exec.CommandContext(ctx, "dotnet", os.Getenv("CHIRP_WINDOWS_CORE_CHECKS"), arg)
	var timing bytes.Buffer
	cmd.Stderr = &timing
	in, err := cmd.StdinPipe()
	check(t, err)
	out, err := cmd.StdoutPipe()
	check(t, err)
	check(t, cmd.Start())
	t.Cleanup(func() {
		cancel()
		_ = in.Close()
		if cmd.ProcessState == nil {
			_ = cmd.Wait()
		}
	})
	w := writer{dst: in, stop: cancel}
	scan := bufio.NewScanner(out)
	w.event("room", p.view)
	if !scan.Scan() || scan.Text() != "ready" {
		t.Fatal("warning mixer not ready", i)
	}
	count := len(p.grades)
	return func() (int64, int64) {
		p.await(func() bool { return len(p.grades) > count })
		w.event("room", p.view)
		w.event("securityChanged", p.grades[count])
		if !scan.Scan() {
			t.Fatal("no warning response", i)
		}
		var reply struct {
			ID   int64
			Op   string
			Args obj
		}
		check(t, json.Unmarshal(scan.Bytes(), &reply))
		if reply.Op != "securityAudioAck" || reply.Args["result"] != "started" {
			t.Fatal("did not mix warning")
		}
		at := ticks()
		p.rpc(reply.Op, reply.Args)
		w.answer(reply.ID, nil, nil)
		if scan.Scan() {
			t.Fatal("duplicate acknowledgement")
		}
		check(t, cmd.Wait())
		first, err := strconv.ParseInt(strings.TrimSpace(timing.String()), 10, 64)
		check(t, err)
		return first, at
	}
}

func (m *mediaRoom) warningJoin(done int) string {
	a, b := m.prepareWarning(0), m.prepareWarning(1)
	stop := m.play(3, true)
	defer stop()
	m.join(2)
	var mixed, ack [2]int64
	mixed[0], ack[0] = a()
	mixed[1], ack[1] = b()
	group := m.ready(3, done)
	m.mic(2, true)
	time.Sleep(1500 * time.Millisecond)
	stop()
	m.decode(3, group, true)
	m.mu.Lock()
	defer m.mu.Unlock()
	for i, p := range m.clients[:2] {
		sent := m.firstSend[fmt.Sprint(i, group)]
		ev, ok := m.changes[gradeKey{p.entry, len(p.grades)}]
		if !ok {
			m.t.Fatal("missing grade event for this admission", i)
		}
		received := m.paths[mediaPath{group, p.entry, m.clients[2].entry}].first
		m.t.Logf("endpoint %d grade received +0ms, mixer +%dms, started sent +%dms, first encrypted WriteSample +%dms, newcomer authenticated +%dms", i, mixed[i]-ev, ack[i]-ev, sent-ev, received-ev)
		if mixed[i] < ev || ack[i] < mixed[i] || sent < ack[i] || received < sent || ack[i]-ev >= 300 {
			m.t.Fatal("warning/uplink order", i)
		}
	}
	return group
}

func (m *mediaRoom) rotate(n int, old string) string {
	t := m.t
	before := make([]int, n)
	for i, p := range m.clients[:n] {
		before[i] = len(p.grades)
	}
	for deadline := time.Now().Add(68 * time.Second); ; {
		if time.Now().After(deadline) {
			t.Fatal("scheduled switch overdue")
		}
		time.Sleep(500 * time.Millisecond)
		for _, p := range m.clients[:n] {
			p.rpc("state", nil)
		}
		if g := m.clients[0].view["group"]; g != nil && g != old {
			break
		}
	}
	next := m.ready(n, n*(n-1)/2)
	if next == old {
		t.Fatal("old round remained active")
	}
	// Keep the final round under load for the full +5 s observation window,
	// checking even the unready and intermediate snapshots.
	m.mu.Lock()
	var latest int64
	for i := range n {
		latest = max(latest, m.views[fmt.Sprint(i, next)]["switch"])
	}
	m.mu.Unlock()
	time.Sleep(time.Duration(latest+5250-ticks()) * time.Millisecond)
	m.mu.Lock()
	defer m.mu.Unlock()
	var low, high, recovered, gap int64
	for i, p := range m.clients[:n] {
		rotation, ok := p.view["rotation"].(obj)
		if !ok || rotation["Reason"] != "scheduled_rotation" || len(p.grades) != before[i] {
			t.Fatal("unexpected rotation or grade event", i, rotation["Reason"])
		}
		v := m.views[fmt.Sprint(i, next)]
		elapsed := v["switch"] - m.views[fmt.Sprint(i, old)]["switch"]
		if v["pending"] != 0 || v["verified"] != v["switch"] || elapsed < 59000 || elapsed > 64000 {
			t.Error("incorrect cutover", i, elapsed, v["pending"] != 0) // keep draining traces on failure
		}
		// Include the last five seconds of the base as well. Every peer in
		// these E01/E02 windows is speaking and listening throughout.
		samples := 0
		for _, snap := range m.trace.snapshots {
			if snap["slot"] != i || snap["entry"] != m.trace.entries[p.entry] {
				continue
			}
			at := snap["observerUS"].(int64)
			if at < v["at"]-5000000 || at >= v["at"]+5000000 {
				continue
			}
			samples++
			if snap["ready"] != true || snap["mediaReady"] != true || snap["muted"] != false ||
				snap["level"] != "verified" || snap["done"] != float64(n*(n-1)/2) || snap["total"] != snap["done"] ||
				len(snap["members"].([]obj)) != n {
				t.Errorf("rotation snapshot %d/%d at %+d us: ready=%v media=%v level=%v done=%v", i, samples, at-v["at"], snap["ready"], snap["mediaReady"], snap["level"], snap["done"])
			}
			for _, member := range snap["members"].([]obj) {
				if member["confirmed"] != true || member["mic"] != true || member["listening"] != true {
					t.Errorf("lost active controls at slot %d sample %d", i, samples)
				}
			}
		}
		if samples == 0 {
			t.Fatal("no cutover snapshots")
		}
		if low == 0 || elapsed < low {
			low = elapsed
		}
		high = max(high, elapsed)
		recovered = max(recovered, v["verified"]-v["switch"])
		for j, q := range m.clients[:n] {
			if i == j {
				continue
			}
			last, first := m.paths[mediaPath{old, p.entry, q.entry}], m.paths[mediaPath{next, p.entry, q.entry}]
			if last == nil || first == nil {
				t.Fatal("missing cutover path", i, j)
			}
			gap = max(gap, first.first-last.last)
		}
	}
	t.Logf("scheduled rotation: %d..%dms, verified from +%dms, no grade event, max cutover gap %dms", low, high, recovered, gap)
	return next
}

// Drop encrypted RTP after the SDK read, before authentication. One
// counter per remote track. Never drop signalling or permit responses.
func liveLoss(entry, peer string) func() bool {
	percent, _ := strconv.Atoi(os.Getenv("CHIRP_TEST_RTP_LOSS"))
	count := 0
	return func() bool {
		count++
		if percent > 0 && count%(100/percent) == 0 {
			traceFrame("loss", entry, peer, "", traceUS(), nil)
			return true
		}
		return false
	}
}

func TestLiveKitLoss(t *testing.T) {
	for _, percent := range []int{0, 1, 5} {
		t.Run(strconv.Itoa(percent), func(t *testing.T) {
			t.Setenv("CHIRP_TEST_RTP_LOSS", strconv.Itoa(percent))
			m := newMediaRoom(t, 2, false)
			m.join(0)
			m.ready(1, 0)
			m.join(1)
			m.ready(2, 0)
			m.clients[0].compare(m.clients[1])
			group := m.ready(2, 1)
			for i := range 2 {
				m.mic(i, true)
			}
			stop := m.play(2, false)
			rounds := 1
			if percent == 0 {
				rounds = 2
			}
			for range rounds {
				next := m.rotate(2, group)
				m.decode(2, group, false)
				group = next
			}
			stop()
			m.decode(2, group, false)
			m.end()
			for i := range 2 {
				counts := map[string]int{}
				for _, path := range m.trace.tracks {
					if path["slot"] == i {
						counts[path["kind"].(string)] += len(path["times"].([]any))
					}
				}
				lost, opened := counts["loss"], counts["auth"]
				t.Logf("to %d: RTP drop=%d%% injected=%d authenticated=%d", i, percent, lost, opened)
				if opened == 0 || (percent == 0) != (lost == 0) || lost < (opened+lost)*percent/100-1 {
					t.Fatal("RTP loss probe did not run as requested")
				}
			}
		})
	}
}

// Use exactly the same setup, checks and timeout layers for the rehearsal.
func TestLiveKitSoak(t *testing.T) {
	rounds, err := strconv.Atoi(os.Getenv("CHIRP_TEST_SOAK_ROUNDS"))
	if err != nil || rounds != 2 && rounds != 11 && rounds != 100 {
		t.Fatal("use Test-RoomMedia.ps1 -Case Soak -Rounds 2, 11 or 100")
	}
	_, _, parent := soakBudgets()
	checkSoakDeadline(t, parent)
	m := newMediaRoom(t, 3, false)
	for i := range 3 {
		m.join(i)
		m.ready(i+1, 0)
	}
	for i, p := range m.clients {
		for _, q := range m.clients[i+1:] {
			p.compare(q)
		}
	}
	group := m.ready(3, 3)
	for i := range 3 {
		m.checkEvents(i, "verified")
		m.mic(i, true)
	}
	stop := m.play(3, false)
	for i := range rounds {
		t.Logf("scheduled attempt %d/%d", i+1, rounds)
		next := m.rotate(3, group)
		m.decode(3, group, false)
		m.text(3)
		group = next
	}
	stop()
	m.decode(3, group, false)
	for i := range 3 {
		m.checkEvents(i, "verified")
	}
	m.end()
	t.Log("three protocol children exited cleanly")
}

func TestLiveKitE01(t *testing.T) {
	t.Run("switch_and_pair", checkLiveDeviceChange)
	for _, tc := range []struct {
		name     string
		password bool
	}{{"lobby", false}, {"password", true}} {
		t.Run(tc.name, func(t *testing.T) {
			t.Run("partial", func(t *testing.T) {
				m := newMediaRoom(t, 3, tc.password)
				// Establish the two previously verified pairs in real rooms.
				for _, other := range []int{1, 2} {
					pair := []*roomProcess{m.clients[0], m.clients[other]}
					m.join(0)
					m.ready(1, 0)
					m.join(other)
					m.readyRoster(pair, 0)
					pair[0].compare(pair[1])
					m.readyRoster(pair, 1)
					m.leave(other)
					m.ready(1, 0)
					m.leave(0)
					for _, p := range pair {
						p.grades = []obj{}
					}
				}
				m.join(0)
				m.ready(1, 0)
				m.join(1)
				m.ready(2, 1)
				m.mic(0, true)
				m.mic(1, true)
				m.warningJoin(2)
				m.checkEvents(0, "limited")
				m.checkEvents(1, "limited")
				m.checkEvents(2)
				m.leave(2)
				m.ready(2, 1)
				for i := range 2 {
					m.checkEvents(i, "limited", "verified")
				}
				m.leave(1)
				m.ready(1, 0)
				m.checkEvents(0, "limited", "verified")
				m.end()
			})
			t.Run("call", func(t *testing.T) {
				m := newMediaRoom(t, 3, tc.password)
				a, b, c := m.clients[0], m.clients[1], m.clients[2]
				m.join(0)
				m.ready(1, 0)
				m.join(1)
				ab := m.ready(2, 0)
				m.mic(0, true)
				m.mic(1, true)
				stop := m.play(2, false)
				m.text(2)
				oldFile := m.file(2, 0)
				oldAudience := a.view["audience"]
				time.Sleep(time.Second)
				stop()
				m.decode(2, ab, false)
				m.join(2)
				abc := m.ready(3, 0)
				m.mic(2, true)
				if c.last != nil || c.file != nil || c.rpc("cache", obj{"entry": c.entry})["count"] != float64(0) {
					t.Fatal("new member saw previous content")
				}
				m.reject(a, "chat", obj{"entry": a.entry, "group": ab, "audience": oldAudience, "text": "draft"}, "RECIPIENTS_CHANGED")
				m.reject(c, "saveFile", obj{"entry": c.entry, "id": oldFile, "path": t.TempDir()}, "ATTACHMENT_UNAVAILABLE")
				stop = m.play(3, false)
				m.text(3)
				m.file(3, 2)
				time.Sleep(time.Second)
				stop()
				m.decode(3, abc, false)
				for i := range 3 {
					m.checkEvents(i)
				}
				m.leave(2)
				m.ready(2, 0)
				a.compare(b)
				m.ready(2, 1)
				for i := range 2 {
					m.checkEvents(i, "verified")
				}
				m.warningJoin(1)
				for i := range 2 {
					m.checkEvents(i, "verified", "limited")
				}
				m.checkEvents(2)
				m.leave(2)
				m.ready(2, 1)
				for i := range 2 {
					m.checkEvents(i, "verified", "limited", "verified")
				}
				next := m.warningJoin(1)
				a.compare(c)
				if m.ready(3, 2) != next || len(a.view["security"].(obj)["myPending"].([]any)) != 0 {
					t.Fatal("personal completion changed the call")
				}
				b.compare(c)
				if m.ready(3, 3) != next {
					t.Fatal("SAS changed the call")
				}
				events := []string{"verified", "limited", "verified", "limited", "verified"}
				for i := range 2 {
					m.checkEvents(i, events...)
				}
				m.checkEvents(2, "verified")
				previous := c.entry
				m.leave(2)
				m.ready(2, 1)
				c.grades = []obj{}
				m.join(2)
				group := m.ready(3, 3)
				if c.entry == previous {
					t.Fatal("reused entry")
				}
				m.mic(2, true)
				stop = m.play(3, false)
				for range 2 {
					newGroup := m.rotate(3, group)
					m.decode(3, group, false)
					m.text(3)
					group = newGroup
				}
				stop()
				m.decode(3, group, false)
				for i := range 2 {
					m.checkEvents(i, events...)
				}
				m.checkEvents(2)
				m.leave(2)
				m.ready(2, 1)
				m.leave(1)
				m.ready(1, 0)
				m.checkEvents(0, events...)
				m.end()
			})
		})
	}
}

// Keep the same three logins through a real room switch, then replace only
// the third device via pairing. Its synced book cannot speak for its peers.
func checkLiveDeviceChange(t *testing.T) {
	m := newMediaRoom(t, 3, true)
	a, b, c := m.clients[0], m.clients[1], m.clients[2]
	for i, p := range m.clients {
		m.join(i)
		m.ready(i+1, 0)
		m.mic(i, true)
		m.checkEvents(i)
		if p.view["room"] != m.room {
			t.Fatal("wrong initial room")
		}
	}
	a.compare(b)
	m.ready(3, 1)
	a.compare(c)
	m.ready(3, 2)
	b.compare(c)
	m.ready(3, 3)
	m.text(3)
	old := m.room
	for _, item := range a.lobby["rooms"].([]any) {
		if row := item.(obj); row["room"] == "friends" {
			m.room, m.name, m.password = "friends", row["name"].(string), ""
		}
	}
	if m.room == old {
		t.Fatal("missing lobby")
	}
	for i, p := range m.clients {
		m.checkEvents(i, "verified")
		previous := p.entry
		attempt := hx(id()[:16])
		plan := p.rpc("preflight", obj{"room": m.room, "name": m.name, "entry": previous, "attempt": attempt})
		if plan["switching"] != true || plan["entry"] != previous {
			t.Fatal("switch not tied to old admission")
		}
		p.grades = []obj{}
		m.enter(p, attempt, plan)
		m.ready(i+1, i*(i+1)/2)
		if p.entry == previous || p.view["room"] != m.room || p.view["muted"] != true || p.last != nil {
			t.Fatal("switch reused entry, audio intent or history")
		}
		m.mic(i, true)
	}
	places, err := m.f.db.Places(t.Context(), old)
	check(t, err)
	if len(places) != 0 {
		t.Fatal("old seats not released")
	}
	for i := range 3 {
		m.checkEvents(i)
	}
	group := m.ready(3, 3)
	stop := m.play(3, false)
	m.text(3)
	time.Sleep(time.Second)
	stop()
	m.decode(3, group, false)
	m.leave(2)
	m.ready(2, 1)

	next := startRoomProcess(t, m.f, 2, m.observe)
	info := next.rpc("inspect", obj{"link": authorization.Invite(m.f.keys.Instance)})
	next.rpc("connect", obj{"scope": info["scope"]})
	c.verification = nil
	offer := next.rpc("startSAS", obj{"action": "candidate"})
	review := c.rpc("inspectPeer", obj{"link": offer["qr"]})
	if review["purpose"] != "issuer" || review["fingerprint"] != offer["fingerprint"] {
		t.Fatal("unmatched pairing candidate")
	}
	c.rpc("startSAS", obj{"action": "issuer", "link": offer["qr"]})
	ends := []*roomProcess{c, next}
	for _, p := range ends {
		p.await(func() bool { return p.verification["id"] == offer["id"] })
		if p.verification["stage"] != "compare" {
			t.Fatal("pairing did not reach comparison")
		}
	}
	code, _ := c.verification["code"].(string)
	if len(code) != 14 || next.verification["code"] != code {
		t.Fatal("pairing mismatch")
	}
	for _, p := range ends {
		p.rpc("confirmSAS", obj{"id": offer["id"], "code": code})
	}
	for _, p := range ends {
		p.await(func() bool { return p.verification["stage"] != "compare" })
		if p.verification["stage"] != "complete" {
			t.Fatal("pairing failed", p.verification["error"])
		}
	}
	paired := next.rpc("state", nil)["pairAttempt"].(obj)
	if paired["saved"] != true || paired["account"] != c.identity["account"] || paired["device"] == c.identity["device"] {
		t.Fatal("expected new device on the same account")
	}
	c.rpc("shutdown", nil)
	c.close()
	next.identity = obj{"account": paired["account"], "device": paired["device"], "fingerprint": paired["fingerprint"]}
	next.rpc("login", next.identity)
	next.grades = []obj{}
	m.clients[2] = next
	m.warningJoin(1)
	for i, p := range m.clients[:2] {
		m.checkEvents(i, "limited")
		found := false
		for _, item := range p.view["peers"].([]any) {
			if row := item.(obj); row["id"] == next.entry {
				found = row["device"] == paired["device"] && row["trust"] == "newDevice" && row["label"] == ""
			}
		}
		if !found {
			t.Fatal("paired device missing or inherited old label or verification")
		}
	}
	m.checkEvents(2)
	m.leave(2)
	m.ready(2, 1)
	for i := range 2 {
		m.checkEvents(i, "limited", "verified")
	}
	m.leave(0)
	m.readyRoster([]*roomProcess{b}, 0)
	m.checkEvents(1, "limited", "verified")
	m.end()
}

// Ten distinct protocol processes reserve without waiting on each other's
// replies. The extra login must remain in the lobby. Each SAS comparison
// checks the two actual codes before either endpoint confirms.
func TestLiveKitE02(t *testing.T) {
	m := newMediaRoom(t, 11, false)
	all := m.clients[:10]
	var args []obj
	for _, p := range all {
		attempt := hx(id()[:16])
		plan := p.rpc("preflight", obj{"room": m.room, "name": m.name, "attempt": attempt})
		args = append(args, obj{"id": plan["id"], "attempt": attempt})
	}
	start := time.Now()
	for i, p := range all {
		p.issue("enter", args[i])
	}
	for _, p := range all {
		p.entry = p.await(func() bool { return false })["entry"].(string)
	}
	t.Log("ten concurrent reservations returned in", time.Since(start))
	extra := m.clients[10]
	m.reject(extra, "preflight", obj{"room": m.room, "name": m.name, "attempt": hx(id()[:16])}, "ROOM_FULL")
	// Drain all ten control pipes while the queue is moving. Blocking on
	// a single applicant can otherwise stall a different process's stdout.
	// enter replies have all arrived. Only unsolicited events remain, so
	// there is no need to serialize a full state RPC per client per poll.
	// Only -Race instruments this gateway. With -ProtocolRace the gateway
	// stays uninstrumented and the normal admission deadline still applies.
	build, ok := debug.ReadBuildInfo()
	gatewayRace := ok && slices.Contains(build.Settings, debug.BuildSetting{Key: "-race", Value: "true"})
	if gatewayRace {
		t.Log("race-instrumented gateway: ten endpoint setup time is diagnostic only")
	}
	last := -1
	overdue := false
	for {
		live, formal := 0, 0
		for _, p := range all {
			p.await(func() bool { return len(p.out) == 0 })
			if p.view["formal"] == true {
				formal++
			}
			if p.view["mediaReady"] == true && len(p.view["peers"].([]any)) == 10 {
				live++
			}
		}
		if formal != last {
			t.Logf("formal=%d at %v", formal, time.Since(start))
			last = formal
		}
		elapsed := time.Since(start)
		if !gatewayRace && !overdue && elapsed > 15*time.Second {
			overdue = true
			for i, p := range all {
				t.Log("endpoint", i, p.view["status"], p.view["formal"], p.view["mediaReady"])
			}
			// Keep the failed timing assertion. If the queue is advancing,
			// still collect the actual completion time and media evidence.
			t.Error("ten endpoint setup exceeded 15s")
		}
		if live == 10 {
			break
		}
		if elapsed > 30*time.Second {
			t.Fatal("ten endpoint setup stalled for 30s")
		}
		time.Sleep(75 * time.Millisecond)
	}
	group := m.ready(10, 0)
	t.Log("all ten admitted", time.Since(start))
	for i := range all {
		m.mic(i, true)
	}
	stop := m.play(10, false)
	var count int
	for i, a := range all {
		for _, b := range all[i+1:] {
			a.compare(b)
			count++
		}
		if i == 0 || i == 4 || i == 8 {
			if m.ready(10, count) != group {
				t.Fatal("unexpected switch during initial comparisons")
			}
			for j := range all {
				if count == 45 {
					m.checkEvents(j, "verified")
				} else {
					m.checkEvents(j)
				}
			}
		}
	}
	m.reject(extra, "preflight", obj{"room": m.room, "name": m.name, "attempt": hx(id()[:16])}, "ROOM_FULL")
	t.Log("11th preflight refused at reservation and after 45/45")
	m.text(10)
	start = time.Now()
	for range 2 {
		next := m.rotate(10, group)
		m.decode(10, group, false)
		group = next
	}
	t.Log("two scheduled changes completed after full verification", time.Since(start))
	victim := all[9]
	removedEntry := victim.entry
	left := false
	victim.onLeave = func(v obj) {
		if v["entry"] != removedEntry || left {
			t.Fatal("wrong admission removed")
		}
		left = true
		t.Log("removed device disconnected", v["reason"])
	}
	start = time.Now()
	m.admin(obj{"action": "ban-device", "account": victim.identity["account"], "device": victim.identity["device"]})
	victim.await(func() bool { return left })
	victim.entry = ""
	removed := false
	for _, v := range all[0].rpc("admin", nil)["members"].([]any) {
		row := v.(obj)
		if row["id"] == victim.identity["device"] && row["revoked"] == true {
			removed = true
		}
	}
	if !removed {
		t.Fatal("revocation not durable")
	}
	next := m.ready(9, 36)
	if next == group {
		t.Fatal("failed to retire ten-person group")
	}
	t.Log("nine endpoints live after revocation", time.Since(start))
	m.text(9)
	time.Sleep(time.Second)
	stop()
	m.decode(9, next, false)
	m.mu.Lock()
	for path := range m.paths {
		if path.group == next && (path.to == removedEntry || path.from == removedEntry) {
			m.mu.Unlock()
			t.Fatal("revoked endpoint in new media group")
		}
	}
	m.mu.Unlock()
	for i := range 9 {
		m.checkEvents(i, "verified")
	}
	m.join(10)
	replacement := append(all[:9:9], extra)
	if current := m.readyRoster(replacement, 36); current == group || current == next {
		t.Fatal("replacement reused the old group")
	}
	for i := range 9 {
		m.checkEvents(i, "verified", "limited")
	}
	m.checkEvents(10)
	t.Log("replacement admitted, 36/45, nine warnings and no warning for the new endpoint")
	m.end()
}
