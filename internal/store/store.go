// Package store manages Chirp accounts, room access and attachment metadata in SQLite.
package store

import (
	"context"
	"database/sql"
	_ "embed"
	"encoding/hex"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"unicode"
	"unicode/utf8"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/sqliteutil"
)

const SQLiteVersion = "3.54.1"
const SchemaVersion = 101
const DefaultRoomID = "friends"
const DefaultRoomDescription = "一个房间，几个朋友，随时聊聊。"

var (
	ErrNotFound    = errors.New("not found")
	ErrDefaultRoom = errors.New("the default room cannot be deleted")
	ErrInvalidName = errors.New("display name must contain 1 to 80 characters without control characters")
)

//go:embed schema.sql
var schemaDDL string

var schemaSQL = schemaDDL + fmt.Sprintf("\nPRAGMA user_version=%d;\n", SchemaVersion)

type Store struct {
	db      *sql.DB
	path    string
	changes Changes
	// Only the serving instance issues pickups. ResetRuntime clears
	// leftover boxes before serving again.
	pairUntil sync.Map // SHA-384 claim digest ([48]byte) -> time.Time
	// One marker per account in the serving process. Only the login write
	// transaction may check or change it. It grants no access on its own.
	logins sync.Map // account -> loginContinuity
}

type Member struct {
	ID          string
	Device      []byte
	DisplayName string
	IsAdmin     bool
	LoginID     string
}

type RoomConfig struct {
	RoomID           string `cbor:"room_id"`
	DisplayName      string `cbor:"display_name"`
	Description      string `cbor:"description"`
	PasswordRequired bool   `cbor:"password_required"`
	IsDefault        bool   `cbor:"is_default"`
}

// Open accepts a filesystem path only, so callers cannot disable locking or
// connection pragmas through URI parameters. All containers must share the
// entire directory on a single host's local filesystem, including WAL and SHM.
func Open(ctx context.Context, path string) (*Store, error) {
	if strings.TrimSpace(path) == "" || path == ":memory:" || strings.HasPrefix(path, "file:") || strings.ContainsRune(path, '\x00') {
		return nil, errors.New("a local SQLite database file path is required")
	}
	path, err := filepath.Abs(path)
	if err != nil {
		return nil, err
	}
	if err = os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return nil, err
	}
	// Pre-create privately; the application runs as UID 65532.
	file, err := os.OpenFile(path, os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, err
	}
	if err = file.Close(); err != nil {
		return nil, err
	}
	params := url.Values{
		"_pragma": {"busy_timeout(10000)", "foreign_keys(ON)", "synchronous(FULL)", fmt.Sprintf("journal_size_limit(%d)", walRetentionBytes)},
		"_txlock": {"immediate"},
		"cache":   {"private"},
	}
	// The authority makes URL.String prefix Windows drive paths with a slash.
	u := url.URL{Scheme: "file", Host: "localhost", Path: filepath.ToSlash(path), RawQuery: params.Encode()}
	db, err := sql.Open("sqlite", u.String())
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(4)
	db.SetMaxIdleConns(4)
	if err := sqliteutil.Initialize(ctx, db, schemaSQL, checkSettings); err != nil {
		db.Close()
		return nil, fmt.Errorf("open business database: %w", err)
	}
	return &Store{db: db, path: path}, nil
}

func (s *Store) Close() error                   { return s.db.Close() }
func (s *Store) Ping(ctx context.Context) error { return s.db.PingContext(ctx) }

// Path identifies the database file so other local storage cannot reclaim it.
func (s *Store) Path() string { return s.path }

func (s *Store) beginWrite(ctx context.Context) (*sql.Tx, error) {
	// The driver uses BEGIN IMMEDIATE on every connection, waiting up to 10s
	// for other processes. No read snapshot is taken before the writer lock.
	return s.db.BeginTx(ctx, nil)
}

func (s *Store) write(ctx context.Context, query string, args ...any) (sql.Result, error) {
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	result, err := tx.ExecContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	if err = tx.Commit(); err != nil {
		return nil, err
	}
	return result, nil
}

func validHex(value string, bytes int) bool {
	data, err := hex.DecodeString(value)
	return err == nil && len(data) == bytes && hex.EncodeToString(data) == value
}

func validName(name string) bool {
	return name != "" && utf8.ValidString(name) && utf8.RuneCountInString(name) <= 80 && !strings.ContainsFunc(name, unicode.IsControl)
}

func changed(result sql.Result, err error) error {
	if err != nil {
		return err
	}
	n, err := result.RowsAffected()
	if err == nil && n == 0 {
		return ErrNotFound
	}
	return err
}
