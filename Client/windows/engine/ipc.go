//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"io"
	"sync"
	"time"
)

const maxControlFrame = 16 << 20 // also enforced by ControlFrames in the desktop host

type writer struct {
	control sync.Mutex
	mu      sync.Mutex
	dst     io.Writer
	stop    context.CancelFunc
}

func (w *writer) send(payload obj, realtime bool) {
	// Serialize control messages in order, but don't exclude audio while
	// projecting a large directory or room into JSON.
	if !realtime {
		w.control.Lock()
		defer w.control.Unlock()
	}
	line, e := json.Marshal(payload)
	if e != nil || len(line) > maxControlFrame {
		clear(line)
		w.stop()
		return
	}
	line = append(line, '\n')
	defer clear(line)
	// Downlink only. One synchronous write per existing RTP reader, no
	// worker, backlog or retry. Never hold the room gate over a pipe write.
	w.mu.Lock()
	defer w.mu.Unlock()
	if realtime {
		data, _ := payload["data"].(obj)
		deadline, _ := data["deadline"].(int64)
		if ticks() >= deadline {
			return
		}
	}
	n, e := w.dst.Write(line)
	if e != nil || n != len(line) {
		w.stop()
	}
}
func (w *writer) event(name string, value any) {
	w.send(obj{"event": name, "data": value}, name == "audio")
}
func (w *writer) answer(id int64, value any, err error) {
	if id <= 0 {
		return
	}
	if err != nil {
		w.send(obj{"id": id, "error": errorCode(err), "temporary": transient(err)}, false)
		return
	}
	w.send(obj{"id": id, "data": value}, false)
}
func decodeCommand(line []byte) (command, error) {
	var c command
	d := json.NewDecoder(bytes.NewReader(line))
	d.DisallowUnknownFields()
	if d.Decode(&c) != nil || d.Decode(new(any)) != io.EOF || c.ID < 0 || c.ID == 0 && c.Op != "voice" || c.Op == "" || len(c.Op) > 64 {
		c.Args.wipe()
		// If the envelope is intact, one unsupported argument must not
		// bring down an unrelated active call.
		return command{ID: c.ID}, invalid
	}
	return c, nil
}

func (c command) urgent() bool {
	switch c.Op {
	case "lock", "logout", "shutdown", "stopReconnect":
		return true
	}
	return false
}

// An explicit leave must interrupt a long export for that admission. A stale
// leave from the previous room must never interrupt work in the new one.
func (c command) interrupts(other command) bool {
	if other.urgent() {
		return false
	}
	switch c.Op {
	case "cancelEnter":
		return c.Args.Attempt != "" && c.Args.Attempt == other.Args.Attempt && (other.Op == "preflight" || other.Op == "enter")
	case "stopReconnect":
		return other.Op == "reconnect" || other.Op == "resumeIdle" || other.Op == "resumeSaved"
	case "leave":
		return c.Args.Entry != "" && c.Args.Entry == other.Args.Entry && (other.Op == "saveFile" || other.Op == "preview")
	}
	return c.urgent()
}

type queued struct {
	command
	ctx    context.Context
	cancel context.CancelFunc
}

// A bounded, single-reader control pipe. Cancellation and capture do not
// depend on the timing of HTTP operations or file synchronization.
func (e *application) serve(ctx context.Context, src io.Reader, w *writer) {
	ctx, stop := context.WithCancel(ctx)
	defer stop()
	queue := make(chan queued, 48)
	lifecycle := make(chan queued, 4)
	var calls sync.Map
	go func() {
		defer stop()
		input := bufio.NewScanner(src)
		input.Buffer(make([]byte, 16<<10), 1<<20)
		for input.Scan() {
			line := input.Bytes()
			cmd, err := decodeCommand(line)
			clear(line)
			if ctx.Err() != nil {
				cmd.Args.wipe()
				return
			}
			if err != nil {
				if cmd.ID <= 0 {
					return
				}
				w.answer(cmd.ID, nil, err)
				continue
			}
			if cmd.Op == "cancelEnter" || cmd.Op == "leave" || cmd.urgent() {
				calls.Range(func(_, v any) bool {
					item := v.(queued)
					if cmd.interrupts(item.command) {
						item.cancel()
					}
					return true
				})
				if cmd.Op == "cancelEnter" {
					cmd.Args.wipe()
					w.answer(cmd.ID, nil, nil)
					continue
				}
			}
			if handled, err := e.immediate(cmd); handled {
				w.answer(cmd.ID, nil, err)
				cmd.Args.wipe()
				continue
			}
			child, cancel := context.WithTimeout(ctx, 50*time.Second)
			item := queued{cmd, child, cancel}
			if _, exists := calls.LoadOrStore(cmd.ID, item); exists {
				cancel()
				cmd.Args.wipe()
				return
			}
			if cmd.urgent() {
				// Lock and shutdown bypass a backlog of cancelled requests.
				select {
				case lifecycle <- item:
				case <-ctx.Done():
					cancel()
					cmd.Args.wipe()
					return
				}
				if cmd.Op == "shutdown" {
					<-ctx.Done()
					return
				}
				continue
			}
			// There is only one queue writer. Interrupt a preparation only
			// if the corresponding server-side cancellation can be queued.
			if cmd.Op == "fileAction" && cmd.Args.Action == "cancel" && len(queue) < cap(queue) {
				if handled, err := e.interruptFilePreparation(cmd.Args); handled {
					calls.Delete(cmd.ID)
					cancel()
					cmd.Args.wipe()
					w.answer(cmd.ID, nil, err)
					continue
				}
			}
			select {
			case queue <- item:
			case <-ctx.Done():
				cancel()
				cmd.Args.wipe()
				return
			default:
				calls.Delete(cmd.ID)
				cancel()
				cmd.Args.wipe()
				w.answer(cmd.ID, nil, busy)
			}
		}
	}()
	poll := time.NewTicker(500 * time.Millisecond)
	defer poll.Stop()
	defer func() {
		end, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		e.disconnect(end, true)
		e.dropContinuity()
		if e.v != nil {
			e.v.wipe()
		}
	}()
	run := func(q queued) bool {
		var value any
		err := q.ctx.Err()
		if err == nil {
			value, err = e.command(q.ctx, q.command)
		}
		calls.Delete(q.ID)
		q.cancel()
		q.Args.wipe()
		w.answer(q.ID, value, err)
		return q.Op == "shutdown"
	}
	for ctx.Err() == nil {
		select {
		case q := <-lifecycle:
			if run(q) {
				return
			}
			continue
		default:
		}
		var session, room <-chan struct{}
		if e.l != nil {
			session = e.l.ctx.Done()
		}
		if r := e.room.Load(); r != nil {
			room = r.ctx.Done()
		}
		var exchange <-chan outcome
		if e.sas != nil {
			exchange = e.sas.done
		}
		select {
		case <-ctx.Done():
			return
		case <-session:
			e.loginEnded()
		case <-room:
			_ = e.leave(ctx)
		case result := <-exchange:
			e.nextSAS(result)
		case <-poll.C:
			// Periodic reconnects share the same cancellation path as user commands.
			// ID zero is never used by a queued command.
			tick, cancel := context.WithCancel(ctx)
			calls.Store(int64(0), queued{command: command{Op: "reconnect"}, ctx: tick, cancel: cancel})
			if len(lifecycle) == 0 {
				e.tick(tick)
			}
			calls.Delete(int64(0))
			cancel()
		case q := <-lifecycle:
			if run(q) {
				return
			}
		case q := <-queue:
			if run(q) {
				return
			}
		}
	}
}
