package httpapi

import (
	"bytes"
	"context"
	"crypto/sha512"
	"encoding/hex"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/testdb"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/testfs"
)

func TestAttachmentStoragePreservesProtectedAuthorizationFiles(t *testing.T) {
	for _, name := range []string{"online.key", "livekit.keys"} {
		for _, alias := range []bool{false, true} {
			t.Run(fmt.Sprintf("%s/alias=%t", name, alias), func(t *testing.T) {
				db, err := store.Open(t.Context(), testdb.Path(t))
				if err != nil {
					t.Fatal(err)
				}
				defer db.Close()
				directory := t.TempDir()
				path := filepath.Join(directory, name)
				original := []byte("protected authorization state")
				if err := os.WriteFile(path, original, 0600); err != nil {
					t.Fatal(err)
				}
				if alias {
					link := filepath.Join(t.TempDir(), "alias")
					testfs.Symlink(t, directory, link)
					path = filepath.Join(link, name)
				}
				files, err := NewAttachmentStorage(db, slog.Default(), directory, path)
				if err == nil {
					files.Close()
					t.Fatal("attachment GC accepted authorization state")
				}
				preserved, err := os.ReadFile(path)
				if err != nil || !bytes.Equal(preserved, original) {
					t.Fatal("attachment GC damaged authorization state", err)
				}
			})
		}
	}
}

func TestAttachmentStorageRejectsDirectoryContainingDatabase(t *testing.T) {
	for _, alias := range []bool{false, true} {
		t.Run(map[bool]string{false: "direct", true: "parent symlink"}[alias], func(t *testing.T) {
			ctx := context.Background()
			root := t.TempDir()
			path := filepath.Join(root, "database", "chirp.db")
			db, err := store.Open(ctx, path)
			if err != nil {
				t.Fatal(err)
			}
			defer db.Close()
			directory := root
			if alias {
				link := filepath.Join(t.TempDir(), "alias")
				testfs.Symlink(t, root, link)
				// The final component is a directory, with a symlink in its parent.
				directory = filepath.Join(link, "database")
			}
			files, err := NewAttachmentStorage(db, slog.Default(), directory)
			if err == nil {
				files.Close()
				t.Fatal("attachment GC accepted a directory containing the SQLite database")
			}
			if _, err := os.Stat(path); err != nil {
				t.Fatal("storage validation removed the database", err)
			}
			if _, err := db.Room(ctx, store.DefaultRoomID); err != nil {
				t.Fatal(err)
			}
		})
	}
}

func TestVerifyReadsExactCiphertextAcrossChunkBoundaries(t *testing.T) {
	root := t.TempDir()
	db, err := store.Open(t.Context(), testdb.Path(t))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	files, err := NewAttachmentStorage(db, slog.Default(), root)
	if err != nil {
		t.Fatal(err)
	}
	defer files.Close()
	id := strings.Repeat("e", 32)
	data := bytes.Repeat([]byte{0xa5}, int(2*store.AttachmentChunkBytes)+17)
	sum := sha512.Sum384(data)
	a := store.Attachment{ID: id, Size: int64(len(data)), Digest: hex.EncodeToString(sum[:])}
	if err := os.Mkdir(filepath.Join(root, id), 0700); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(root, id, "ciphertext")
	for _, tc := range []struct {
		name string
		body []byte
		want error
	}{
		{"whole", data, nil},
		{"short", data[:len(data)-1], errCiphertextSize},
		{"long", append(bytes.Clone(data), 0), errCiphertextSize},
		{"wrong tail", append(bytes.Clone(data[:len(data)-1]), 0), store.ErrAttachmentConflict},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if err := os.WriteFile(path, tc.body, 0600); err != nil {
				t.Fatal(err)
			}
			err := files.verify(t.Context(), a)
			if !errors.Is(err, tc.want) {
				t.Fatal("verification result", err)
			}
		})
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if err := files.verify(ctx, a); !errors.Is(err, context.Canceled) {
		t.Fatal("cancelled verification continued", err)
	}
}

func TestAttachmentFeedKeepsReplacementOnline(t *testing.T) {
	f := &AttachmentStorage{feed: newAttachmentFeed()}
	first, err := f.connect(t.Context(), "entry")
	waitOK(t, err)
	second, err := f.connect(t.Context(), "entry")
	waitOK(t, err)
	first()
	if !f.feed.online("entry") || len(f.feed.disconnected) != 0 {
		t.Fatal("stale disconnect affected the replacement")
	}
	second()
	if len(f.feed.streams) != 0 || !f.feed.online("entry") {
		t.Fatal("last disconnect did not start the delivery grace period")
	}
	f.feed.disconnected["entry"] = time.Now().Add(-attachmentDisconnectGrace)
	if f.feed.online("entry") {
		t.Fatal("delivery outlived the grace period")
	}
}

func TestAttachmentFeedReleasesLastWatcherAndPreservesRevisions(t *testing.T) {
	feed := newAttachmentFeed()
	first := feed.watchRoom("room-a")
	second := feed.watchRoom("room-a")
	before, changed := feed.snapshot("room-a")
	unwatched := feed.currentRevision("room-b")
	for i := range 1000 {
		feed.notify("unused-" + strconv.Itoa(i))
	}
	if feed.currentRevision("room-b") != unwatched || len(feed.rooms) != 1001 {
		t.Fatal("another room's activity affected an unobserved catalog")
	}
	feed.pruneRooms(feed.started.Add(time.Minute))
	if len(feed.rooms) != 1 || feed.currentRevision("room-a") != before {
		t.Fatal("sweep changed a watched room or retained idle rooms")
	}
	first()
	feed.pruneRooms(feed.started.Add(2 * time.Minute))
	feed.notify("room-a")
	select {
	case <-changed:
	default:
		t.Fatal("remaining watcher missed its notification")
	}
	last := feed.currentRevision("room-a")
	second()
	feed.pruneRooms(feed.started.Add(3 * time.Minute))
	if len(feed.rooms) != 0 || feed.currentRevision("room-a") < last {
		t.Fatal("last watcher retained the room or reset its revision")
	}
	feed.notify("room-a")
	reconnected := feed.watchRoom("room-a")
	defer reconnected()
	next, wake := feed.snapshot("room-a")
	if next <= last || wake == nil {
		t.Fatal("reconnect lost the change made without a subscriber")
	}
	unwatched = feed.currentRevision("room-b")
	feed.notifyRooms([]string{"room-a", "room-a"})
	if feed.currentRevision("room-b") != unwatched || feed.currentRevision("room-a") != next+1 {
		t.Fatal("cleanup should notify each affected room exactly once")
	}
	select {
	case <-wake:
	default:
		t.Fatal("cleanup missed the recreated feed")
	}
}

func TestAttachmentRevisionAheadOfSweepIsRetained(t *testing.T) {
	feed := newAttachmentFeed()
	for range 5 {
		feed.notify("busy")
	}
	last := feed.currentRevision("busy")
	feed.pruneRooms(feed.started.Add(time.Microsecond))
	if feed.rooms["busy"] == nil || feed.currentRevision("busy") != last {
		t.Fatal("sweep reset a newer room revision")
	}
	feed.pruneRooms(feed.started.Add(time.Minute))
	if feed.rooms["busy"] != nil || feed.currentRevision("busy") <= last {
		t.Fatal("later sweep did not safely forget the room")
	}
}
