package httpapi

import (
	"bytes"
	"context"
	"database/sql"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
)

// Synthetic rows exercise SQLite and the wire limits. The Windows gateway
// test separately enrolls real devices and checks every signed status.
func directoryClient(t *testing.T, accounts, extraDevices int) (*waitingClient, *sql.DB) {
	t.Helper()
	c := roomClients(t, time.Minute, time.Minute, 1)[0]
	db, err := sql.Open("sqlite", c.tunnel.server.store.Path())
	waitOK(t, err)
	t.Cleanup(func() { db.Close() })
	_, err = db.ExecContext(t.Context(), `
		WITH RECURSIVE ids(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM ids WHERE n+1 < ?1)
		INSERT INTO members(id,root,display_name,display_name_key,active)
		SELECT printf('%064x',n),randomblob(2592),'u'||n,'u'||n,1 FROM ids WHERE n < ?1;
		INSERT INTO devices(member_id,id,cert,login_key)
		SELECT id,unhex(id),unhex(id),randomblob(1568) FROM members WHERE id<>?2;
		WITH RECURSIVE ids(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM ids WHERE n < ?3)
		INSERT INTO devices(member_id,id,cert,login_key)
		SELECT ?2,unhex(printf('%064x',10000+n)),randomblob(48),randomblob(1568) FROM ids WHERE n <= ?3;
	`, accounts, c.m.ID, extraDevices)
	waitOK(t, err)
	return c, db
}

func TestDirectoryResponseBoundary(t *testing.T) {
	for _, tc := range []struct {
		accounts, extra, oldBytes int
	}{
		{97, 0, 260544}, {98, 0, 263230}, {100, 0, 268602}, {1, 32, 3776}, {2048, 6144, 0},
	} {
		t.Run(fmt.Sprintf("%d-accounts-%d-devices", tc.accounts, tc.accounts+tc.extra), func(t *testing.T) {
			c, _ := directoryClient(t, tc.accounts, tc.extra)
			accounts, err := c.tunnel.server.store.StatusTargets(t.Context(), c.m.LoginID)
			waitOK(t, err)
			old, err := httprequest.Encode(accounts)
			waitOK(t, err)
			if len(accounts) != tc.accounts || tc.oldBytes != 0 && len(old) != tc.oldBytes ||
				(len(old) > 257<<10) != (tc.accounts >= 98) {
				t.Fatalf("unexpected single response: %d accounts, %d bytes", len(accounts), len(old))
			}
			w := tunnelRequest(t, c.tunnel, "/status/targets", strings.NewReader("\xa0"))
			t.Logf("single=%d bytes, HTTP=%d, body=%d bytes", len(old), w.Code, w.Body.Len())
			if w.Code != 200 || w.Header().Get("Content-Type") != "application/cbor-seq" {
				t.Fatalf("directory returned %d %q", w.Code, w.Header().Get("Content-Type"))
			}
			decoder := cbor.NewDecoder(w.Body)
			var snapshot []byte
			index, devices, largest := 0, 0, 0
			match := func(expected map[string]any) {
				t.Helper()
				var item cbor.RawMessage
				waitOK(t, decoder.Decode(&item))
				if snapshot == nil {
					var first struct {
						Snapshot []byte `cbor:"snapshot"`
					}
					waitOK(t, cbor.Unmarshal(item, &first))
					snapshot = first.Snapshot
				}
				expected["snapshot"], expected["index"] = snapshot, index
				want, err := httprequest.Encode(expected)
				waitOK(t, err)
				if len(item) > 4096 || len(snapshot) != 32 || !bytes.Equal(item, want) {
					t.Fatalf("incorrect directory item %d (%d bytes)", index, len(item))
				}
				index++
				largest = max(largest, len(item))
			}
			for _, a := range accounts {
				for i := 0; i < len(a.Devices); i += 32 {
					match(map[string]any{"kind": "account", "account": a.Account, "root": a.Root,
						"offset": i, "devices": a.Devices[i:min(i+32, len(a.Devices))]})
				}
				devices += len(a.Devices)
			}
			match(map[string]any{"kind": "end", "accounts": tc.accounts, "devices": tc.accounts + tc.extra})
			if devices != tc.accounts+tc.extra || decoder.Decode(new(cbor.RawMessage)) != io.EOF {
				t.Fatal("incomplete or trailing directory")
			}
			t.Logf("items=%d, largest=%d bytes", index, largest)
		})
	}
}

func TestDirectoryOverflow(t *testing.T) {
	for _, tc := range []struct {
		name            string
		accounts, extra int
	}{
		{"accounts", 2049, 0}, {"devices", 1, 8192},
	} {
		t.Run(tc.name, func(t *testing.T) {
			c, _ := directoryClient(t, tc.accounts, tc.extra)
			w := tunnelRequest(t, c.tunnel, "/status/targets", strings.NewReader("\xa0"))
			var code string
			if w.Code != 413 || w.Header().Get("Content-Type") != "application/cbor" ||
				httprequest.Decode(w.Body.Bytes(), &code) != nil || code != "DIRECTORY_LIMIT" {
				t.Fatalf("overflow returned %d %q (%d bytes)", w.Code, code, w.Body.Len())
			}
		})
	}
}

