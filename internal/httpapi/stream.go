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
		now := time.Now()
		_ = ctl.SetReadDeadline(now)
		if interruptWrite {
			_ = ctl.SetWriteDeadline(now)
		}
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
	ctl := http.NewResponseController(w)
	_ = ctl.SetWriteDeadline(time.Now().Add(3 * time.Second))
	if _, err = w.Write(data); err != nil || ctl.Flush() != nil {
		return false
	}
	_ = ctl.SetWriteDeadline(time.Time{})
	return true
}
