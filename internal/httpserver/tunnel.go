package httpserver

import (
	"context"
	"crypto/tls"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/logging"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"golang.org/x/net/http2"
)

// WebSocket messages carry arbitrary fragments of the TLS byte stream.
// Use the underlying socket only for addresses, deadlines and close.
type binaryStream struct {
	net.Conn
	ws            *websocket.Conn
	reader        io.Reader
	writeDeadline atomic.Pointer[time.Time]
}

// Gorilla reapplies its own deadline on every message. Also update the
// underlying socket so a concurrent deadline can interrupt a blocked write.
func (s *binaryStream) SetWriteDeadline(t time.Time) error {
	s.writeDeadline.Store(&t)
	return s.Conn.SetWriteDeadline(t)
}

func (s *binaryStream) SetDeadline(t time.Time) error {
	return errors.Join(s.SetReadDeadline(t), s.SetWriteDeadline(t))
}

func (s *binaryStream) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	for {
		if s.reader == nil {
			kind, r, err := s.ws.NextReader()
			if err != nil {
				return 0, err
			}
			if kind != websocket.BinaryMessage {
				return 0, errors.New("binary tunnel required")
			}
			s.reader = r
		}
		n, err := s.reader.Read(p)
		if err != io.EOF {
			return n, err
		}
		s.reader = nil
		if n != 0 {
			return n, nil
		}
	}
}

func (s *binaryStream) Write(p []byte) (int, error) {
	written := 0
	for len(p) > 0 {
		if deadline := s.writeDeadline.Load(); deadline != nil {
			if err := s.ws.SetWriteDeadline(*deadline); err != nil {
				return written, err
			}
		}
		n := min(len(p), 64<<10)
		if err := s.ws.WriteMessage(websocket.BinaryMessage, p[:n]); err != nil {
			return written, err
		}
		written += n
		p = p[n:]
	}
	return written, nil
}

func innerTLS(keys *authorization.Server) *tls.Config {
	origin, _ := url.Parse(keys.Instance.Site.Origin)
	host := origin.Hostname()
	if net.ParseIP(host) != nil {
		host = ""
	}
	cert := keys.Certificate
	// Go 1.27 restricts server signatures on Certificate. TLS 1.3 ignores
	// Config.CipherSuites, so reject non-singleton offers before selection.
	cert.SupportedSignatureAlgorithms = []tls.SignatureScheme{tls.MLDSA87}
	return &tls.Config{
		MinVersion: tls.VersionTLS13, MaxVersion: tls.VersionTLS13, CurvePreferences: []tls.CurveID{tls.MLKEM1024},
		ClientAuth: tls.NoClientCert, SessionTicketsDisabled: true, NextProtos: []string{"h2"}, Certificates: []tls.Certificate{cert},
		GetConfigForClient: func(h *tls.ClientHelloInfo) (*tls.Config, error) {
			if !strings.EqualFold(h.ServerName, host) || !slices.Equal(h.SupportedVersions, []uint16{tls.VersionTLS13}) ||
				!slices.Equal(h.SupportedCurves, []tls.CurveID{tls.MLKEM1024}) ||
				!slices.Equal(h.SignatureSchemes, []tls.SignatureScheme{tls.MLDSA87}) ||
				!slices.Equal(h.CipherSuites, []uint16{tls.TLS_AES_256_GCM_SHA384}) ||
				!slices.Equal(h.SupportedProtos, []string{"h2"}) || slices.Contains(h.Extensions, 35) || slices.Contains(h.Extensions, 41) || slices.Contains(h.Extensions, 42) {
				return nil, errors.New("invalid Chirp TLS offer")
			}
			return nil, nil
		},
		VerifyConnection: func(c tls.ConnectionState) error {
			if c.Version != tls.VersionTLS13 || c.CurveID != tls.MLKEM1024 || c.CipherSuite != tls.TLS_AES_256_GCM_SHA384 ||
				c.NegotiatedProtocol != "h2" || c.DidResume || len(c.PeerCertificates) != 0 || !time.Now().Before(cert.Leaf.NotAfter) {
				return errors.New("invalid Chirp TLS session")
			}
			return nil
		},
	}
}

// net/http stops tracking a connection after WebSocket hijacking. Wait for
// the tunnel's final SQLite transaction before the owner closes the database.
type Gateway struct {
	http.HandlerFunc
	mu         sync.Mutex
	stop       context.CancelFunc
	active     sync.WaitGroup
	cleanupErr error
	closeOnce  sync.Once
	closeAPI   func() error
}

func (g *Gateway) Close() error {
	g.mu.Lock()
	g.stop()
	g.mu.Unlock()
	g.active.Wait()
	g.closeOnce.Do(func() { g.cleanupErr = errors.Join(g.cleanupErr, g.closeAPI()) })
	return g.cleanupErr
}

