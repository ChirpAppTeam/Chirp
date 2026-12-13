//go:build windows && amd64

package main

import (
	"bytes"
	"errors"
	"golang.org/x/sys/windows"
	"os"
	"path/filepath"
	"testing"
)

func TestWindowsLocalProtection(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "桌面配置")
	h, err := lockStore(dir)
	check(t, err)
	if other, err := lockStore(dir); !errors.Is(err, storeBusy) {
		if err == nil {
			windows.CloseHandle(other)
		}
		windows.CloseHandle(h)
		t.Fatal("two protocol processes can access the same profile", err)
	}
	check(t, windows.CloseHandle(h))
	h, err = lockStore(dir)
	check(t, err)
	defer windows.CloseHandle(h)

	secret := id()
	box, err := protect(secret, true)
	check(t, err)
	if bytes.Contains(box, secret) {
		t.Fatal("DPAPI protected file contains plaintext")
	}
	value, err := protect(box, false)
	check(t, err)
	if !bytes.Equal(secret, value) {
		t.Fatal("DPAPI did not round-trip")
	}
	box[len(box)-1] ^= 1
	if _, err := protect(box, false); !errors.Is(err, storeError) {
		t.Fatal("damaged DPAPI envelope accepted")
	}
}

func TestWindowsFileExport(t *testing.T) {
	dir := t.TempDir()
	tmp := filepath.Join(dir, ".chirp-test.tmp")
	path := filepath.Join(dir, saveName("收件箱:附件.txt"))
	file, err := os.Create(tmp)
	check(t, err)
	defer file.Close()
	check(t, markDownload(tmp))
	_, err = file.WriteString("first")
	check(t, err)
	check(t, file.Close())
	check(t, publishDownload(tmp, path))
	mark, err := os.ReadFile(path + ":Zone.Identifier")
	check(t, err)
	if !bytes.Contains(mark, []byte("ZoneId=3")) {
		t.Fatal("lost file origin")
	}
	check(t, os.WriteFile(tmp, []byte("second"), 0600))
	check(t, markDownload(tmp))
	if err := publishDownload(tmp, path); !errors.Is(err, os.ErrExist) {
		t.Fatal("did not refuse name collision", err)
	}
	saved, err := os.ReadFile(path)
	check(t, err)
	if string(saved) != "first" {
		t.Fatal("replaced an existing export")
	}
}
