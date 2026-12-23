// Package httpapi serves the application protocol only on authenticated
// server-side TLS transports. Device authentication belongs to one connection.
package httpapi

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/adminhttp"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/config"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/logging"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/room"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"golang.org/x/time/rate"
)

// ApplicationProfile is the only application protocol carried over V6 TLS.
const ApplicationProfile = "chirp-room-security-v1"
const ProfilePath = "/session/profile"

type Server struct {
	sas              sasRelay
	groups           *group.Hub
	issuer           room.Issuer
	signalURL        string
	store            *store.Store
	keys             *authorization.Server
	avatarProcessing chan struct{}
	attachments      *AttachmentStorage
	logger           *slog.Logger
}

func New(db *store.Store, keys *authorization.Server, logger *slog.Logger) (*Server, error) {
	timeouts, err := config.RoomWaiting()
	if err != nil {
		return nil, err
	}
	issuer, err := room.LoadIssuer(db)
	if err != nil {
		return nil, err
	}
	dir := filepath.Dir(db.Path())
	files, err := NewAttachmentStorage(db, logger, filepath.Join(dir, "attachments"), filepath.Join(dir, "keys"))
	if err != nil {
		return nil, err
	}
	return &Server{
		store: db, keys: keys, avatarProcessing: make(chan struct{}, 2), logger: logger,
		groups: group.New(db, timeouts), attachments: files, issuer: issuer, signalURL: "ws://livekit:7880/rtc/v1",
	}, nil
}
func (s *Server) Close() error { return s.attachments.Close() }
func (s *Server) Run(ctx context.Context) {
	var workers sync.WaitGroup
	workers.Go(func() { s.groups.Run(ctx) })
	workers.Go(func() { s.attachments.Monitor(ctx) })
	workers.Go(func() { s.store.MonitorMaintenance(ctx, s.logger) })
	media := room.New("http://livekit:7880", s.issuer.APIKey, s.issuer.APISecret)
	queue := s.store.MediaCleanup(media.RemoveParticipant)
	cleanup := logging.FailureTracker{Logger: s.logger.With("module", "media"), Event: "media.cleanup"}
	t := time.NewTicker(time.Second)
	defer t.Stop()
	for ctx.Err() == nil {
		s.sas.prune(time.Now(), "")
		wake := s.store.Changes().Admissions()
		work, cancel := context.WithTimeout(ctx, 2*time.Second)
		pending, age, err := queue.Drain(work)
		cancel()
		cleanup.Observe(ctx, err, "pending", pending, "oldest_failure_ms", age.Milliseconds())
		select {
		case <-ctx.Done():
		case <-wake:
		case <-t.C:
		}
	}
	workers.Wait()
}

type Tunnel struct {
	server   *Server
	binding  []byte
	lifetime context.Context
	cancel   context.CancelFunc

	// mu prevents registering new HTTP/2 handlers once Close starts draining.
	active     sync.WaitGroup
	authMu     sync.Mutex
	mu         sync.Mutex
	login      string
	session    context.Context
	endSession context.CancelFunc
	proof      *store.LoginProof
	deletion   *store.DeletionProof
	intent     *adminhttp.Intent
	profiled   bool
	closed     bool

	queries, reports, invitations, heartbeats *rate.Limiter
	deletionChallenges                        *rate.Limiter
}

func connectionID() string { var b [32]byte; rand.Read(b[:]); return hex.EncodeToString(b[:]) }

func (s *Server) Open(binding []byte) *Tunnel {
	lifetime, cancel := context.WithCancel(context.Background())
	return &Tunnel{
		server: s, binding: binding, login: connectionID(), intent: &adminhttp.Intent{}, lifetime: lifetime, cancel: cancel,
		queries: rate.NewLimiter(32, 48), reports: rate.NewLimiter(8, 16),
		invitations: rate.NewLimiter(2, 10), heartbeats: rate.NewLimiter(4, 8),
		deletionChallenges: rate.NewLimiter(rate.Every(5*time.Second), 3),
	}
}

