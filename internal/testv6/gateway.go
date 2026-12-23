package testv6

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"database/sql"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/fxamacker/cbor/v2"
	"github.com/gorilla/websocket"
	"golang.org/x/net/http2"
	"golang.org/x/net/http2/hpack"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpserver"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type fieldsMap = map[string]any

func check(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}
func unpackInto(t *testing.T, wire []byte, dst any) { t.Helper(); check(t, cbor.Unmarshal(wire, dst)) }

type gatewayFixture struct {
	gateway   *httpserver.Gateway
	db        *store.Store
	server    *httptest.Server
	exe       string
	instance  store.Instance
	discovery authorization.Discovery
}

func startGateway(t *testing.T) *gatewayFixture {
	return startGatewayWith(t, nil)
}
func startGatewayWith(t *testing.T, wrap func(http.Handler) http.Handler) *gatewayFixture {
	exe := BuildBridge(t)
	dir := t.TempDir()
	db := must(store.Open(t.Context(), filepath.Join(dir, "chirp.db")))
	t.Cleanup(func() { check(t, db.Close()) })
	backup := filepath.Join(dir, "server-root.chirproot")
	i := must(authorization.Init(t.Context(), db, "https://fixture.test:443", backup, password))
	// Rotate once, remove the offline backup, then open exactly the service keys.
	check(t, authorization.Rotate(t.Context(), db, backup, password))
	check(t, os.Remove(backup))
	keys := must(authorization.Load(t.Context(), db))
	if keys.Instance.Generation != 2 || authorization.Invite(i) != authorization.Invite(keys.Instance) {
		t.Fatal("rotation changed invitation or failed to advance")
	}
	gateway := must(httpserver.NewGateway(t.Context(), db, keys, slog.Default()))
	t.Cleanup(func() { check(t, gateway.Close()) })
	var handler http.Handler = gateway
	if wrap != nil {
		handler = wrap(handler)
	}
	srv := httptest.NewTLSServer(handler)
	t.Cleanup(srv.Close)
	f := &gatewayFixture{gateway: gateway, db: db, server: srv, exe: exe, instance: keys.Instance}
	for _, path := range []string{"/livez", "/healthz", "/.well-known/chirp/v6", "/", "/assets/", "/admin", "/passkey", "/rtc", "/v5/login", "/login", "/v6/transfers/x/chunks/0"} {
		r := must(srv.Client().Get(srv.URL + path))
		data := must(io.ReadAll(r.Body))
		check(t, r.Body.Close())
		want := 404
		switch path {
		case "/":
			want = http.StatusOK
			if r.Header.Get("Content-Type") != "text/html; charset=utf-8" || !bytes.Contains(data, []byte("<title>Chirp")) {
				t.Fatal("missing Chirp homepage")
			}
		case "/livez", "/healthz":
			want = 200
		case "/.well-known/chirp/v6":
			want = 200
			unpackInto(t, data, &f.discovery)
		}
		if r.StatusCode != want {
			t.Fatalf("%s returned %d", path, r.StatusCode)
		}
	}
	return f
}

func (f *gatewayFixture) socket(t *testing.T) *websocket.Conn {
	dial := websocket.Dialer{TLSClientConfig: f.server.Client().Transport.(*http.Transport).TLSClientConfig}
	ws, _, err := dial.Dial("wss"+strings.TrimPrefix(f.server.URL, "https")+"/v6/tunnel", nil)
	check(t, err)
	t.Cleanup(func() { _ = ws.Close() })
	check(t, ws.SetReadDeadline(time.Now().Add(90*time.Second)))
	return ws
}

// A synchronous HTTP/2 peer keeps all Rust ABI calls on the test goroutine.
// The native core alone processes TLS records, verifies CertificateVerify,
// derives the exporter and answers device challenges.
type nativeTunnel struct {
	t              *testing.T
	c              *Bridge
	ws             *websocket.Conn
	plain          bytes.Buffer
	client         *http2.ClientConn
	frames         *http2.Framer
	stream         uint32
	pending, reset uint32
	revisions      map[[32]byte]uint64
}

func (n *nativeTunnel) send(wire []byte) {
	if len(wire) > 0 {
		check(n.t, n.ws.WriteMessage(websocket.BinaryMessage, wire))
	}
}
func (n *nativeTunnel) receive() []byte {
	kind, b, err := n.ws.ReadMessage()
	check(n.t, err)
	if kind != websocket.BinaryMessage {
		n.t.Fatal("non-binary response")
	}
	n.plain.Write(n.c.OK(21, b))
	n.send(n.c.OK(22))
	return b
}
func (n *nativeTunnel) Read(p []byte) (int, error) {
	for n.plain.Len() == 0 {
		n.receive()
	}
	return n.plain.Read(p)
}
func (n *nativeTunnel) Write(p []byte) (int, error) {
	n.send(n.c.OK(23, p))
	return len(p), nil
}

