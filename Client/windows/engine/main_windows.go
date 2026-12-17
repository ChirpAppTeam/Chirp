//go:build windows && amd64

package main

import (
	"context"
	flags "flag"
	"fmt"
	"os"
	"path/filepath"
	"runtime/debug"
	"time"

	"golang.org/x/sys/windows"
)

const storeBusy failure = "IDENTITY_STORE_IN_USE"

// AppInstance handles activation in the current desktop session. Protect
// the actual identity store as well, including during a rapid relaunch,
// a second Windows session or the uninstaller's Hello cleanup.
func lockStore(dir string) (windows.Handle, error) {
	if os.MkdirAll(dir, 0700) != nil {
		return windows.InvalidHandle, storeError
	}
	path, err := windows.UTF16PtrFromString(filepath.Join(dir, "identity.lock"))
	if err != nil {
		return windows.InvalidHandle, storeError
	}
	h, err := windows.CreateFile(path, windows.GENERIC_READ|windows.GENERIC_WRITE, 0, nil,
		windows.OPEN_ALWAYS, windows.FILE_ATTRIBUTE_NORMAL|windows.FILE_FLAG_OPEN_REPARSE_POINT, 0)
	if err == windows.ERROR_SHARING_VIOLATION {
		return windows.InvalidHandle, storeBusy
	}
	if err != nil {
		return windows.InvalidHandle, storeError
	}
	return h, nil
}

func profilePaths(dir, logs string) bool {
	return localPath(dir) && logs == dir && filepath.Base(dir) == "RoomSecurityV1" && filepath.Base(filepath.Dir(dir)) == "Windows"
}

func main() {
	debug.SetTraceback("none")
	dir := flags.String("data", "", "private data directory")
	logs := flags.String("log-cache", "", "private diagnostic cache")
	flags.Parse()
	if flags.NArg() != 0 || !profilePaths(*dir, *logs) {
		os.Exit(2)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	output := &writer{dst: os.Stdout, stop: cancel}
	lock, err := lockStore(*dir)
	if err != nil {
		output.event("fatal", errorCode(err))
		return
	}
	defer windows.CloseHandle(lock)
	if !loadNative() {
		output.event("fatal", "NATIVE_FAILURE")
		return
	}
	app := newApplication(*dir, protect, output.event)
	version := windows.RtlGetVersion()
	systemVersion = fmt.Sprintf("%d.%d.%d", version.MajorVersion, version.MinorVersion, version.BuildNumber)
	app.log = openClientLog(*dir, *logs, time.Now)
	defer app.log.shutdown()
	go app.clock.monitor(ctx, output.event)
	app.serve(ctx, os.Stdin, output)
}