func (t *Tunnel) Close() error {
	t.mu.Lock()
	t.closed = true
	t.mu.Unlock()
	t.cancel()
	t.active.Wait()
	t.authMu.Lock()
	defer t.authMu.Unlock()
	t.mu.Lock()
	login, p, end, profiled := t.login, t.proof, t.endSession, t.profiled
	if t.deletion != nil {
		t.deletion.Clear()
		t.deletion = nil
	}
	t.proof, t.session, t.endSession = nil, nil, nil
	t.profiled = false
	t.mu.Unlock()
	clear(t.binding)
	if !profiled {
		// An undeclared peer could never have touched a login or SAS relay.
		return nil
	}
	t.server.sas.prune(time.Now(), login)
	if end != nil {
		end()
	}
	if p != nil {
		p.Clear()
	}
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	return t.server.store.Disconnect(ctx, login)
}

// Capture a distinct login ID per successful authentication. Work that was
// already reading a request body must never inherit a later login's rights.
func (t *Tunnel) authenticate(ctx context.Context, login, path string, wire []byte) (any, error) {
	t.authMu.Lock()
	defer t.authMu.Unlock()
	t.mu.Lock()
	if t.closed || t.login != login {
		t.mu.Unlock()
		return nil, store.ErrDenied
	}
	// Authentication operations supersede any outstanding challenge.
	p, deletion, active := t.proof, t.deletion, t.session
	t.proof, t.deletion = nil, nil
	t.mu.Unlock()
	if p != nil {
		defer p.Clear()
	}
	if deletion != nil {
		defer deletion.Clear()
	}
	db := t.server.store
	var session context.Context
	var endSession context.CancelFunc
	var result any
	switch path {
	case "/account/delete/challenge", "/account/delete":
		if active == nil || active.Err() != nil {
			return nil, store.ErrDenied
		}
		if path == "/account/delete/challenge" {
			if err := httprequest.Decode(wire, &struct{}{}); err != nil {
				return nil, err
			}
			if !t.deletionChallenges.Allow() {
				return nil, group.ErrBusy
			}
			ct, next, err := db.DeletionChallenge(ctx, t.server.keys.Instance, login, t.binding)
			if err != nil {
				return nil, err
			}
			t.mu.Lock()
			t.deletion = next
			t.mu.Unlock()
			return ct, nil
		}
		var a struct {
			MAC []byte `cbor:"mac"`
		}
		if err := httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		work, err := db.DeleteAccount(ctx, login, deletion, a.MAC)
		if err != nil {
			return nil, err
		}
		// The transaction is final. A failed file removal is retried by
		// the orphan sweep and must not change the result sent to the user.
		if files := t.server.attachments; files != nil {
			cleanup, cancel := context.WithTimeout(ctx, 2*time.Second)
			defer cancel()
			if err := files.removeAccount(cleanup, work); err != nil {
				t.server.logFailure(ctx, "account.cleanup", err)
			}
		}
		login = connectionID()
	case "/activate/challenge", "/login/challenge":
		var a struct {
			Account []byte `cbor:"account"`
			Device  []byte `cbor:"device"`
		}
		if err := httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		ct, next, err := db.Challenge(ctx, t.server.keys.Instance, a.Account, a.Device, t.binding, path == "/activate/challenge")
		if err != nil {
			return nil, err
		}
		t.mu.Lock()
		t.proof = next
		t.mu.Unlock()
		return ct, nil
	case "/logout":
		if err := httprequest.Decode(wire, &struct{}{}); err != nil {
			return nil, err
		}
		if _, err := db.Current(ctx, login); err != nil {
			return nil, err
		}
		if err := db.Logout(ctx, login); err != nil {
			return nil, err
		}
		login = connectionID()
	case "/activate", "/login":
		var a struct {
			MAC       []byte `cbor:"mac"`
			Confirmed bool   `cbor:"backup_confirmed,omitempty"`
			store.LoginCondition
		}
		if err := httprequest.Decode(wire, &a); err != nil {
			return nil, err
		}
		if (path == "/activate") != a.Confirmed || p == nil || (a.Confirmed && (a.Previous != nil || a.OnlyIfIdle)) {
			return nil, store.ErrDenied
		}
		if _, err := db.Current(ctx, login); err == nil {
			return nil, store.ErrDenied
		} else if !errors.Is(err, store.ErrDenied) {
			return nil, err
		}
		login = connectionID()
		if a.Confirmed {
			if err := db.FinishActivation(ctx, login, p, a.MAC); err != nil {
				return nil, err
			}
		} else {
			marker, err := db.FinishLogin(ctx, login, p, a.MAC, a.LoginCondition)
			if err != nil {
				return nil, err
			}
			result = map[string]any{"continuity": marker}
			m, err := db.Current(t.lifetime, login)
			if err == nil {
				session, endSession, err = db.WatchSession(t.lifetime, m, "", "")
			}
			if err != nil {
				// Finish already committed. Keep the ID for Close to retry
				// cleanup if the database is temporarily unavailable.
				t.replaceLogin(login, nil, nil)
				cleanup, cancel := context.WithTimeout(context.Background(), 12*time.Second)
				defer cancel()
				return nil, errors.Join(err, db.Disconnect(cleanup, login))
			}
		}
	default:
		return nil, store.ErrNotFound
	}
	t.replaceLogin(login, session, endSession)
	return result, nil
}

