package httpapi

import (
	"context"
	"net/http"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
)

// Cancellation stops upstream work. Expire both HTTP/2 directions as well
// to interrupt a body read or a write stalled on the peer's flow control.
// The handler must join this callback before returning the response writer.
func interruptStream(ctx context.Context, w http.ResponseWriter) func() {
	return interruptIO(ctx, w, true)
}

func interruptIO(ctx context.Context, w http.ResponseWriter, interruptWrite bool) func() {
	done := make(chan struct{})
	stop := context.AfterFunc(ctx, func() {
		defer close(done)
		ctl := http.NewResponseController(w)
		// A deadline equal to the current clock tick can arm an asynchronous
		// timer in HTTP/2. Reset writes first, before waking a blocked body
		// reader that could otherwise send a stray 400 during logout.
		expired := time.Now().Add(-time.Second)
		if interruptWrite {
			_ = ctl.SetWriteDeadline(expired)
		}
		_ = ctl.SetReadDeadline(expired)
	})
	return func() {
		if !stop() {
			<-done
		}
	}
}

func startEvents(w http.ResponseWriter) bool {
	w.Header().Set("Content-Type", "application/cbor-seq")
	w.WriteHeader(http.StatusOK)
	return http.NewResponseController(w).Flush() == nil
}

// A slow peer gets a deadline for the individual event, never for the idle
// interval between successive snapshots.
func writeEvent(w http.ResponseWriter, event any) bool {
	data, err := httprequest.Encode(event)
	if err != nil {
		return false
	}
	return writeItem(w, data, time.Time{})
}

func itemDeadline(end time.Time) time.Time {
	deadline := time.Now().Add(3 * time.Second)
	if !end.IsZero() && end.Before(deadline) {
		return end
	}
	return deadline
}

func writeItem(w http.ResponseWriter, data []byte, end time.Time) bool {
	ctl := http.NewResponseController(w)
	deadline := itemDeadline(end)
	_ = ctl.SetWriteDeadline(deadline)
	if n, err := w.Write(data); err != nil || n != len(data) || ctl.Flush() != nil || !time.Now().Before(deadline) {
		return false
	}
	if end.IsZero() {
		_ = ctl.SetWriteDeadline(time.Time{})
	}
	return true
}

func writeDirectory(ctx context.Context, w http.ResponseWriter, seq directorySequence) {
	end, _ := ctx.Deadline()
	ctl := http.NewResponseController(w)
	_ = ctl.SetWriteDeadline(itemDeadline(end))
	if ctx.Err() != nil || !startEvents(w) {
		return
	}
	for _, item := range seq {
		if ctx.Err() != nil || !time.Now().Before(end) || !writeItem(w, item, end) {
			// Never substitute a CBOR error or a synthetic end after headers.
			_ = ctl.SetWriteDeadline(time.Now().Add(-time.Second))
			return
		}
	}
}