func (f *gatewayFixture) start(t *testing.T, c *Bridge) []byte {
	d := f.discovery
	g := c.OK(20, identity.Hash(f.instance.Root), d.Root, d.RootDER, d.Delegation, d.Manifest, scalar(2))
	equal(t, g, scalar(2))
	return c.OK(22)
}

func (f *gatewayFixture) connect(t *testing.T) *nativeTunnel {
	return f.open(t, false)
}
func (f *gatewayFixture) open(t *testing.T, multiplex bool) *nativeTunnel {
	n := f.transport(t, multiplex)
	n.declareProfile()
	return n
}

func (n *nativeTunnel) declareProfile() {
	n.t.Helper()
	form := fieldsMap{"profile": httpapi.ApplicationProfile}
	equal(n.t, n.post(httpapi.ProfilePath, form, 200), must(enc.Marshal(form)))
}

func (f *gatewayFixture) transport(t *testing.T, multiplex bool) *nativeTunnel {
	c := Launch(t, f.exe, f.instance.Site)
	n := &nativeTunnel{t: t, c: c, ws: f.socket(t), revisions: make(map[[32]byte]uint64)}
	hello := f.start(t, c)
	// Split a TLS record header across two actual WebSocket messages.
	n.send(hello[:2])
	n.send(hello[2:])
	var flight []byte
	for {
		flight = append(flight, n.receive()...)
		if binding, ok := c.Call(24); ok && len(binding) == 48 {
			break
		}
	}
	checkNegotiation(t, hello, flight)
	if multiplex {
		check(t, n.ws.SetReadDeadline(time.Time{}))
		conn := &rustConn{Conn: n.ws.UnderlyingConn(), ws: n.ws, core: c}
		n.client = must((&http2.Transport{}).NewClientConn(conn))
		t.Cleanup(func() { _ = n.client.Close() })
		return n
	}
	n.frames = http2.NewFramer(n, n)
	n.frames.ReadMetaHeaders = hpack.NewDecoder(4096, nil)
	_, err := io.WriteString(n, http2.ClientPreface)
	check(t, err)
	check(t, n.frames.WriteSettings())
	return n
}

func (n *nativeTunnel) headers(path, challenge string, expect bool) {
	var block bytes.Buffer
	h := hpack.NewEncoder(&block)
	for _, f := range [][2]string{{":method", "POST"}, {":scheme", "https"}, {":authority", "fixture.test:443"}, {":path", path}, {"content-type", "application/cbor"}, {"chirp-intent", challenge}} {
		check(n.t, h.WriteField(hpack.HeaderField{Name: f[0], Value: f[1], Sensitive: true}))
	}
	if expect {
		check(n.t, h.WriteField(hpack.HeaderField{Name: "expect", Value: "100-continue", Sensitive: true}))
	}
	n.stream = (n.stream + 1) | 1
	check(n.t, n.frames.WriteHeaders(http2.HeadersFrameParam{StreamID: n.stream, BlockFragment: block.Bytes(), EndHeaders: true}))
}

func (n *nativeTunnel) roundTrip(ctx context.Context, path, challenge string, wire []byte, want int) (io.ReadCloser, error) {
	r, err := http.NewRequestWithContext(ctx, "POST", "https://fixture.test:443"+path, bytes.NewReader(wire))
	if err != nil {
		return nil, err
	}
	r.Header.Set("Content-Type", "application/cbor")
	if challenge != "" {
		r.Header.Set("Chirp-Intent", challenge)
	}
	resp, err := n.client.RoundTrip(r)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	if path == httpapi.ProfilePath && resp.Header.Get("Content-Type") != "application/cbor" {
		resp.Body.Close()
		return nil, fmt.Errorf("unexpected profile response type")
	}
	if resp.StatusCode != want {
		resp.Body.Close()
		return nil, fmt.Errorf("%s returned %d, want %d", path, resp.StatusCode, want)
	}
	return resp.Body, nil
}

