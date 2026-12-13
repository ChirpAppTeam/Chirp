//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"strings"
	"time"

	"github.com/livekit/mediatransportutil/pkg/red"
	"github.com/pion/webrtc/v4"
)

// Leave room in a single RTP packet for the 30-byte authenticated frame
// overhead, matching the Apple transport's 1100-byte uplink limit.
const maxOutgoingOpus = 1100 - 30

// The callback is a synchronous final handoff, never a queue. The receipt is
// valid only in this process and only for this exact native binding.
func (r *admission) sealVoice(group string, opus []byte, deliver func([]byte)) bool {
	if len(opus) < 1 || len(opus) > maxOutgoingOpus {
		if g := r.l.t.log.epoch(); g != 0 && len(opus) > maxOutgoingOpus {
			r.gate.Lock()
			if r.l.t.log.epoch() == g {
				r.diagnostics.forEpoch(g).oversize++
			}
			r.gate.Unlock()
		}
		return false
	}
	r.gate.Lock()
	defer r.gate.Unlock()
	if !r.allowed() || !r.mic || r.interrupted || r.live.name != group || r.tx == nil || !abiPermitted(r.tx) {
		return false
	}
	out := make([]byte, len(opus)+30)
	n, token, rc := abiFrame(r.tx, key(group), opus, out)
	if rc == frameInternal {
		r.stop(nativeError)
	}
	if rc == frameExhausted {
		r.txExhausted = true
	}
	if rc != frameOK || n != len(out) || !r.allowed() || !abiValid(r.tx, token) {
		return false
	}
	deliver(out)
	return true
}

func (r *admission) openVoice(peer, codec string, packet []byte, current func() bool, deliver func(string, []byte, int64)) bool {
	isRED := strings.EqualFold(codec, "audio/red")
	if len(packet) < 31 || len(packet) > 4126 || !isRED && !strings.EqualFold(codec, webrtc.MimeTypeOpus) {
		return false
	}
	r.gate.Lock()
	defer r.gate.Unlock()
	b := r.rx[peer]
	if r.playbackDeadline() <= ticks() || r.interrupted || !r.listen || b == nil || !current() || !abiPermitted(b) {
		return false
	}
	plain := make([]byte, len(packet)-30)
	defer clear(plain)
	g := r.l.t.log.epoch()
	var start time.Time
	if g != 0 {
		start = time.Now()
	}
	n, token, rc := abiFrame(b, nil, packet, plain)
	if g != 0 {
		r.diagnostics.forEpoch(g).measure(time.Since(start))
	}
	if rc == frameInternal {
		r.stop(nativeError)
	}
	if rc != frameOK || n != len(plain) {
		return false
	}
	if isRED {
		var err error
		plain, err = red.ExtractPrimaryEncoding(plain)
		if err != nil {
			return false
		}
	}
	until := r.playbackDeadline()
	if len(plain) == 0 || len(plain) > 1275 || !current() || until <= ticks() || !abiValid(b, token) {
		return false
	}
	deliver(r.live.name, plain, min(until, ticks()+160))
	return true
}