func (t *Tunnel) replaceLogin(login string, session context.Context, endSession context.CancelFunc) {
	t.mu.Lock()
	t.server.sas.prune(time.Now(), t.login)
	endPrevious := t.endSession
	t.login = login
	t.session, t.endSession = session, endSession
	if session != nil {
		// An account takeover or revocation also ends its in-memory SAS exchanges.
		context.AfterFunc(session, func() {
			t.mu.Lock()
			defer t.mu.Unlock()
			t.server.sas.prune(time.Now(), login)
		})
	}
	t.intent = &adminhttp.Intent{}
	t.mu.Unlock()
	if endPrevious != nil {
		endPrevious()
	}
}

func (s *Server) logFailure(ctx context.Context, operation string, err error) {
	if ctx.Err() != nil {
		return
	}
	kind := logging.ErrorKind(err)
	if errors.Is(err, errCiphertextSize) {
		kind = "ciphertext_size"
	}
	s.logger.ErrorContext(ctx, "Request failed", "event", "request.failed", "operation", operation, "error_kind", kind)
}

func (s *Server) internalError(w http.ResponseWriter, r *http.Request, operation string, err error) {
	if r.Context().Err() != nil {
		return
	}
	s.logFailure(r.Context(), operation, err)
	http.Error(w, "INTERNAL", http.StatusInternalServerError)
}

func profileError(w http.ResponseWriter, code string) {
	data, _ := httprequest.Encode(code)
	w.Header().Set("Content-Type", "application/cbor")
	w.WriteHeader(http.StatusConflict)
	_, _ = w.Write(data)
}

func (t *Tunnel) declareProfile(w http.ResponseWriter, r *http.Request) {
	if len(r.Header.Values("Content-Type")) != 1 || r.Header.Get("Content-Type") != "application/cbor" {
		w.WriteHeader(http.StatusUnsupportedMediaType)
		return
	}
	defer interruptStream(r.Context(), w)()
	// Only one canonical request exists. Read through EOF, including one
	// possible trailing byte, without holding the tunnel lock over I/O.
	const profileBytes = 32
	var declaration struct {
		Profile string `cbor:"profile"`
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, profileBytes+1))
	if err != nil || len(body) != profileBytes || httprequest.Decode(body, &declaration) != nil || declaration.Profile != ApplicationProfile {
		profileError(w, "PROFILE_MISMATCH")
		return
	}
	t.mu.Lock()
	if t.closed || r.Context().Err() != nil {
		t.mu.Unlock()
		w.WriteHeader(http.StatusForbidden)
		return
	}
	t.profiled = true
	t.mu.Unlock()
	w.Header().Set("Content-Type", "application/cbor")
	_, _ = w.Write(body)
}