// Concurrent room reservations report errors on the test goroutine.
func (n *nativeTunnel) exchangeHTTP2(path, challenge string, wire []byte, want int) ([]byte, error) {
	body, err := n.roundTrip(n.t.Context(), path, challenge, wire, want)
	if err != nil {
		return nil, err
	}
	defer body.Close()
	return io.ReadAll(body)
}

func (n *nativeTunnel) request(path, challenge string, body any, want int) []byte {
	n.t.Helper()
	wire := must(enc.Marshal(body))
	if n.client != nil {
		data, err := n.exchangeHTTP2(path, challenge, wire, want)
		check(n.t, err)
		return data
	}
	n.headers(path, challenge, false)
	for len(wire) > 0 {
		size := min(len(wire), 16384)
		check(n.t, n.frames.WriteData(n.stream, size == len(wire), wire[:size]))
		wire = wire[size:]
	}
	var out []byte
	status := 0
	for {
		frame, err := n.frames.ReadFrame()
		check(n.t, err)
		end := false
		switch v := frame.(type) {
		case *http2.PingFrame:
			if !v.IsAck() {
				check(n.t, n.frames.WritePing(true, v.Data))
			}
		case *http2.SettingsFrame:
			if !v.IsAck() {
				check(n.t, n.frames.WriteSettingsAck())
			}
		case *http2.MetaHeadersFrame:
			if v.StreamID != n.stream {
				n.t.Fatalf("%s: status %s on stream %d, want stream %d", path, v.PseudoValue("status"), v.StreamID, n.stream)
			}
			if path == httpapi.ProfilePath {
				contentType := ""
				for _, field := range v.RegularFields() {
					if field.Name == "content-type" {
						contentType = field.Value
					}
				}
				if contentType != "application/cbor" {
					n.t.Fatal("unexpected profile response type")
				}
			}
			status = must(strconv.Atoi(v.PseudoValue("status")))
			end = v.StreamEnded()
		case *http2.DataFrame:
			if v.StreamID != n.stream {
				n.t.Fatal("unexpected response stream")
			}
			out = append(out, v.Data()...)
			end = v.StreamEnded()
			if len(v.Data()) > 0 {
				check(n.t, n.frames.WriteWindowUpdate(0, uint32(len(v.Data()))))
			}
		case *http2.RSTStreamFrame:
			if v.StreamID != n.pending {
				n.t.Fatalf("%s failed: %v", path, v)
			}
			n.reset = v.StreamID
		case *http2.GoAwayFrame:
			n.t.Fatalf("%s failed: %v", path, v)
		}
		if end {
			break
		}
	}
	if status != want {
		n.t.Fatalf("%s returned %d, want %d (response length %d)", path, status, want, len(out))
	}
	return out
}

// Wait for the server to start reading the body, then leave it blocked.
func (n *nativeTunnel) stallUpload() {
	n.headers("/profile/avatar/set", "", true)
	n.pending = n.stream
	for {
		frame, err := n.frames.ReadFrame()
		check(n.t, err)
		switch v := frame.(type) {
		case *http2.MetaHeadersFrame:
			if v.StreamID != n.pending || v.PseudoValue("status") != "100" {
				n.t.Fatal("expected 100 Continue", v)
			}
			return
		case *http2.WindowUpdateFrame:
		default:
			n.t.Fatalf("unexpected upload frame %v", v)
		}
	}
}

func (n *nativeTunnel) expectReset() {
	check(n.t, n.ws.SetReadDeadline(time.Now().Add(3*time.Second)))
	for n.reset != n.pending {
		frame, err := n.frames.ReadFrame()
		check(n.t, err)
		switch v := frame.(type) {
		case *http2.RSTStreamFrame:
			if v.StreamID != n.pending {
				n.t.Fatal("wrong stream reset", v)
			}
			n.reset = v.StreamID
		case *http2.WindowUpdateFrame:
		default:
			n.t.Fatalf("expected reset of stalled upload, got %v", v)
		}
	}
	n.pending, n.reset = 0, 0
	check(n.t, n.ws.SetReadDeadline(time.Now().Add(90*time.Second)))
}
func (n *nativeTunnel) post(path string, body any, want int) []byte {
	n.t.Helper()
	return n.request(path, "", body, want)
}
func (n *nativeTunnel) intent(path string, body any) string {
	var result struct {
		Challenge string `cbor:"challenge"`
		Operation string `cbor:"operation"`
		Digest    []byte `cbor:"digest"`
	}
	unpackInto(n.t, n.post(path, body, 428), &result)
	equal(n.t, result.Digest, identity.Hash(must(enc.Marshal(body))))
	if result.Operation != path || len(result.Challenge) != 64 {
		n.t.Fatal("wrong operation challenge")
	}
	return result.Challenge
}
func (n *nativeTunnel) admin(path string, body any) []byte {
	return n.request(path, n.intent(path, body), body, 200)
}

