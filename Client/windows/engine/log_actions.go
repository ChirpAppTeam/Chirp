//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
)

var systemVersion string // Numeric Windows release only, initialized before logging starts.

func logEnvironment() obj {
	info := obj{"platform": runtime.GOOS, "app_version": "2026.12.21", "app_build": 2, "protocol": 6, "profile": httpapi.ApplicationProfile}
	if systemVersion != "" {
		info["os_version"] = systemVersion
	}
	return info
}

// Opt in only. This table is the complete mapping from local commands to
// diagnostic names. No payload, identifier, arbitrary error, URI or path
// enters a row. Never use a server-supplied value as a SQL table name.
var logActions = map[string]logOp{
	"resumeSaved": {"account", "login"}, "resumeIdle": {"account", "login"}, "setLaunch": {"settings", "loginOnLaunch"},
	"connect": {"network", "connect"}, "login": {"account", "login"}, "logout": {"account", "logout"},
	"prepareIdentity": {"identity", "prepare"}, "submitIdentity": {"identity", "submit"}, "readBack": {"identity", "readBack"},
	"requestStatus": {"identity", "check"}, "pickup": {"identity", "pickup"}, "startSAS": {"identity", "startVerification"},
	"confirmSAS": {"identity", "confirmVerification"}, "friend": {"identity", "editTrust"}, "revoke": {"identity", "revoke"},
	"unlock": {"account", "unlock"}, "profile": {"account", "editProfile"}, "commit": {"account", "administration"},
	"preflight": {"room", "preflight"}, "enter": {"room", "enter"}, "leave": {"room", "leave"},
	"chat": {"chat", "sendMessage"}, "sendFile": {"attachment", "prepare"},
	"saveFile": {"attachment", "exportAttachment"}, "clearCache": {"attachment", "clearCache"},
	"mute": {"audio", "mute"}, "interrupt": {"audio", "interruption"}, "listening": {"audio", "listen"},
	"retryAudio": {"call", "retryAudio"}, "setHello": {"settings", "loginProtection"},
	"cancelIdentity": {"identity", "cancelSetup"}, "requestAgain": {"identity", "reapply"},
	"discardPending": {"identity", "discardPending"}, "review": {"identity", "reviewDevice"},
	"trustUsage": {"identity", "trustUsage"}, "previewForget": {"identity", "previewForget"}, "forgetSeen": {"identity", "forgetSeen"},
	"cancelSAS": {"identity", "cancelVerification"}, "devices": {"account", "devices"},
	"mismatchSAS": {"identity", "rejectVerification"},
	"challenge":   {"account", "reviewAdministration"}, "cancelChallenge": {"account", "cancelAdministration"},
	"admin": {"account", "administrationList"}, "lock": {"account", "lock"},
	"retryClock": {"network", "retryClock"}, "cancelPlan": {"room", "cancelEntry"},
}
var networkActions = map[string]logOp{
	"/room/group/permit": {"network", "permit"}, "/room/heartbeat": {"network", "heartbeat"},
	"/room/group/accept": {"room", "accept"}, "/room/group/abort": {"room", "abort"},
	"/room/group/report": {"room", "report"}, "/room/group/chat": {"network", "sendChat"},
	"/sync/get": {"network", "readSync"}, "/sync/put": {"network", "writeSync"},
	"/files/complete": {"network", "completeUpload"}, "/files/received": {"network", "confirmDelivery"},
}

func (l *clientLog) export(ctx context.Context, folder string) (string, error) {
	if !localPath(folder) {
		return "", invalid
	}
	var name string
	err := l.sync(func() error {
		if err := ctx.Err(); err != nil {
			return err
		}
		now, e := l.flush()
		if e != nil {
			return e
		}
		path, e := l.store.snapshot(now)
		if e != nil {
			return e
		}
		defer removeLogFiles(path)
		in, e := os.Open(path)
		if e != nil {
			return e
		}
		defer in.Close()
		if err := ctx.Err(); err != nil {
			return err
		}
		name = "Windows_" + time.UnixMilli(now).UTC().Format("2006-01-02_150405Z") + ".chirplog"
		dest := filepath.Join(folder, name)
		out, e := os.OpenFile(dest, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if e != nil {
			return e
		}
		_, e = io.Copy(out, in)
		if e == nil {
			e = out.Sync()
		}
		e = errors.Join(e, out.Close(), ctx.Err())
		if e != nil {
			os.Remove(dest)
		}
		return e
	})
	if errors.Is(err, errLogEmpty) {
		return "", failure("LOG_EMPTY")
	}
	if errors.Is(err, os.ErrExist) {
		return "", failure("FILE_ALREADY_EXISTS")
	}
	if err != nil {
		return "", failure("LOG_EXPORT_FAILED")
	}
	return name, nil
}
func (e *application) logging(ctx context.Context, a arguments) (obj, error) {
	l := e.log
	if l == nil {
		return nil, failure("LOG_UNAVAILABLE")
	}
	var name string
	var err error
	switch a.Action {
	case "get":
	case "set":
		err = l.sync(func() error { return l.setEnabled(a.Enabled) })
	case "clear":
		err = l.sync(l.clear)
	case "export":
		finish := l.measure(logOp{"settings", "exportLogs"})
		name, err = l.export(ctx, a.Path)
		finish(err)
	case "captureInitialized":
		// The processor always receives 48 kHz mono. Never include the
		// hardware name, endpoint ID, or an arbitrary client-supplied string.
		l.record(l.epoch(), logEntry{op: logOp{"audio", "captureInitialized"}, details: obj{"sample_rate_hz": 48000, "channels": 1, "rnnoise": flag(a.Enabled)}})
	case "captureFailed", "renderFailed", "deviceChanged":
		l.record(l.epoch(), logEntry{op: logOp{"audio", a.Action}})
	case "voiceActivation":
		event := "disableVoiceActivation"
		if a.Enabled {
			event = "enableVoiceActivation"
		}
		l.record(l.epoch(), logEntry{op: logOp{"audio", event}})
	case "voiceThreshold":
		l.record(l.epoch(), logEntry{op: logOp{"audio", "changeActivationThreshold"}})
	case "compose", "discardDraft", "restoreDraft":
		l.record(l.epoch(), logEntry{op: logOp{"chat", a.Action}})
	case "selectFile", "selectPhoto", "prepareExport", "previewAttachment":
		l.record(l.epoch(), logEntry{op: logOp{"attachment", a.Action}})
	case "rooms", "stage", "friends", "profile", "settings", "admin", "logSettings", "soundSettings", "cacheSettings":
		l.record(l.epoch(), logEntry{op: logOp{"navigation", a.Action}})
	default:
		return nil, invalid
	}
	if err != nil && a.Action != "export" {
		return nil, failure("LOG_UNAVAILABLE")
	}
	return obj{"enabled": l.epoch() != 0, "name": name}, err
}
