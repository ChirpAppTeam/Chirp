//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha512"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"net"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
)

type obj = map[string]any

type failure string

func (e failure) Error() string { return string(e) }

const (
	invalid     failure = "INVALID"
	stale       failure = "AUTHORIZATION_STALE"
	changed     failure = "IDENTITY_CHANGED"
	denied      failure = "DENIED"
	revoked     failure = "IDENTITY_BLACKLISTED"
	offline     failure = "CONNECTION_LOST"
	busy        failure = "BUSY"
	storeError  failure = "IDENTITY_STORE_UNAVAILABLE"
	noLogin     failure = "LOGIN_REQUIRED"
	noRoom      failure = "ROOM_UNAVAILABLE"
	noPermit    failure = "CONTENT_PAUSED"
	nativeError failure = "NATIVE_FAILURE"
	noFile      failure = "ATTACHMENT_UNAVAILABLE"
)

type serviceError struct {
	status int
	code   failure
	wire   []byte
}

func (e *serviceError) Error() string { return e.code.Error() }
func (e *serviceError) Unwrap() error { return e.code }
func status(err error, code int) bool {
	var e *serviceError
	return errors.As(err, &e) && e.status == code
}
func errorCode(err error) string {
	var code failure
	if errors.As(err, &code) {
		return string(code)
	}
	return string(offline)
}
func transient(err error) bool {
	var e *serviceError
	if errors.As(err, &e) {
		return e.status == 408 || e.status == 429 || e.status >= 500 && e.code != "MAINTENANCE"
	}
	var f failure
	return err != nil && (!errors.As(err, &f) || f == offline)
}

const maxResponse = 257 << 10

var enc = mustMode(cbor.CoreDetEncOptions().EncMode())
var dec = mustMode(cbor.DecOptions{
	DupMapKey: cbor.DupMapKeyEnforcedAPF, IndefLength: cbor.IndefLengthForbidden,
	TagsMd: cbor.TagsForbidden, MaxNestedLevels: 16, MaxMapPairs: 64, MaxArrayElements: 8192,
	ExtraReturnErrors: cbor.ExtraDecErrorUnknownField,
}.DecMode())

func mustMode[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}

// Only used with fixed wire types. Every decoded object has one canonical
// encoding, including required zero values, byte strings and embedded arrays.
func pack(v any) []byte {
	b, err := enc.Marshal(v)
	if err != nil {
		panic("unsupported wire type")
	}
	return b
}
func array(parts ...any) []byte { return pack(parts) }
func unpack(data []byte, dst any) error {
	if len(data) == 0 || len(data) > maxResponse || dec.Unmarshal(data, dst) != nil {
		return invalid
	}
	again, err := enc.Marshal(dst)
	if err != nil || !bytes.Equal(data, again) {
		return invalid
	}
	return nil
}
func fields(b []byte, dst ...any) error {
	var row []cbor.RawMessage
	if unpack(b, &row) != nil || len(row) != len(dst) {
		return invalid
	}
	for i, v := range dst {
		if unpack(row[i], v) != nil {
			return invalid
		}
	}
	return nil
}
func scalar(v uint64) []byte { return binary.BigEndian.AppendUint64(nil, v) }
func digest(b []byte) []byte { h := sha512.Sum384(b); return h[:] }
func hx(b []byte) string     { return hex.EncodeToString(b) }
func id() []byte             { b := make([]byte, 32); rand.Read(b); return b }
func unhex(s string, n int) []byte {
	if len(s) != n*2 || s != strings.ToLower(s) {
		return nil
	}
	b, e := hex.DecodeString(s)
	if e != nil {
		return nil
	}
	return b
}
func key(s string) []byte { return unhex(s, 32) }
func b64(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }
func un64(s string, n int) []byte {
	b, err := base64.RawURLEncoding.Strict().DecodeString(s)
	if err != nil || len(b) != n || b64(b) != s {
		return nil
	}
	return b
}
func cryptBox(secret, data, aad []byte, seal bool) ([]byte, error) {
	if len(secret) != 32 {
		return nil, invalid
	}
	block, err := aes.NewCipher(secret)
	if err != nil {
		return nil, invalid
	}
	g, err := cipher.NewGCMWithRandomNonce(block)
	if err != nil {
		return nil, invalid
	}
	if seal {
		return g.Seal(nil, nil, data, aad), nil
	}
	out, err := g.Open(nil, nil, data, aad)
	if err != nil {
		return nil, invalid
	}
	return out, nil
}

type site struct {
	Origin    string
	SID, Pin  []byte
	Authority string
}

func parseCode(raw, kind string, names ...string) (url.Values, error) {
	if len(raw) > 4096 || !strings.HasPrefix(raw, "chirp://"+kind+"?") || strings.ContainsAny(raw, "#\r\n\t") {
		return nil, invalid
	}
	q, err := url.ParseQuery(raw[len("chirp://"+kind+"?"):])
	if err != nil || len(q) != len(names) {
		return nil, invalid
	}
	for _, name := range names {
		if len(q[name]) != 1 || q.Get(name) == "" {
			return nil, invalid
		}
	}
	return q, nil
}
func parseSite(raw string) (site, error) {
	q, err := parseCode(strings.TrimSpace(raw), "connect", "v", "origin", "sid", "root")
	if err != nil || q.Get("v") != "6" {
		return site{}, failure("INVALID_SERVER_CONFIGURATION")
	}
	s := site{Origin: q.Get("origin"), SID: un64(q.Get("sid"), 32), Pin: un64(q.Get("root"), 48)}
	u, err := url.Parse(s.Origin)
	if s.SID == nil || s.Pin == nil || err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil || u.Path != "" || u.RawQuery != "" || u.Fragment != "" || u.String() != s.Origin {
		return site{}, invalid
	}
	if _, err = (identity.Site{SID: [32]byte(s.SID), Origin: s.Origin}).ExporterContext(); err != nil {
		return site{}, invalid
	}
	host := strings.ToLower(u.Hostname())
	if ip, err := netip.ParseAddr(host); err == nil {
		host = ip.Unmap().String()
	}
	port := "443"
	if u.Port() != "" {
		n, e := strconv.ParseUint(u.Port(), 10, 16)
		if e != nil || n == 0 {
			return site{}, invalid
		}
		port = strconv.Itoa(int(n))
	}
	s.Authority = net.JoinHostPort(host, port)
	return s, nil
}
func (s site) same(t site) bool {
	return s.Origin == t.Origin && bytes.Equal(s.SID, t.SID) && bytes.Equal(s.Pin, t.Pin)
}
func (s site) scope() string { return hx(digest(array(s.Origin, s.SID, s.Pin))) }
func (s site) view() obj {
	return obj{"origin": s.Origin, "sid": b64(s.SID), "fingerprint": b64(s.Pin)}
}
func (s site) link(kind string, q url.Values) string {
	q.Set("origin", s.Origin)
	q.Set("sid", b64(s.SID))
	return "chirp://" + kind + "?" + q.Encode()
}
func (s site) check(q url.Values) bool {
	return q.Get("sid") == b64(s.SID) && q.Get("origin") == s.Origin
}
func nowMS() int64 { return time.Now().UnixMilli() }