func (t *Tunnel) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path == "/status/targets" {
		// Include upload, session checks, SQL, encoding and all writes.
		ctx, cancel := context.WithTimeout(r.Context(), DirectoryTimeout)
		defer cancel()
		r = r.WithContext(ctx)
	}
	w.Header().Set("Cache-Control", "no-store")
	if r.Method != "POST" || r.URL.ForceQuery || r.URL.RawQuery != "" || r.URL.RawPath != "" {
		http.NotFound(w, r)
		return
	}
	t.mu.Lock()
	if t.closed {
		t.mu.Unlock()
		w.WriteHeader(http.StatusForbidden)
		return
	}
	t.active.Add(1)
	login, session, profiled := t.login, t.session, t.profiled
	t.mu.Unlock()
	defer t.active.Done()
	// Snapshot at handler entry. Neither a delayed request body nor the
	// signal and event fast paths may inherit a later profile declaration.
	if !profiled && r.URL.Path != ProfilePath {
		profileError(w, "PROFILE_REQUIRED")
		return
	}
	ctx, cancel := context.WithCancel(r.Context())
	stop := context.AfterFunc(t.lifetime, cancel)
	defer stop()
	defer cancel()
	r = r.WithContext(ctx)
	if r.URL.Path == ProfilePath {
		t.declareProfile(w, r)
		return
	}
	if r.URL.Path == "/room/signal" {
		t.proxySignal(w, r)
		return
	}
	if r.Header.Get("Content-Type") != "application/cbor" {
		w.WriteHeader(http.StatusUnsupportedMediaType)
		return
	}
	var detach func() bool
	if session != nil && session.Err() == nil {
		detach = context.AfterFunc(session, cancel)
		defer detach()
	}
	defer interruptStream(ctx, w)()
	limit := int64(256 << 10)
	switch r.URL.Path {
	case "/account/delete/challenge", "/account/delete":
		limit = 128
	case "/sas/open":
		limit = 8 << 10
	case "/sas/send":
		limit = 5 << 10
	case "/sas/join":
		limit = 512 // invitation ID and the complete formal pair context
	case "/sas/next", "/sas/cancel", "/sas/decline":
		limit = 256
	case "/room/group/chat":
		limit = (16 << 10) + 1024
	case "/room/group/report", "/room/group/ready", "/room/group/readies", "/room/group/accept", "/room/group/permit":
		limit = 4 << 10
	case "/room/group/pair":
		limit = (4 << 10) + 1024
	case "/room/group/offer":
		limit = (32 << 10) + (4 << 10)
	case "/room/group/publish":
		limit += 1024
	}
	wire, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
	if err != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	defer clear(wire)
	// Only detach after the body has arrived. These operations can end
	// their own login and must still return the transaction result.
	switch r.URL.Path {
	case "/logout", "/account/delete", "/admin/ban-account", "/admin/ban-device", "/activate", "/login":
		if detach != nil {
			detach()
		}
	}
	switch r.URL.Path {
	case "/events":
		t.lobbyEvents(w, r, login, session, wire)
		return
	case "/room/events":
		t.roomEvents(w, r, login, session, wire)
		return
	case "/files/events":
		t.fileEvents(w, r, login, session, wire)
		return
	}
	out, err := t.handle(r.Context(), login, r.URL.Path, r.Header.Get("Chirp-Intent"), wire)
	if seq, ok := out.(directorySequence); ok && err == nil {
		writeDirectory(ctx, w, seq)
		return
	}
	code := http.StatusOK
	var replaced *group.RoundReplaced
	switch {
	case err == nil:
	case errors.As(err, &replaced):
		code = http.StatusConflict
		out = replaced
	case errors.Is(err, adminhttp.ErrConfirm):
		code = http.StatusPreconditionRequired
	case errors.Is(err, store.ErrLoginExpired):
		code = http.StatusConflict
		out = "LOGIN_EXPIRED"
	case r.URL.Path == "/account/delete" && errors.Is(err, store.ErrLastAdmin):
		code = http.StatusConflict
		out = "LAST_ADMIN"
	case errors.Is(err, store.ErrDenied), errors.Is(err, store.ErrProfileSessionChanged):
		code = http.StatusForbidden
		out = "DENIED"
	case errors.Is(err, store.ErrRoomFull):
		code = http.StatusConflict
		out = "ROOM_FULL"
	case errors.Is(err, errSASPeerBusy):
		code = http.StatusConflict
		out = "SAS_PEER_BUSY"
	case errors.Is(err, group.ErrBusy):
		code = http.StatusTooManyRequests
		out = "BUSY"
	case errors.Is(err, store.ErrMaintenance):
		code = http.StatusServiceUnavailable
		out = "MAINTENANCE"
	case errors.Is(err, store.ErrAdmissionChanged), errors.Is(err, store.ErrRoomPasswordWrong), errors.Is(err, store.ErrRoomPasswordRequired):
		code = http.StatusForbidden
		out = "DENIED"
	case errors.Is(err, store.ErrAttachmentQuota):
		code = http.StatusRequestEntityTooLarge
		out = "ATTACHMENT_QUOTA"
	case errors.Is(err, store.ErrDirectoryLimit):
		code = http.StatusRequestEntityTooLarge
		out = "DIRECTORY_LIMIT"
	case errors.Is(err, store.ErrNotFound):
		code = http.StatusNotFound
		out = "NOT_FOUND"
	case errors.Is(err, store.ErrConflict), errors.Is(err, store.ErrWindowChanged), errors.Is(err, store.ErrRoomPasswordChanged), errors.Is(err, store.ErrAttachmentConflict):
		code = http.StatusConflict
		out = "CONFLICT"
	case errors.Is(err, store.ErrPasswordBusy), errors.Is(err, errAvatarBusy):
		code = http.StatusServiceUnavailable
		out = "BUSY"
	case errors.Is(err, store.ErrReservedNickname):
		code = http.StatusBadRequest
		out = "RESERVED_NICKNAME"
	case errors.Is(err, store.ErrAttachmentInvalid), errors.Is(err, httprequest.ErrCBOR), errors.Is(err, identity.ErrInvalid), errors.Is(err, store.ErrInvalid),
		errors.Is(err, store.ErrInvalidName), errors.Is(err, store.ErrInvalidRoomDescription), errors.Is(err, store.ErrInvalidRoomPassword),
		errors.Is(err, store.ErrDefaultRoom), errors.Is(err, store.ErrWindowInvalid), errors.Is(err, errInvalidAvatar):
		code = http.StatusBadRequest
		out = "INVALID"
	default:
		if ctx.Err() != nil {
			return
		}
		t.server.logFailure(ctx, "tunnel.handle", err)
		code = http.StatusInternalServerError
		out = "INTERNAL"
	}
	if out == nil {
		out = struct{}{}
	}
	data, err := httprequest.Encode(out)
	if err != nil || len(data) > (256<<10)+1024 {
		if err != nil {
			t.server.logFailure(ctx, "tunnel.encode", err)
		} else {
			t.server.logger.ErrorContext(ctx, "Response too large", "event", "response.too_large", "bytes", len(data))
		}
		code = http.StatusInternalServerError
		data, _ = httprequest.Encode("INTERNAL")
	}
	w.Header().Set("Content-Type", "application/cbor")
	w.WriteHeader(code)
	_, _ = w.Write(data)
}