type nativeDevice struct {
	account, root, id, secret []byte
	chain                     [][]byte
}

func (d nativeDevice) bundle() []byte { return pack(d.account, d.root, d.chain) }
func (d nativeDevice) ids() fieldsMap { return fieldsMap{"account": d.account, "device": d.id} }
func rootDevice(n *nativeTunnel, material, id []byte) nativeDevice {
	if len(material) != 96 {
		n.t.Fatal("expected root seed, sync key and account ID")
	}
	issuer := material[:32]
	return newDevice(n, material[64:], n.c.OK(3, issuer), id, issuer, [][]byte{})
}
func newDevice(n *nativeTunnel, account, root, id, issuer []byte, parents [][]byte) nativeDevice {
	secret := n.c.OK(2)
	cert := n.c.OK(5, pack(account, root, parents), issuer, id, n.c.OK(3, secret[:32]), n.c.OK(4, secret[32:96]), n.c.OK(4, secret[96:]))
	d := nativeDevice{account, root, id, secret, append(parents, cert)}
	n.c.OK(6, d.bundle())
	return d
}
func (n *nativeTunnel) challenge(path string, d nativeDevice) []byte {
	var ct []byte
	unpackInto(n.t, n.post(path+"/challenge", d.ids(), 200), &ct)
	return ct
}
func (n *nativeTunnel) mac(d nativeDevice, ct []byte) []byte {
	return n.c.OK(25, d.bundle(), d.secret[32:96], ct)
}
func (n *nativeTunnel) login(d nativeDevice) {
	mac := n.mac(d, n.challenge("/login", d))
	n.post("/login", fieldsMap{"mac": mac}, 200)
	n.post("/login", fieldsMap{"mac": mac}, 403)
	n.post("/me", fieldsMap{}, 200)
}
func applicationID() string {
	var id [32]byte
	rand.Read(id[:])
	return hex.EncodeToString(id[:])
}

func (n *nativeTunnel) register(d nativeDevice, name string) store.Request {
	var r store.Request
	id := applicationID()
	unpackInto(n.t, n.post("/register", fieldsMap{"request": id, "account": d.account, "root": d.root, "cert": d.chain[0], "name": name}, 200), &r)
	if r.ID != id || r.State != "pending" || r.Fingerprint != hex.EncodeToString(identity.Hash(d.chain[0])) {
		n.t.Fatal("registration fingerprint")
	}
	n.post("/login/challenge", d.ids(), 403)
	return r
}
func (n *nativeTunnel) activate(d nativeDevice, secret []byte) []byte {
	backup := n.c.OK(11, []byte("chirpkey"), password, secret)
	equal(n.t, n.c.OK(12, []byte("chirpkey"), password, backup), secret)
	n.post("/login/challenge", d.ids(), 403)
	n.post("/activate", fieldsMap{"mac": n.mac(d, n.challenge("/activate", d))}, 403)
	n.post("/activate", fieldsMap{"mac": n.mac(d, n.challenge("/activate", d)), "backup_confirmed": true}, 200)
	n.post("/activate/challenge", d.ids(), 403)
	return backup
}
func sealForTest(key, plain, aad []byte) []byte {
	a := must(cipher.NewGCM(must(aes.NewCipher(key))))
	nonce := make([]byte, a.NonceSize())
	rand.Read(nonce)
	return a.Seal(nonce, nonce, plain, aad)
}

func RunTunnel(t *testing.T) {
	f := startGateway(t)
	t.Run("RejectTamperingAndDowngrades", f.rejectDowngrades)
	t.Run("RegisterApproveLoginPairRevoke", f.lifecycle)
}

