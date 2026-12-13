//go:build windows

package main

import (
	"os"

	"golang.org/x/sys/windows"
)

func markDownload(tmp string) error {
	return os.WriteFile(tmp+":Zone.Identifier", []byte("[ZoneTransfer]\r\nZoneId=3\r\n"), 0600)
}

// Do not replace an existing file, including one created during decoding.
func publishDownload(tmp, path string) error {
	a, e := windows.UTF16PtrFromString(tmp)
	if e != nil {
		return e
	}
	b, e := windows.UTF16PtrFromString(path)
	if e != nil {
		return e
	}
	return windows.MoveFile(a, b)
}
