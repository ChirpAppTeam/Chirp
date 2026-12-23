package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"github.com/skip2/go-qrcode"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/config"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpserver"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/logging"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"golang.org/x/term"
)

var version = "0.14.0-dev"

const usage = `chirp init --origin https://host [--root server-root.chirproot]
chirp init-demo --origin https://host --out NEW_OFFLINE_DIR
chirp invite
chirp admin bootstrap --request ID
chirp rotate-online-key [--root server-root.chirproot]
chirp serve [--demo] | healthcheck | version

CHIRP_DATABASE_PATH selects the local SQLite file (default data/chirp.db).
Use init-demo and serve --demo only on a separate, disposable demo host.
Keep server-root.chirproot offline. Passwords are read from the terminal or
one line of standard input. Stop chirp before rotation and restart afterwards.
After interruption or backup restore, follow deploy/README.md to verify the
database, keys and publication history before rotating or starting chirp.`

func main() {
	if err := run(os.Args[1:], os.Stdin, os.Stdout); err != nil {
		fmt.Fprintln(os.Stderr, "chirp:", err)
		os.Exit(1)
	}
}

func password(in io.Reader, confirm bool) ([]byte, error) {
	if f, ok := in.(*os.File); ok && term.IsTerminal(int(f.Fd())) {
		read := func(prompt string) ([]byte, error) {
			fmt.Fprint(os.Stderr, prompt)
			b, err := term.ReadPassword(int(f.Fd()))
			fmt.Fprintln(os.Stderr)
			return b, err
		}
		p, err := read("Offline root password: ")
		if err != nil {
			clear(p)
			return nil, err
		}
		if confirm {
			again, err := read("Repeat password: ")
			defer clear(again)
			if err != nil || subtle.ConstantTimeCompare(p, again) != 1 {
				clear(p)
				return nil, errors.New("password confirmation failed")
			}
		}
		return p, nil
	}
	line, err := bufio.NewReader(io.LimitReader(in, 1027)).ReadBytes('\n')
	if err != nil && !errors.Is(err, io.EOF) {
		clear(line)
		return nil, err
	}
	return bytes.TrimSuffix(bytes.TrimSuffix(line, []byte("\n")), []byte("\r")), nil
}

