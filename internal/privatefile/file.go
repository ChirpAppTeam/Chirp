//go:build !windows

// Package privatefile creates and checks per-user key files.
package privatefile

import "os"

func Create(path string) (*os.File, error) {
	return os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
}

func IsPrivate(_ string, st os.FileInfo) bool {
	return st.Mode().IsRegular() && st.Mode().Perm()&0077 == 0
}