func (t *Tunnel) handle(ctx context.Context, login, path, confirm string, wire []byte) (any, error) {
	t.mu.Lock()
	stale, session, intent := t.closed || login != t.login, t.session, t.intent
	t.mu.Unlock()
	s := t.server
	db := s.store
	keys := s.keys
	site := keys.Instance.Site
	if stale || !time.Now().Before(keys.Certificate.Leaf.NotAfter) {
		return nil, store.ErrDenied
	}
	// Bound refreshes before they contend for SQL or the coordinator lock.
	// No waiting activity spends the stream's build, chat or permit tokens.
	switch path {
	case "/room/preflight", "/room/reserve", "/room/group/state":
		if !t.queries.Allow() {
			return nil, group.ErrBusy
		}
	case "/room/group/report":
		if !t.reports.Allow() {
			return nil, group.ErrBusy
		}
	case "/room/heartbeat":
		if !t.heartbeats.Allow() {
			return nil, group.ErrBusy
		}
	case "/sas/open":
		if session != nil && !t.invitations.Allow() {
			return nil, group.ErrBusy
		}
	}
	if err := db.CurrentGeneration(ctx, keys.Instance.Generation); err != nil {
		return nil, err
	}
	if strings.HasPrefix(path, "/sas/") {
		return t.sasAction(ctx, login, path, session, wire)
	}
	decode := func(v any) error { return httprequest.Decode(wire, v) }
	switch path {
	case "/register", "/recover":
		var a store.Application
		if err := decode(&a); err != nil {
			return nil, err
		}
		return db.Apply(ctx, site, path[1:], a)
	case "/request":
		var a struct {
			Request string `cbor:"request"`
		}
		if err := decode(&a); err != nil {
			return nil, err
		}
		return db.Request(ctx, a.Request)
	case "/activate/challenge", "/login/challenge", "/activate", "/login", "/logout", "/account/delete/challenge", "/account/delete":
		return t.authenticate(ctx, login, path, wire)
	case "/pair/pickup":
		var a struct {
			Claim []byte `cbor:"claim"`
		}
		if err := decode(&a); err != nil {
			return nil, err
		}
		return db.Pickup(ctx, a.Claim)
	}
	if session == nil || session.Err() != nil {
		return nil, store.ErrDenied
	}
	m, err := db.Current(ctx, login)
	if err != nil {
		return nil, err
	}
	if op, ok := strings.CutPrefix(path, "/room/group/"); ok {
		var q group.ReportRequest
		switch op {
		case "report":
			var q group.Report
			if err := decode(&q); err != nil {
				return nil, err
			}
			return nil, s.groups.Report(ctx, m, q)
		case "ready", "permit":
			if err := decode(&q); err != nil {
				return nil, err
			}
		case "state", "pair", "abort", "offer", "offers", "consent", "consents",
			"packages", "publish", "welcome", "readies", "accept", "chat":
			if err := decode(&q.Request); err != nil {
				return nil, err
			}
		default:
			return nil, store.ErrNotFound
		}
		if (op == "readies" || op == "accept") && (!store.ValidRoomID(q.Room) || !store.ValidEntryID(q.Entry) || !store.ValidEntryID(q.Round)) {
			return nil, store.ErrInvalid
		}
		return s.groups.Handle(ctx, m, op, q)
	}
	if op, ok := strings.CutPrefix(path, "/files/"); ok {
		return s.transfer(ctx, m, op, wire)
	}
	if strings.HasPrefix(path, "/room/") {
		return s.roomAction(ctx, m, path, wire)
	}
	if strings.HasPrefix(path, "/admin/") {
		return intent.Handle(ctx, db, site, login, path, confirm, wire)
	}
	switch path {
	case "/state":
		if err = decode(&struct{}{}); err != nil {
			return nil, err
		}
		return s.lobbyState(ctx, m)
	case "/me":
		if err = decode(&struct{}{}); err != nil {
			return nil, err
		}
		account, err := hex.DecodeString(m.ID)
		if err != nil {
			return nil, err
		}
		return map[string]any{"account": account, "device": m.Device, "name": m.DisplayName, "is_admin": m.IsAdmin}, nil
	case "/devices":
		if err = decode(&struct{}{}); err != nil {
			return nil, err
		}
		return db.Devices(ctx, login, false)
	case "/pair":
		var a struct {
			Cert []byte `cbor:"cert"`
			Box  []byte `cbor:"box"`
		}
		if err = decode(&a); err != nil {
			return nil, err
		}
		return db.Pair(ctx, site, login, a.Cert, a.Box)
	case "/revoke":
		var a struct {
			Device    []byte `cbor:"device"`
			Statement []byte `cbor:"statement"`
		}
		if err = decode(&a); err != nil {
			return nil, err
		}
		return nil, db.Revoke(ctx, site, login, a.Device, a.Statement)
	case "/status/targets":
		if err = decode(&struct{}{}); err != nil {
			return nil, err
		}
		targets, err := db.StatusTargets(ctx, login)
		if err != nil {
			return nil, err
		}
		return encodeDirectory(ctx, targets)
	case "/status":
		var a struct {
			Account []byte `cbor:"account"`
			Device  []byte `cbor:"device"`
			Nonce   []byte `cbor:"nonce"`
		}
		if err = decode(&a); err != nil {
			return nil, err
		}
		issued := time.Now()
		d, err := db.Status(ctx, login, hex.EncodeToString(a.Account), a.Device)
		if err != nil {
			return nil, err
		}
		return keys.Snapshot(a.Nonce, issued, d)
	case "/sync/get":
		if err = decode(&struct{}{}); err != nil {
			return nil, err
		}
		return db.Sync(ctx, login, nil)
	case "/sync/put":
		var a store.Sync
		if err = decode(&a); err != nil {
			return nil, err
		}
		return db.Sync(ctx, login, &a)
	case "/profiles":
		if err = decode(&struct{}{}); err != nil {
			return nil, err
		}
		return db.MemberProfiles(ctx)
	case "/profile/name":
		var a struct {
			Name string `cbor:"name"`
		}
		if err = decode(&a); err != nil {
			return nil, err
		}
		return db.UpdateOwnDisplayName(ctx, m, a.Name)
	case "/profile/avatar":
		var a struct {
			Account  []byte `cbor:"account"`
			Revision string `cbor:"revision"`
		}
		if err = decode(&a); err != nil {
			return nil, err
		}
		return db.MemberAvatar(ctx, hex.EncodeToString(a.Account), a.Revision)
	case "/profile/avatar/set":
		var a struct {
			Image []byte `cbor:"image"`
		}
		if err = decode(&a); err != nil {
			return nil, err
		}
		data, err := s.processAvatar(ctx, a.Image)
		if err != nil {
			return nil, err
		}
		return db.SetOwnAvatar(ctx, m, data)
	case "/profile/avatar/delete":
		if err = decode(&struct{}{}); err != nil {
			return nil, err
		}
		return db.DeleteOwnAvatar(ctx, m)
	}
	return nil, store.ErrNotFound
}