func (f *gatewayFixture) rejectDowngrades(t *testing.T) {
	d := f.discovery
	c := Launch(t, f.exe, f.instance.Site)
	pin := identity.Hash(f.instance.Root)
	c.Reject(20, pin, d.Root, d.RootDER, d.Delegation, corrupt(d.Manifest), scalar(2))
	c.Reject(20, pin, d.Root, d.RootDER, corrupt(d.Delegation), d.Manifest, scalar(2))
	c.Reject(20, pin, d.Root, d.RootDER, d.Delegation, d.Manifest, scalar(3))
	hello := f.start(t, c)
	// Offsets into the real Rust ClientHello. Change one parameter at a time,
	// leaving the rest of the handshake intact. The gateway must reject the
	// offer before sending ServerHello, not just fail a later transcript MAC.
	pos := 5 + 4 + 2 + 32
	pos += 1 + int(hello[pos])
	if binary.BigEndian.Uint16(hello[pos:]) != 2 || binary.BigEndian.Uint16(hello[pos+2:]) != 0x1302 {
		t.Fatal("unexpected cipher offer")
	}
	cipherPos := pos + 2
	pos += 4
	pos += 1 + int(hello[pos])
	end := pos + 2 + int(binary.BigEndian.Uint16(hello[pos:]))
	pos += 2
	ext := map[uint16]int{}
	for pos < end {
		id := binary.BigEndian.Uint16(hello[pos:])
		size := int(binary.BigEndian.Uint16(hello[pos+2:]))
		ext[id] = pos + 4
		pos += 4 + size
	}
	for _, tc := range []struct {
		name     string
		offset   int
		from, to uint16
	}{
		{"AES128", cipherPos, 0x1302, 0x1301}, {"X25519", ext[10] + 2, 0x0202, 0x001d}, {"Ed25519", ext[13] + 2, 0x0906, 0x0807},
		{"TLS12", ext[43] + 1, 0x0304, 0x0303}, {"ALPN", ext[16] + 3, 0x6832, 0x6831},
	} {
		t.Run(tc.name, func(t *testing.T) {
			bad := bytes.Clone(hello)
			if binary.BigEndian.Uint16(bad[tc.offset:]) != tc.from {
				t.Fatal("wrong source field")
			}
			binary.BigEndian.PutUint16(bad[tc.offset:], tc.to)
			ws := f.socket(t)
			check(t, ws.WriteMessage(websocket.BinaryMessage, bad))
			_, wire, err := ws.ReadMessage()
			check(t, err)
			if len(wire) < 7 || wire[0] != 21 || wire[5] != 2 {
				t.Fatal("expected fatal TLS alert")
			}
		})
	}
	ws := f.socket(t)
	check(t, ws.WriteMessage(websocket.TextMessage, hello))
	if _, _, err := ws.ReadMessage(); err == nil || !websocket.IsCloseError(err, websocket.CloseAbnormalClosure, websocket.CloseUnsupportedData) {
		t.Fatalf("text frame accepted or timed out: %v", err)
	}
}

func (f *gatewayFixture) selfDeletion(t *testing.T, a *nativeTunnel, admin nativeDevice) {
	b := f.connect(t)
	b.post("/account/delete/challenge", fieldsMap{}, 403)
	b.post("/account/delete", fieldsMap{"mac": seed(74)}, 403)
	root := b.c.OK(1)
	owner := rootDevice(b, root, seed(71))
	r := b.register(owner, "Self deletion")
	a.admin("/admin/approve", fieldsMap{"request": r.ID, "fingerprint": r.Fingerprint})
	b.activate(owner, root)
	b.login(owner)
	proof := func(n *nativeTunnel, d nativeDevice) fieldsMap {
		var ct []byte
		unpackInto(t, n.post("/account/delete/challenge", fieldsMap{}, 200), &ct)
		return fieldsMap{"mac": n.mac(d, ct)}
	}
	// A login proof, even from this same tunnel, cannot be used for deletion.
	b.post("/account/delete", fieldsMap{"mac": b.mac(owner, b.challenge("/login", owner))}, 403)
	b.post("/account/delete/challenge", fieldsMap{"account": admin.account}, 400)
	bad := proof(b, owner)
	b.post("/account/delete", fieldsMap{"mac": bad["mac"], "account": admin.account}, 400)
	b.post("/account/delete", bad, 403)
	b.post("/me", fieldsMap{}, 200)
	valid := proof(b, owner)
	a.post("/account/delete", valid, 403)
	b.post("/account/delete", valid, 200)
	b.post("/account/delete", valid, 403)
	b.post("/me", fieldsMap{}, 403)
	b.post("/login/challenge", owner.ids(), 403)
	a.post("/status", fieldsMap{"account": owner.account, "device": owner.id, "nonce": seed(75)}, 404)
	restored := rootDevice(b, root, seed(72))
	b.post("/recover", fieldsMap{"request": applicationID(), "account": restored.account, "root": restored.root, "cert": restored.chain[0]}, 404)

	b.post("/register", fieldsMap{"request": applicationID(), "account": restored.account, "root": restored.root, "cert": restored.chain[0], "name": "Again"}, 403)
	b.post("/request", fieldsMap{"request": r.ID}, 404)
	var reason string
	unpackInto(t, a.post("/account/delete", proof(a, admin), 409), &reason)
	if reason != "LAST_ADMIN" {
		t.Fatal("wrong last administrator response", reason)
	}
	a.post("/me", fieldsMap{}, 200)
}

