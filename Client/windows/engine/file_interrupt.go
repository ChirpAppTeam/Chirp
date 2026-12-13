//go:build windows || (darwin && cgo && chirp_native)

package main

// A chat command may be waiting for its HTTP reply while a prepared file
// waits for the same sender. Invalidate that worker at input time, before it
// can acquire the chain. Only the regular command loop talks to the server.
func (e *application) interruptFilePreparation(a arguments) (handled bool, err error) {
	r := e.room.Load()
	if r == nil || a.Entry == "" || a.Entry != r.entry || a.ID == "" {
		return false, nil
	}
	f, ok := r.files.(*library)
	if !ok {
		return false, nil
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.closed || f.clearing || r.ctx.Err() != nil || e.room.Load() != r || a.Epoch != 0 && a.Epoch != f.epoch {
		return true, noFile
	}
	item := f.items[a.ID]
	if item == nil || !item.own || !item.running || item.sent || item.discarded || item.needsCancel ||
		item.state.State.Terminal() || item.state.CompletedAt != 0 {
		return false, nil
	}
	if !item.attempted {
		// reserve() takes this same lock before setting attempted. The
		// worker will emit the final state and release its private cache.
		finish := r.l.t.log.measure(item.controlEvent("cancel"))
		item.phase, item.problem = "cancelled", ""
		f.discardLocked(item)
		finish(nil)
		return true, nil
	}
	// The descriptor may already be sealed. Its submission uses r.ctx,
	// so cancelling only this job still lets the original reply settle.
	item.needsCancel, item.paused = true, true
	item.cancel()
	return false, nil
}