type directoryWriter struct {
	*httptest.ResponseRecorder
	deadlines []time.Time
	onWrite   func(int) error
	writes    int
}

func (w *directoryWriter) SetWriteDeadline(end time.Time) error {
	w.deadlines = append(w.deadlines, end)
	return nil
}

func (w *directoryWriter) Write(p []byte) (int, error) {
	w.writes++
	if err := w.onWrite(w.writes); err != nil {
		return 0, err
	}
	return w.ResponseRecorder.Write(p)
}

func TestDirectoryReleasesSnapshotBeforeWriting(t *testing.T) {
	c, db := directoryClient(t, 1, 32)
	ctx := t.Context()
	w := &directoryWriter{ResponseRecorder: httptest.NewRecorder()}
	w.onWrite = func(i int) error {
		if i == 1 {
			// A writer alone succeeds with a live WAL reader. A truncating
			// checkpoint after that commit also requires the reader to be gone.
			_, err := db.ExecContext(ctx, `INSERT INTO devices(member_id,id,cert,login_key)
				VALUES(?,randomblob(32),randomblob(48),randomblob(1568))`, c.m.ID)
			waitOK(t, err)
			var busy, log, checkpointed int
			waitOK(t, db.QueryRowContext(ctx, "PRAGMA wal_checkpoint(TRUNCATE)").Scan(&busy, &log, &checkpointed))
			if busy != 0 {
				t.Fatal("directory held a WAL snapshot while writing")
			}
		}
		return nil
	}
	r := httptest.NewRequestWithContext(ctx, http.MethodPost, "/status/targets", strings.NewReader("\xa0"))
	r.Header.Set("Content-Type", "application/cbor")
	c.tunnel.ServeHTTP(w, r)
	var prev []byte
	check := func(body io.Reader, devices int) {
		t.Helper()
		d := cbor.NewDecoder(body)
		var a, b DirectoryPart
		var end DirectoryEnd
		waitOK(t, d.Decode(&a))
		waitOK(t, d.Decode(&b))
		waitOK(t, d.Decode(&end))
		if len(a.Devices) != 32 || len(b.Devices) != devices-32 || end.Devices != devices ||
			!bytes.Equal(a.Snapshot, b.Snapshot) || !bytes.Equal(a.Snapshot, end.Snapshot) || bytes.Equal(a.Snapshot, prev) {
			t.Fatal("mixed or reused directory snapshot")
		}
		prev = a.Snapshot
	}
	check(w.Body, 33)
	check(tunnelRequest(t, c.tunnel, "/status/targets", strings.NewReader("\xa0")).Body, 34)
}

func TestDirectoryDeadlines(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		c := roomClients(t, time.Minute, time.Minute, 1)[0]
		reader, writer := io.Pipe()
		defer reader.Close()
		r := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/status/targets", reader)
		r.Header.Set("Content-Type", "application/cbor")
		w := &directoryWriter{ResponseRecorder: httptest.NewRecorder(), onWrite: func(int) error { return nil }}
		start := time.Now()
		go func() {
			defer writer.Close()
			time.Sleep(10 * time.Second)
			_, _ = writer.Write([]byte{0xa0})
		}()
		c.tunnel.ServeHTTP(w, r)
		if w.writes != 2 || len(w.deadlines) < 3 {
			t.Fatal("missing header, account or end deadline")
		}
		for _, deadline := range w.deadlines {
			if !deadline.Equal(start.Add(12 * time.Second)) {
				t.Fatalf("upload reset directory deadline to %v", deadline.Sub(start))
			}
		}
	})
	synctest.Test(t, func(t *testing.T) {
		start := time.Now()
		ctx, stop := context.WithTimeout(t.Context(), DirectoryTimeout)
		defer stop()
		time.Sleep(8 * time.Second)
		w := &directoryWriter{ResponseRecorder: httptest.NewRecorder()}
		w.onWrite = func(i int) error {
			time.Sleep(2 * time.Second)
			return nil
		}
		writeDirectory(ctx, w, directorySequence{{1}, {2}, {3}})
		if w.writes != 2 || len(w.deadlines) < 3 || !w.deadlines[1].Equal(start.Add(11*time.Second)) ||
			!w.deadlines[2].Equal(start.Add(12*time.Second)) {
			t.Fatalf("writes=%d deadlines=%v", w.writes, w.deadlines)
		}
	})
}

func TestDirectoryWriteFailure(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), DirectoryTimeout)
	defer cancel()
	w := &directoryWriter{ResponseRecorder: httptest.NewRecorder()}
	w.onWrite = func(i int) error {
		if i == 2 {
			return io.ErrClosedPipe
		}
		return nil
	}
	writeDirectory(ctx, w, directorySequence{{1}, {2}, {3}})
	if w.writes != 2 || !bytes.Equal(w.Body.Bytes(), []byte{1}) {
		t.Fatal("write continued after failure")
	}
}