func (f *gatewayFixture) lifecycle(t *testing.T) {
	a, b, c := f.connect(t), f.connect(t), f.connect(t)
	root := a.c.OK(1)
	admin := rootDevice(a, root, seed(42))
	// Lose the first reply, then retrieve it using only the staged ID. No
	// other administrator exists yet to help retrieve this first receipt.
	id := applicationID()
	form := fieldsMap{"request": id, "account": admin.account, "root": admin.root, "cert": admin.chain[0], "name": "Robin"}
	a.post("/register", form, 200)
	var r store.Request
	unpackInto(t, a.post("/request", fieldsMap{"request": id}, 200), &r)
	if r.ID != id || r.State != "pending" || r.Fingerprint != hex.EncodeToString(identity.Hash(admin.chain[0])) {
		t.Fatal("first administrator could not retrieve the application")
	}
	a.post("/login/challenge", admin.ids(), 403)
	a.post("/register", form, 200)
	if err := f.db.Bootstrap(t.Context(), f.instance.Site, r.ID, "wrong"); err == nil {
		t.Fatal("wrong fingerprint accepted")
	}
	check(t, f.db.Bootstrap(t.Context(), f.instance.Site, r.ID, r.Fingerprint))
	var recoveredRequest store.Request
	unpackInto(t, a.post("/register", form, 200), &recoveredRequest)
	if recoveredRequest.ID != r.ID || recoveredRequest.State != "approved" {
		t.Fatal("first administrator retry lost the approval")
	}
	a.activate(admin, root)
	a.login(admin)
	t.Log("Rust and Go completed HTTP/2 and exporter-bound login")
	user := b.c.OK(1)
	old := rootDevice(b, user, seed(51))
	r = b.register(old, "Member")
	if err := f.db.Bootstrap(t.Context(), f.instance.Site, r.ID, r.Fingerprint); err == nil {
		t.Fatal("second bootstrap accepted")
	}
	approve := fieldsMap{"request": r.ID, "fingerprint": r.Fingerprint}
	wrongFingerprint := fieldsMap{"request": r.ID, "fingerprint": strings.Repeat("0", 96)}
	a.request("/admin/approve", a.intent("/admin/approve", approve), wrongFingerprint, 403)
	a.request("/admin/approve", a.intent("/admin/approve", wrongFingerprint), wrongFingerprint, 409)
	intent := a.intent("/admin/approve", approve)
	a.request("/admin/reject", intent, approve, 403)
	a.request("/admin/approve", intent, approve, 403)
	a.admin("/admin/approve", approve)
	file := b.activate(old, user)
	ct := b.challenge("/login", old)
	wrong := c.mac(old, ct)
	right := b.mac(old, ct)
	if bytes.Equal(right, wrong) {
		t.Fatal("different tunnels produced identical MACs")
	}
	b.post("/login", fieldsMap{"mac": wrong}, 403)
	b.post("/login", fieldsMap{"mac": right}, 403)
	b.login(old)
	b.post("/admin/members", fieldsMap{}, 403)
	syncKey := user[32:64]
	sync := sealForTest(syncKey, []byte("private trust list"), pack(old.account, 1))
	put := store.Sync{Version: 0, Sealed: sync}
	b.post("/sync/put", put, 200)
	b.post("/sync/put", put, 409)
	child := newDevice(c, old.account, old.root, seed(52), old.secret[:32], old.chain)
	transport := make([]byte, 32)
	rand.Read(transport)
	box := sealForTest(transport, syncKey, child.id)
	b.post("/pair", fieldsMap{"cert": corrupt(child.chain[1]), "box": box}, 400)
	var claim []byte
	unpackInto(t, b.post("/pair", fieldsMap{"cert": child.chain[1], "box": box}, 200), &claim)
	var paired store.Pairing
	unpackInto(t, c.post("/pair/pickup", fieldsMap{"claim": claim}, 200), &paired)
	equal(t, pack(paired.Account, paired.Root, paired.Chain), child.bundle())
	gcm := must(cipher.NewGCM(must(aes.NewCipher(transport))))
	equal(t, must(gcm.Open(nil, paired.Box[:12], paired.Box[12:], child.id)), syncKey)
	b.stallUpload()
	c.login(child)
	b.expectReset()
	c.post("/pair/pickup", fieldsMap{"claim": claim}, 404)
	b.post("/me", fieldsMap{}, 403)
	var got store.Sync
	unpackInto(t, c.post("/sync/get", fieldsMap{}, 200), &got)
	if got.Version != 1 {
		t.Fatal("sync revision lost")
	}
	equal(t, got.Sealed, sync)
	before := c.snapshot(old, false, false, nil)
	outstanding := b.mac(old, b.challenge("/login", old))
	revoke := c.c.OK(7, child.bundle(), child.secret[:32], old.bundle())
	c.post("/revoke", fieldsMap{"device": old.id, "statement": corrupt(revoke)}, 400)
	c.post("/revoke", fieldsMap{"device": old.id, "statement": revoke}, 200)
	if after := c.snapshot(old, false, true, identity.Hash(child.chain[1])); after <= before {
		t.Fatal("revocation did not advance snapshot")
	}
	b.post("/login", fieldsMap{"mac": outstanding}, 403)
	b.post("/login/challenge", old.ids(), 403)
	c.post("/me", fieldsMap{}, 200)
	c.post("/profile/name", fieldsMap{"name": "Renamed"}, 200)
	// A fresh client signs using only the original backup, even after revocation.
	b = f.connect(t)
	recovered := b.c.OK(12, []byte("chirpkey"), password, file)
	restored := rootDevice(b, recovered, seed(53))
	equal(t, restored.account, old.account)
	equal(t, restored.root, old.root)
	equal(t, recovered[32:64], syncKey)
	var recovery store.Request
	form = fieldsMap{"request": applicationID(), "account": restored.account, "root": restored.root, "cert": restored.chain[0]}
	b.post("/recover", form, 200) // The original receipt was lost.
	unpackInto(t, b.post("/recover", form, 200), &recovery)
	if recovery.ID != form["request"] || recovery.State != "pending" {
		t.Fatal("recovery retry did not find the original application")
	}
	b.post("/login/challenge", restored.ids(), 403)
	a.admin("/admin/approve", fieldsMap{"request": recovery.ID, "fingerprint": recovery.Fingerprint})
	unpackInto(t, b.post("/recover", form, 200), &recovery)
	if recovery.ID != form["request"] || recovery.State != "approved" {
		t.Fatal("approved recovery retry lost its receipt")
	}
	b.login(restored)
	c.post("/me", fieldsMap{}, 403)
	b.stallUpload()
	a.admin("/admin/ban-device", fieldsMap{"account": old.account, "device": restored.id})
	b.expectReset()
	a.snapshot(restored, false, true, nil)
	b.post("/me", fieldsMap{}, 403)
	c.login(child)
	c.stallUpload()
	a.admin("/admin/ban-account", fieldsMap{"account": old.account})
	c.expectReset()
	a.snapshot(child, true, false, nil)
	a.snapshot(old, true, true, identity.Hash(child.chain[1]))
	c.post("/me", fieldsMap{}, 403)
	c.post("/login/challenge", child.ids(), 403)
	a.admin("/admin/registration", fieldsMap{"open": false})
	nextRoot := b.c.OK(1)
	next := rootDevice(b, nextRoot, seed(61))
	b.post("/register", fieldsMap{"request": applicationID(), "account": next.account, "root": next.root, "cert": next.chain[0], "name": "Later"}, 403)
	a.admin("/admin/registration", fieldsMap{"open": true})
	rejected := b.register(next, "Later")
	a.admin("/admin/reject", fieldsMap{"request": rejected.ID, "fingerprint": rejected.Fingerprint})
	b.post("/activate/challenge", next.ids(), 403)
	a.admin("/admin/maintenance", fieldsMap{"revision": 0, "minutes": 5})
	a.admin("/admin/maintenance", fieldsMap{"revision": 1, "minutes": 0})
	var room store.RoomConfig
	unpackInto(t, a.admin("/admin/room/create", fieldsMap{"name": "Private"}), &room)
	a.admin("/admin/room/password", fieldsMap{"room": room.RoomID, "password": "room password"})
	if _, err := f.db.CheckRoomPassword(t.Context(), room.RoomID, "room password"); err != nil {
		t.Fatal(err)
	}
	a.admin("/admin/room/clear-password", fieldsMap{"room": room.RoomID})
	a.admin("/admin/room/rename", fieldsMap{"room": room.RoomID, "name": "Updated"})
	a.admin("/admin/room/delete", fieldsMap{"room": room.RoomID})
	f.selfDeletion(t, a, admin)

	// Shut down with the administrator still logged in. Close must join
	// hijacked handlers before the database or its directory can disappear.
	a.stallUpload()
	check(t, f.gateway.Close())
	db := must(sql.Open("sqlite", f.db.Path()))
	defer db.Close()
	var remaining int
	check(t, db.QueryRowContext(t.Context(), "SELECT count(*) FROM members WHERE login_id<>'' OR login_device IS NOT NULL").Scan(&remaining))
	if remaining != 0 {
		t.Fatalf("%d logins survived gateway shutdown", remaining)
	}
}

