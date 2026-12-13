//go:build unix

package main

import (
	"os"

	"golang.org/x/sys/unix"
)

// Lock the directory itself. The kernel releases the lock on close or exit,
// including when a second process uses a different path to the same directory.
func lockDataDir(dir string) (*os.File, error) {
	f, err := os.Open(dir)
	if err != nil {
		return nil, err
	}
	if err := unix.Flock(int(f.Fd()), unix.LOCK_EX|unix.LOCK_NB); err != nil {
		f.Close()
		return nil, err
	}
	return f, nil
}
