//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"
)

func TestLogConsentAndVoiceSamples(t *testing.T) {
	dir := t.TempDir()
	log := openClientLog(dir, dir, time.Now)
	defer log.shutdown()
	e := &application{log: log}
	on := func(enable bool) { invoke(t, e, "logs", arguments{Action: "set", Enabled: enable}) }
	on(true)
	before := log.measure(logActions["enter"])
	r := &admission{}
	r.diagnostics.forEpoch(log.epoch()).measure(1000 * time.Millisecond)
	invoke(t, e, "logs", arguments{Action: "clear"})
	if log.epoch() == 0 {
		t.Fatal("clearing disabled logging")
	}
	before(nil)
	r.flushVoiceDiagnostics(log)
	if _, err := log.export(t.Context(), dir); !errors.Is(err, failure("LOG_EMPTY")) {
		t.Fatal("outstanding old metrics appeared after clear", err)
	}
	delayed := log.measure(logActions["chat"])
	r.diagnostics.forEpoch(log.epoch()).measure(500 * time.Millisecond)
	on(false)
	on(true)
	delayed(nil)
	m := r.diagnostics.forEpoch(log.epoch())
	m.measure(30 * time.Nanosecond)
	m.measure(70 * time.Nanosecond)
	m.oversize = 3
	r.flushVoiceDiagnostics(log)
	r.flushVoiceDiagnostics(log)
	invoke(t, e, "logs", arguments{Action: "captureInitialized", Enabled: true})
	if _, err := e.logging(t.Context(), arguments{Action: "user-supplied-event"}); !errors.Is(err, invalid) {
		t.Fatal("recorded arbitrary log action", err)
	}
	name, err := log.export(t.Context(), log.store.dir)
	check(t, err)
	path := filepath.Join(log.store.dir, name)
	db, err := openLogDB(path, false)
	check(t, err)
	defer db.Close()
	var n int
	check(t, db.QueryRow("SELECT (SELECT COUNT(*) FROM chat) + (SELECT COUNT(*) FROM room)").Scan(&n))
	if n != 0 {
		t.Fatal("logged with an expired consent token")
	}
	check(t, db.QueryRow("SELECT COUNT(*) FROM crypto").Scan(&n))
	if n != 2 {
		t.Fatal("duplicated or missing voice samples", n)
	}
	for query, want := range map[string]map[string]int{
		"SELECT details FROM crypto WHERE event='voiceDecrypt'":         {"frames": 2, "total_ns": 100, "max_ns": 70},
		"SELECT details FROM crypto WHERE event='voicePayloadTooLarge'": {"count": 3},
		"SELECT details FROM audio WHERE event='captureInitialized'":    {"sample_rate_hz": 48000, "channels": 1, "rnnoise": 1},
	} {
		var raw string
		check(t, db.QueryRow(query).Scan(&raw))
		got := map[string]int{}
		check(t, json.Unmarshal([]byte(raw), &got))
		if len(got) != len(want) {
			t.Fatal("unexpected diagnostic fields", got)
		}
		for key, v := range want {
			if got[key] != v {
				t.Fatal("unexpected metric", key, got[key])
			}
		}
	}
	check(t, db.Close())
	invoke(t, e, "logs", arguments{Action: "clear"})
	if _, err := os.Stat(path); err != nil {
		t.Fatal("cleared a user export", err)
	}
	if _, err = log.export(t.Context(), dir); !errors.Is(err, failure("LOG_EMPTY")) {
		t.Fatal("retained local logs", err)
	}
}

func TestLogRetentionBoundary(t *testing.T) {
	dir := t.TempDir()
	var clock atomic.Int64
	clock.Store(100*logHourMS + 72000)
	log := openClientLog(dir, dir, func() time.Time { return time.UnixMilli(clock.Load()) })
	defer log.shutdown()
	check(t, log.sync(func() error { return log.setEnabled(true) }))
	log.measure(logActions["enter"])(nil)
	clock.Add(1)
	log.measure(logActions["leave"])(nil)
	check(t, log.sync(func() error { return log.setEnabled(false) }))
	clock.Add(logRetentionMS)
	name, err := log.export(t.Context(), dir)
	check(t, err)
	db, err := openLogDB(filepath.Join(dir, name), false)
	check(t, err)
	defer db.Close()
	var n int
	var event string
	check(t, db.QueryRow("SELECT count(*),min(event) FROM room").Scan(&n, &event))
	if n != 1 || event != "leave" {
		t.Fatal("wrong 24-hour log boundary", n, event)
	}
	clock.Add(1)
	if _, err = log.export(t.Context(), dir); !errors.Is(err, failure("LOG_EMPTY")) {
		t.Fatal("disabled diagnostics were not pruned", err)
	}
}