// Only the native verifier decides whether the signed snapshot is authentic.
// Compare its decoded result to the expected simulation state.
func (n *nativeTunnel) snapshot(d nativeDevice, banned, revoked bool, signer []byte) uint64 {
	t := n.t
	floor := n.revisions[[32]byte(d.account)]
	nonce := make([]byte, 32)
	rand.Read(nonce)
	body := d.ids()
	body["nonce"] = nonce
	var wire []byte
	unpackInto(t, n.post("/status", body, 200), &wire)
	verified := n.c.OK(27, wire, d.account, d.id, d.root, nonce, scalar(floor))
	var status []any
	unpackInto(t, verified, &status)
	if len(status) != 9 {
		t.Fatal("unexpected native status result")
	}
	revision, issued := status[1].(uint64), status[2].(uint64)
	equal(t, verified, pack(2, revision, issued, issued+20, issued+60, banned, revoked, []any{d.account, d.root, d.chain}, signer))
	// A signed denial advances the same account floor as a live device.
	n.revisions[[32]byte(d.account)] = revision
	n.c.Reject(27, corrupt(wire), d.account, d.id, d.root, nonce, scalar(floor))
	n.c.Reject(27, wire, d.account, d.id, d.root, corrupt(nonce), scalar(floor))
	n.c.Reject(27, wire, d.account, d.id, d.root, nonce, scalar(revision+1))
	return revision
}