func NewGateway(ctx context.Context, db *store.Store, keys *authorization.Server, logger *slog.Logger) (*Gateway, error) {
	discovery, err := httprequest.Encode(keys.Public)
	if err != nil {
		return nil, err
	}
	bindingContext, err := keys.Instance.Site.ExporterContext()
	if err != nil {
		return nil, err
	}
	cfg := innerTLS(keys)
	api, err := httpapi.New(db, keys, logger)
	if err != nil {
		return nil, err
	}
	if err := db.ResetRuntime(ctx); err != nil {
		return nil, errors.Join(err, api.Close())
	}
	h2 := &http2.Server{
		// A new device has no lobby stream while the user compares codes.
		// Its pairing is bound to this tunnel and cannot move to a new one.
		IdleTimeout:          store.PairingLifetime,
		ReadIdleTimeout:      20 * time.Second,
		PingTimeout:          10 * time.Second,
		WriteByteTimeout:     15 * time.Second,
		MaxConcurrentStreams: 32,
		MaxReadFrameSize:     256 << 10,
	}
	upgrade := websocket.Upgrader{HandshakeTimeout: 10 * time.Second}
	lifetime, stop := context.WithCancel(context.Background())
	g := &Gateway{stop: stop, closeAPI: api.Close}
	g.active.Go(func() { api.Run(lifetime) })
	g.HandlerFunc = func(w http.ResponseWriter, r *http.Request) {
		g.mu.Lock()
		if lifetime.Err() != nil {
			g.mu.Unlock()
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		g.active.Add(1)
		g.mu.Unlock()
		defer g.active.Done()
		if strings.HasPrefix(r.URL.Path, "/v6/transfers/") {
			if !time.Now().Before(keys.Certificate.Leaf.NotAfter) || db.CurrentGeneration(r.Context(), keys.Instance.Generation) != nil {
				w.WriteHeader(http.StatusServiceUnavailable)
				return
			}
			ctx, cancel := context.WithCancel(r.Context())
			defer cancel()
			detach := context.AfterFunc(lifetime, cancel)
			defer detach()
			api.Chunk(w, r.WithContext(ctx))
			return
		}
		if r.URL.RawPath != "" || r.URL.RawQuery != "" {
			http.NotFound(w, r)
			return
		}
		if (r.Method == http.MethodGet || r.Method == http.MethodHead) && serveHome(w, r) {
			return
		}
		if r.Method != http.MethodGet {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		switch r.URL.Path {
		case "/livez":
			w.WriteHeader(http.StatusOK)
			return
		case "/healthz", "/.well-known/chirp/v6", "/v6/tunnel":
			if !time.Now().Before(keys.Certificate.Leaf.NotAfter) || db.CurrentGeneration(r.Context(), keys.Instance.Generation) != nil {
				w.WriteHeader(http.StatusServiceUnavailable)
				return
			}
		default:

			http.NotFound(w, r)
			return
		}
		switch r.URL.Path {
		case "/healthz":
			w.WriteHeader(http.StatusOK)
		case "/.well-known/chirp/v6":
			w.Header().Set("Content-Type", "application/cbor")
			_, _ = w.Write(discovery)
		case "/v6/tunnel":
			ws, err := upgrade.Upgrade(w, r, nil)
			if err != nil {
				return
			}
			defer ws.Close()
			closeSocket := func() { _ = ws.Close() }
			stopRequest := context.AfterFunc(r.Context(), closeSocket)
			defer stopRequest()
			stopShutdown := context.AfterFunc(lifetime, closeSocket)
			defer stopShutdown()
			ws.SetReadLimit(256 << 10)
			stream := &binaryStream{Conn: ws.UnderlyingConn(), ws: ws}
			conn := tls.Server(stream, cfg)
			ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
			err = conn.HandshakeContext(ctx)
			cancel()
			if err != nil {
				return
			}
			state := conn.ConnectionState()
			binding, err := state.ExportKeyingMaterial(identity.ExporterLabel, bindingContext, 48)
			if err != nil {
				return
			}
			tunnel := api.Open(binding)
			defer func() {
				if err := tunnel.Close(); err != nil {
					logger.Error("Tunnel cleanup failed", "event", "tunnel.cleanup_failed", "error_kind", logging.ErrorKind(err))
					g.mu.Lock()
					if g.cleanupErr == nil {
						g.cleanupErr = err
					}
					g.mu.Unlock()
				}
			}()
			h2.ServeConn(conn, &http2.ServeConnOpts{Context: r.Context(), Handler: tunnel})
		}
	}
	return g, nil
}
