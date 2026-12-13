//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestAttachmentControlEvents(t *testing.T) {
	for _, tc := range []struct {
		item          transfer
		action, event string
	}{
		{transfer{own: true}, "cancel", "cancelPreparation"},
		{transfer{own: true, sent: true}, "cancel", "cancelUpload"},
		{transfer{own: true, publicationUnknown: true}, "cancel", "cancelUpload"},
		{transfer{own: true}, "pause", "pauseUpload"},
		{transfer{own: true}, "resume", "retryUpload"},
		{transfer{}, "pause", "pauseDownload"},
		{transfer{}, "resume", "retryDownload"},
		{transfer{cached: true}, "resume", "retryReceipt"},
	} {
		if got := tc.item.controlEvent(tc.action); got != (logOp{"attachment", tc.event}) {
			t.Fatalf("expected %s, got %v", tc.event, got)
		}
	}
	if got := (&transfer{}).controlEvent("unrecognized"); got != (logOp{}) {
		t.Fatal("unexpected control event", got)
	}
}

// Exercise the real logging boundary and a local, two-party V6 transfer.
// No IPC fields, identifiers or file data should reach the exported database.
func TestChatDiagnostics(t *testing.T) {
	dir := t.TempDir()
	log := openClientLog(dir, dir, time.Now)
	t.Cleanup(log.shutdown)
	e := &application{log: log}
	invoke(t, e, "logs", arguments{Action: "compose"})
	invoke(t, e, "logs", arguments{Action: "set", Enabled: true})
	const private = "private-fixture-123456"
	for _, action := range []string{"compose", "discardDraft", "restoreDraft", "selectPhoto", "selectFile",
		"previewAttachment", "prepareExport", "voiceActivation", "voiceThreshold"} {
		invoke(t, e, "logs", arguments{Action: action, Text: private, Path: private, ID: private, Secret: []byte(private)})
	}
	invoke(t, e, "logs", arguments{Action: "voiceActivation", Enabled: true})
	if _, err := e.logging(t.Context(), arguments{Action: "compose" + private}); !errors.Is(err, invalid) {
		t.Fatal("accepted unrecognized draft event", err)
	}

	g := gateway(t)
	a, _ := g.register(t, "Robin", nil)
	b, _ := g.register(t, "Finch", a)
	verifyFriends(t, a, b)
	a.t.log, b.t.log = log, log
	x := enterTest(t, a)
	x.liveRound(t, 1)
	y := enterTest(t, b)
	y.liveRound(t, 2)
	round := x.liveRound(t, 2)
	e.l, e.v = a, a.v
	e.room.Store(x.admission)
	audience := x.viewData()["audience"].(string)
	invoke(t, e, "chat", arguments{Entry: x.entry, Group: round, Audience: audience, Text: private})
	y.message(t, private, 1)
	path := filepath.Join(dir, private+".png")
	check(t, os.WriteFile(path, []byte(private), 0600))
	file := invoke(t, e, "sendFile", arguments{Entry: x.entry, Audience: audience, Epoch: 1,
		Maintenance: a.lobby.Load().Maintenance.Revision, Path: path, Mime: "image/png", Data: []byte(private)})
	id := file["id"].(string)
	waitTransfer(t, y.files.(*library), id, func(item *transfer) bool { return item.cached && item.reported })
	name, err := log.export(t.Context(), dir)
	check(t, err)
	exported := filepath.Join(dir, name)
	raw, err := os.ReadFile(exported)
	check(t, err)
	for _, value := range []string{private, id, x.entry, y.entry, audience, round, hx(a.own.Account)} {
		if bytes.Contains(raw, []byte(value)) {
			t.Fatal("private content or identifier in diagnostic export")
		}
	}
	db, err := openLogDB(exported, false)
	check(t, err)
	defer db.Close()
	for table, events := range map[string][]string{
		"chat":       {"compose", "discardDraft", "restoreDraft", "sendMessage", "sendAttachment"},
		"attachment": {"selectPhoto", "selectFile", "previewAttachment", "prepareExport"},
		"audio":      {"enableVoiceActivation", "disableVoiceActivation", "changeActivationThreshold"},
		"crypto":     {"attachmentEncrypt", "attachmentDecrypt", "thumbnailEncrypt", "thumbnailDecrypt"},
	} {
		for _, event := range events {
			var count, details, measured int
			check(t, db.QueryRow("SELECT count(*), count(details), count(duration_us) FROM "+table+" WHERE event=?", event).
				Scan(&count, &details, &measured))
			if details != 0 || count == 0 || table != "crypto" && count != 1 ||
				(table == "crypto" || event == "sendMessage" || event == "sendAttachment") && measured != count {
				t.Fatal("unexpected diagnostic event", table, event, count, details, measured)
			}
		}
	}
}