// Inspect the authenticated handshake on the WebSocket itself. TLS 1.3
// encrypts CertificateVerify. The sole signature scheme offered here is
// also the only scheme the Rust verifier accepts before releasing an exporter.
func checkNegotiation(t *testing.T, client, server []byte) {
	t.Helper()
	extensions := func(b []byte) map[uint16][]byte {
		out := map[uint16][]byte{}
		for b = b[2 : 2+int(binary.BigEndian.Uint16(b))]; len(b) > 0; {
			id, size := binary.BigEndian.Uint16(b), int(binary.BigEndian.Uint16(b[2:]))
			out[id] = b[4 : 4+size]
			b = b[4+size:]
		}
		return out
	}
	body := func(b []byte, kind byte) []byte {
		if len(b) < 44 || b[0] != 22 || b[5] != kind {
			t.Fatal("missing handshake hello")
		}
		return b[44+int(b[43]):]
	}
	ch := body(client, 1)
	ch = ch[2+int(binary.BigEndian.Uint16(ch)):]
	offered := extensions(ch[1+int(ch[0]):])
	equal(t, offered[13], []byte{0, 2, 9, 6})
	signature := binary.BigEndian.Uint16(offered[13][2:])
	sh := body(server, 2)
	cipher := binary.BigEndian.Uint16(sh)
	negotiated := extensions(sh[3:])
	group := binary.BigEndian.Uint16(negotiated[51])
	version := binary.BigEndian.Uint16(negotiated[43])
	if group != 0x0202 || cipher != 0x1302 || version != 0x0304 {
		t.Fatal("wrong negotiated parameters")
	}
	t.Logf("TLS 1.3 group=0x%04x signature=0x%04x cipher=0x%04x", group, signature, cipher)
}

func equal(t *testing.T, a, b []byte) {
	t.Helper()
	if !bytes.Equal(a, b) {
		t.Fatalf("byte mismatch (lengths %d, %d)", len(a), len(b))
	}
}

func corrupt(b []byte) []byte { c := bytes.Clone(b); c[len(c)-1] ^= 1; return c }

var enc = must(cbor.CoreDetEncOptions().EncMode())
var password = []byte("fixture password")

func pack(v ...any) []byte { return must(enc.Marshal(v)) }
func seed(n byte) []byte   { return bytes.Repeat([]byte{n}, 32) }