func run(args []string, in io.Reader, out io.Writer) (result error) {
	if len(args) == 0 {
		args = []string{"serve"}
	}
	if len(args) == 1 {
		switch args[0] {
		case "help", "-h", "--help":
			_, err := fmt.Fprintln(out, usage)
			return err
		case "version":
			return json.NewEncoder(out).Encode(map[string]any{
				"version": version, "service": "chirp", "schema": store.SchemaVersion,
				"sqlite_target_version": store.SQLiteVersion, "protocol": 6, "profile": httpapi.ApplicationProfile,
			})
		case "healthcheck":
			c := http.Client{Timeout: 2 * time.Second}
			r, err := c.Get("http://127.0.0.1:18115/healthz")
			if err != nil {
				return err
			}
			defer r.Body.Close()
			if r.StatusCode != http.StatusOK {
				return errors.New("application unavailable")
			}
			return nil
		}
	}
	op := args[0]
	args = args[1:]
	fs := flag.NewFlagSet(op, flag.ContinueOnError)
	var origin, root, request, output string
	var demo bool
	switch op {
	case "init", "rotate-online-key":
		fs.StringVar(&root, "root", "server-root.chirproot", "offline backup path")
		if op == "init" {
			fs.StringVar(&origin, "origin", os.Getenv("CHIRP_PUBLIC_ORIGIN"), "public HTTPS origin")
		}
	case "admin":
		if len(args) == 0 || args[0] != "bootstrap" {
			return errors.New(usage)
		}
		args = args[1:]
		fs.StringVar(&request, "request", "", "registration request ID")
	case "init-demo":
		fs.StringVar(&origin, "origin", "", "isolated demo HTTPS origin")
		fs.StringVar(&output, "out", "", "new offline directory for root backup and demo credentials")
	case "serve":
		fs.BoolVar(&demo, "demo", false, "enable recovery for the accounts created by init-demo")
	case "invite":
	default:
		return errors.New(usage)
	}
	if err := fs.Parse(args); err != nil {
		return err
	}
	if fs.NArg() != 0 || op == "admin" && request == "" || op == "init" && origin == "" ||
		op == "init-demo" && (origin == "" || output == "") {
		return errors.New(usage)
	}
	ctx := context.Background()
	path, err := config.DatabasePath()
	if err != nil {
		return err
	}
	if op != "init" && op != "init-demo" {
		if _, err = os.Stat(path); err != nil {
			return err
		}
	}
	var p []byte
	switch op {
	case "init", "init-demo", "rotate-online-key":
		p, err = password(in, op != "rotate-online-key")
		if err != nil {
			return err
		}
		defer clear(p)
		if len(p) < 16 || len(p) > 1024 {
			return errors.New("password must be 16 to 1024 bytes")
		}
	}
	if op == "init-demo" {
		if err = authorization.InitDemo(ctx, path, origin, output, p); err != nil {
			return err
		}
		_, err = fmt.Fprintf(out, "Initialized isolated demo at %s. Keep %s offline. Share only Chirp-Demo.zip and the review fields in Chirp-App-Review.txt. Start with chirp serve --demo.\n", path, output)
		return err
	}
	db, err := store.Open(ctx, path)
	if err != nil {
		return err
	}
	defer func() { result = errors.Join(result, db.Close()) }()
	switch op {
	case "init", "rotate-online-key":
		if op == "init" {
			if _, err = authorization.Init(ctx, db, origin, root, p); err != nil {
				return err
			}
			_, err = fmt.Fprintf(out, "Initialized %s. Move %s offline. Mount keys read-only for service use. Run chirp invite.\n", path, root)
			return err
		}
		if err = authorization.Rotate(ctx, db, root, p); err != nil {
			return err
		}
		_, err = fmt.Fprintln(out, "Online key rotated. Restart chirp and return the backup offline.")
		return err
	case "serve":
		if err = authorization.ConfigureDemo(ctx, db, demo); err != nil {
			return err
		}
		ctx, stop := signal.NotifyContext(ctx, os.Interrupt, syscall.SIGTERM)
		defer stop()
		return serve(ctx, db)
	}
	i, err := db.Instance(ctx)
	if err != nil {
		return err
	}
	if op == "invite" {
		link := authorization.Invite(i)
		qr, err := qrcode.New(link, qrcode.Medium)
		if err != nil {
			return err
		}
		_, err = fmt.Fprintln(out, link+"\n"+qr.ToSmallString(false))
		return err
	}
	r, err := db.Request(ctx, request)
	if err != nil {
		return err
	}
	if r.Kind != "register" || r.State != "pending" {
		return store.ErrConflict
	}
	if _, err = fmt.Fprintf(out, "First administrator %q\nAccount %x\nCertificate SHA-384 %s\nEnter the full fingerprint shown on the applicant device to approve.\n", r.Name, r.Account, r.Fingerprint); err != nil {
		return err
	}
	line, err := bufio.NewReader(io.LimitReader(in, 128)).ReadBytes('\n')
	if err != nil && !errors.Is(err, io.EOF) {
		return err
	}
	if err = db.Bootstrap(ctx, i.Site, request, strings.ToLower(strings.TrimSpace(string(line)))); err != nil {
		return err
	}
	_, err = fmt.Fprintln(out, "Approved. Confirm the verified account backup on the device to activate.")
	return err
}

func serve(ctx context.Context, db *store.Store) (result error) {
	// Only serve owns the runtime. Other commands can still open the database.
	lock, err := lockDataDir(filepath.Dir(db.Path()))
	if err != nil {
		return fmt.Errorf("lock data directory for serve: %w", err)
	}
	defer func() { result = errors.Join(result, lock.Close()) }()
	keys, err := authorization.Load(ctx, db)
	if err != nil {
		return err
	}
	logger, sink, err := openLogger()
	if err != nil {
		return err
	}
	operation := "listen"
	defer func() {
		if result != nil {
			logger.Error("Service failed", "event", "service.failed", "operation", operation, "error_kind", logging.ErrorKind(result))
		}
		result = errors.Join(result, sink.Close())
	}()
	listener, err := (&net.ListenConfig{}).Listen(ctx, "tcp", config.ListenAddr())
	if err != nil {
		return err
	}
	// Gateway startup retires the previous process's sessions and transfers.
	operation = "gateway.initialize"
	h, err := httpserver.NewGateway(ctx, db, keys, logger)
	if err != nil {
		return errors.Join(err, listener.Close())
	}
	defer func() { result = errors.Join(result, h.Close()) }()
	operation = "serve"
	return httpserver.Serve(ctx, listener, h, logger)
}

func openLogger() (*slog.Logger, io.Closer, error) {
	levelText := os.Getenv("CHIRP_LOG_LEVEL")
	if levelText == "" {
		levelText = "info"
	}
	var level slog.Level
	if err := level.UnmarshalText([]byte(levelText)); err != nil {
		return nil, nil, fmt.Errorf("invalid CHIRP_LOG_LEVEL: %w", err)
	}
	logger, sink, err := logging.Open("log", level)
	if err != nil {
		return nil, nil, err
	}
	logger = logger.With("version", version)
	logger.Info("Logging configured", "event", "logging.configured", "log_level", levelText)
	return logger, sink, nil
}
