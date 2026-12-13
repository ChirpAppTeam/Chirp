// Package logging owns structured application logs and their storage lifecycle.
package logging

import (
	"io"
	"log/slog"
	"os"
	"sync"
	"time"
)

// File writer diagnostics go directly to stderr to avoid recursion.
func Open(directory string, level slog.Level) (*slog.Logger, io.Closer, error) {
	sink, err := newDailyWriter(directory, newDiagnostic(os.Stderr))
	if err != nil {
		return nil, nil, err
	}
	host, _ := os.Hostname()
	logger := slog.New(slog.NewJSONHandler(sink, &slog.HandlerOptions{Level: level})).With("service", "chirp", "instance", host)
	return logger, sink, nil
}

type diagnostic struct {
	mu     sync.Mutex
	logger *slog.Logger
	last   time.Time
}

func newDiagnostic(output io.Writer) *diagnostic {
	return &diagnostic{logger: slog.New(slog.NewJSONHandler(output, nil)).With("service", "chirp", "module", "logging")}
}

func (d *diagnostic) report(event string, err error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if time.Since(d.last) < 30*time.Second {
		return
	}
	d.last = time.Now()
	d.logger.Error("Log output unavailable", "event", event, "error", err)
}
