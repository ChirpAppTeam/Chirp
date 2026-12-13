package privatefile

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func TestCreateExclusiveAndPrivate(t *testing.T) {
	path := filepath.Join(t.TempDir(), "sample")
	f, err := Create(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := f.Close(); err != nil {
		t.Fatal(err)
	}
	st, err := os.Lstat(path)
	if err != nil || !IsPrivate(path, st) {
		t.Fatalf("expected a private regular file: %v", err)
	}
	if _, err = Create(path); !errors.Is(err, os.ErrExist) {
		t.Fatalf("expected exclusive creation, got %v", err)
	}
}
