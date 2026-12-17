//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/fxamacker/cbor/v2"
	"github.com/gorilla/websocket"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"golang.org/x/net/http2"
)

const cborType = "application/cbor"
const seqType = "application/cbor-seq"
const signalType = "application/vnd.chirp.signal"

type tunnel struct {
	log         *clientLog
	clock       *networkClock
	site        site
	core        *core
	gen, expiry uint64
	outer       *http.Client
	h2          *http2.ClientConn
	stream      *recordStream
	once        sync.Once
}

func outerTransport() *http.Transport {
	return &http.Transport{Proxy: http.ProxyFromEnvironment, DialContext: (&net.Dialer{Timeout: 10 * time.Second, KeepAlive: 25 * time.Second}).DialContext,
		TLSClientConfig: &tls.Config{MinVersion: tls.VersionTLS12}, TLSHandshakeTimeout: 10 * time.Second, ResponseHeaderTimeout: 20 * time.Second,
		DisableCompression: true, MaxResponseHeaderBytes: 32 << 10, IdleConnTimeout: 45 * time.Second, MaxConnsPerHost: 8}
}
func limited(body io.Reader, n int) ([]byte, error) {
	b, err := io.ReadAll(io.LimitReader(body, int64(n)+1))
	if err != nil {
		return nil, err
	}
	if len(b) > n {
		return nil, invalid
	}
	return b, nil
}
func dial(ctx context.Context, s site, floor uint64, tr *http.Transport) (*tunnel, error) {
	ctx, stop := context.WithTimeout(ctx, 20*time.Second)
	defer stop()
	c, err := newCore(s)
	if err != nil {
		return nil, err
	}
	t := &tunnel{site: s, core: c, outer: &http.Client{Transport: tr, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}}
	done := false
	defer func() {
		if !done {
			t.close()
		}
	}()
	req, err := http.NewRequestWithContext(ctx, "GET", s.Origin+"/.well-known/chirp/v6", nil)
	if err != nil {
		return nil, invalid
	}
	req.Header.Set("Accept", cborType)
	resp, err := t.outer.Do(req)
	if err != nil {
		return nil, offline
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 || resp.Header.Get("Content-Type") != cborType {
		return nil, failure("INVALID_SERVER_CONFIGURATION")
	}
	data, err := limited(resp.Body, maxResponse)
	if err != nil {
		return nil, err
	}
	var d authorization.Discovery
	if unpack(data, &d) != nil || len(d.OnlineDER) == 0 || !bytes.Equal(digest(d.Root), s.Pin) {
		return nil, changed
	}
	generation, err := c.call(tlsStart, s.Pin, d.Root, d.RootDER, d.Delegation, d.Manifest, scalar(floor))
	if err != nil || len(generation) != 8 {
		return nil, failure("SERVER_CONFIGURATION_CHANGED")
	}
	t.gen = binary.BigEndian.Uint64(generation)
	if t.gen < floor || t.gen == 0 {
		return nil, stale
	}
	dialer := websocket.Dialer{Proxy: tr.Proxy, NetDialContext: tr.DialContext, TLSClientConfig: tr.TLSClientConfig.Clone(), HandshakeTimeout: 10 * time.Second}
	ws, response, err := dialer.DialContext(ctx, "wss"+strings.TrimPrefix(s.Origin, "https")+"/v6/tunnel", nil)
	if response != nil {
		response.Body.Close()
	}
	if err != nil {
		return nil, offline
	}
	ws.SetReadLimit(256 << 10)
	r := &recordStream{Conn: ws.UnderlyingConn(), ws: ws, core: c}
	t.stream = r
	abort := context.AfterFunc(ctx, func() { ws.Close() })
	defer abort()
	if err = ws.SetReadDeadline(time.Now().Add(10 * time.Second)); err != nil {
		return nil, err
	}
	if err = r.drain(); err != nil {
		return nil, err
	}
	for {
		if err = r.feed(); err != nil {
			return nil, err
		}
		binding, e := c.call(tlsBinding)
		if e == nativeError {
			return nil, e
		}
		if e == nil {
			if len(binding) != 48 {
				return nil, invalid
			}
			clear(binding)
			break
		}
	}
	expiry, err := c.call(onlineExpiry)
	if err != nil || len(expiry) != 8 {
		return nil, invalid
	}
	t.expiry = binary.BigEndian.Uint64(expiry)
	if t.expiry <= uint64(time.Now().Unix()) {
		return nil, stale
	}
	if err = ws.SetReadDeadline(time.Time{}); err != nil {
		return nil, err
	}
	t.h2, err = (&http2.Transport{DisableCompression: true, ReadIdleTimeout: 20 * time.Second, PingTimeout: 10 * time.Second, WriteByteTimeout: 15 * time.Second, MaxHeaderListSize: 32 << 10}).NewClientConn(r)
	if err != nil {
		return nil, offline
	}
	// No caller (including automatic login) can acquire the tunnel until
	// its first HTTP/2 exchange has succeeded within the dial deadline.
	if err = t.checkProfile(ctx); err != nil {
		return nil, err
	}
	if !abort() {
		return nil, offline
	}
	done = true
	return t, nil
}

func (t *tunnel) checkProfile(ctx context.Context) error {
	const mismatch = failure("PROFILE_MISMATCH")
	want := pack(obj{"profile": httpapi.ApplicationProfile})
	body, err := t.request(ctx, httpapi.ProfilePath, want, "", false)
	if err != nil {
		// Before login an old gateway can answer DENIED even for an
		// unknown path. Only classify that as incompatibility here.
		var response *serviceError
		if err == invalid || errors.As(err, &response) && (response.status == 501 || response.status < 500 && !transient(err)) {
			return mismatch
		}
		return err
	}
	defer body.Close()
	got, err := limited(body, len(want))
	if err != nil && err != invalid {
		return err
	}
	if !bytes.Equal(got, want) {
		return mismatch
	}
	return nil
}

func (t *tunnel) close() {
	t.once.Do(func() {
		if t.stream != nil {
			t.stream.ws.Close()
		}
		if t.h2 != nil {
			t.h2.Close()
		}
		t.outer.CloseIdleConnections()
		t.core.close()
	})
}

// A WebSocket message is not a TLS record or an HTTP/2 frame. Writes and
// handshake responses must leave in the exact order produced by rustls.
type recordStream struct {
	net.Conn
	ws    *websocket.Conn
	core  *core
	send  sync.Mutex
	plain bytes.Buffer
}

func (s *recordStream) sendRecords(data []byte) error {
	for len(data) > 0 {
		n := min(len(data), 64<<10)
		if e := s.ws.SetWriteDeadline(time.Now().Add(12 * time.Second)); e != nil {
			return e
		}
		if e := s.ws.WriteMessage(websocket.BinaryMessage, data[:n]); e != nil {
			return e
		}
		data = data[n:]
	}
	return nil
}
func (s *recordStream) drain() error {
	data, e := s.core.call(tlsDrain)
	if e != nil {
		return e
	}
	return s.sendRecords(data)
}
func (s *recordStream) feed() error {
	kind, data, err := s.ws.ReadMessage()
	if err != nil {
		return err
	}
	if kind != websocket.BinaryMessage || len(data) == 0 {
		return invalid
	}
	s.send.Lock()
	defer s.send.Unlock()
	for len(data) > 0 {
		n := min(len(data), 64<<10)
		out, e := s.core.call(tlsFeed, data[:n])
		if e != nil {
			return e
		}
		s.plain.Write(out)
		clear(out)
		if e = s.drain(); e != nil {
			return e
		}
		data = data[n:]
	}
	return nil
}
func (s *recordStream) Read(p []byte) (int, error) {
	for s.plain.Len() == 0 {
		if err := s.feed(); err != nil {
			return 0, err
		}
	}
	return s.plain.Read(p)
}
func (s *recordStream) Write(p []byte) (int, error) {
	s.send.Lock()
	defer s.send.Unlock()
	written := 0
	for len(p) > 0 {
		n := min(len(p), 32<<10)
		data, err := s.core.call(tlsSend, p[:n])
		if err != nil {
			return written, err
		}
		if err = s.sendRecords(data); err != nil {
			return written, err
		}
		written += n
		p = p[n:]
	}
	return written, nil
}

func serviceFailure(status int, b []byte) error {
	code := failure("REQUEST_FAILED")
	var v string
	if unpack(b, &v) == nil {
		switch v {
		case "PROFILE_REQUIRED", "PROFILE_MISMATCH", "DIRECTORY_LIMIT",
			"INVALID", "BUSY", "DENIED", "NOT_FOUND", "LOGIN_EXPIRED", "CONFLICT", "SAS_PEER_BUSY", "ROOM_FULL", "MAINTENANCE", "RESERVED_NICKNAME", "INTERNAL", "ATTACHMENT_QUOTA", "ATTACHMENT_EXPIRED", "ATTACHMENT_PENDING", "ATTACHMENT_CANCELLED", "ATTACHMENT_UNAVAILABLE", "ATTACHMENT_BUSY", "ATTACHMENT_INVALID", "ATTACHMENT_CONFLICT":
			code = failure(v)
		}
	}
	return &serviceError{status, code, b}
}
func (t *tunnel) request(ctx context.Context, path string, data []byte, intent string, stream bool) (io.ReadCloser, error) {
	if len(data) > maxResponse || len(data) == 0 || !strings.HasPrefix(path, "/") || strings.ContainsAny(path, "?#%") {
		return nil, invalid
	}
	req, e := http.NewRequestWithContext(ctx, "POST", t.site.Origin+path, bytes.NewReader(data))
	if e != nil {
		return nil, invalid
	}
	req.Header.Set("Content-Type", cborType)
	if intent != "" {
		req.Header.Set("Chirp-Intent", intent)
	}
	resp, e := t.h2.RoundTrip(req)
	if e != nil {
		return nil, e
	}
	expected := cborType
	if stream {
		expected = seqType
	}
	if resp.StatusCode != 200 {
		defer resp.Body.Close()
		b, e := limited(resp.Body, maxResponse)
		if e != nil {
			return nil, e
		}
		if resp.Header.Get("Content-Type") != cborType {
			b = nil
		}
		return nil, serviceFailure(resp.StatusCode, b)
	}
	if resp.Header.Get("Content-Type") != expected || len(resp.Header.Values("Content-Type")) != 1 {
		resp.Body.Close()
		return nil, invalid
	}
	if path == "/status/targets" && resp.ContentLength > httpapi.MaxDirectoryBytes {
		resp.Body.Close()
		return nil, directoryLimit
	}
	return resp.Body, nil
}
func (t *tunnel) postBytes(ctx context.Context, path string, data []byte, intent string, dst any) (err error) {
	if op, ok := networkActions[path]; ok {
		finish := t.log.measure(op)
		defer func() { finish(err) }()
	}
	limit := 12 * time.Second
	if path == "/sas/next" {
		limit = 26 * time.Second
	}
	ctx, cancel := context.WithTimeout(ctx, limit)
	defer cancel()
	body, err := t.request(ctx, path, data, intent, false)
	if err != nil {
		return err
	}
	defer body.Close()
	raw, err := limited(body, maxResponse)
	if err != nil {
		return err
	}
	defer clear(raw)
	if dst == nil {
		if !bytes.Equal(raw, []byte{0xa0}) {
			return invalid
		}
		return nil
	}
	return unpack(raw, dst)
}
func (t *tunnel) post(ctx context.Context, path string, args, dst any) error {
	if args == nil {
		args = obj{}
	}
	raw, err := enc.Marshal(args)
	if err != nil {
		return invalid
	}
	// HTTP/2 can finish a request body asynchronously after RoundTrip returns.
	return t.postBytes(ctx, path, raw, "", dst)
}

// A finite response has a single deadline through the final transport EOF.
// A subscription, by contrast, treats every EOF as a disconnection.
func (t *tunnel) statusTargets(ctx context.Context, own *device) ([]store.StatusAccount, error) {
	ctx, cancel := context.WithTimeout(ctx, httpapi.DirectoryTimeout)
	defer cancel()
	body, err := t.request(ctx, "/status/targets", pack(obj{}), "", true)
	if err == invalid {
		return nil, directoryInvalid
	}
	if err != nil {
		return nil, err
	}
	defer body.Close()
	return readDirectory(ctx, body, own)
}

// Bound the unfinished tail as well as each decoded event. A CBOR header
// claiming an enormous byte string must never force a matching allocation.
func readEvents[T any](ctx context.Context, t *tunnel, path string, args any, consume func(T) error) error {
	body, err := t.request(ctx, path, pack(args), "", true)
	if err != nil {
		return err
	}
	defer body.Close()
	tail := make([]byte, 0, 32<<10)
	block := make([]byte, 16<<10)
	for {
		n, e := body.Read(block)
		tail = append(tail, block[:n]...)
		for len(tail) > 0 {
			var event T
			var raw cbor.RawMessage
			rest, err := dec.UnmarshalFirst(tail, &raw)
			if err == io.ErrUnexpectedEOF {
				break
			}
			if err != nil || unpack(raw, &event) != nil {
				return invalid
			}
			if err = consume(event); err != nil {
				return err
			}
			tail = rest
		}
		if len(tail) > maxResponse {
			return invalid
		}
		if e != nil {
			return e
		}
	}
}
