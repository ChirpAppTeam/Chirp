//go:build darwin && cgo && chirp_native

package main

import "os"

func markDownload(string) error              { return nil }
func publishDownload(tmp, path string) error { return os.Link(tmp, path) }
