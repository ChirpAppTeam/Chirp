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
	if !r.voiceAllowed(group) || !abiPermitted(r.tx) {
		r.gate.Unlock()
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
	valid := rc == frameOK && n == len(out) && r.voiceAllowed(group) && abiValid(r.tx, token)
	r.gate.Unlock()
	if !valid {
		return false
	}
	deliver(out)
	return true
}

func (r *admission) voiceAllowed(group string) bool {
	return r.mic && !r.interrupted && !r.txExhausted && r.tx != nil &&
		(r.security.warning == 0 || r.security.waitUntil > 0 && ticks() >= r.security.waitUntil) &&
		r.allowed() && r.live.name == group && (r.media == nil || r.media.available())
}

func (r *admission) openVoice(peer, codec string, packet []byte, current func() bool, deliver func(string, []byte, int64)) bool {
	isRED := strings.EqualFold(codec, "audio/red")
	if len(packet) < 31 || len(packet) > 4126 || !isRED && !strings.EqualFold(codec, webrtc.MimeTypeOpus) {
		return false
	}
	// Hand off immediately after the final native receipt check. Neither
	// the output pipe nor the transport may hold up revocation or switch.
	buffer := make([]byte, len(packet)-30)
	defer clear(buffer)
	r.gate.Lock()
	group, plain, until := r.decryptVoice(peer, packet, buffer, isRED, current)
	r.gate.Unlock()
	if plain == nil {
		return false
	}
	deliver(group, plain, until)
	return true
}

func (r *admission) decryptVoice(peer string, packet, plain []byte, isRED bool, current func() bool) (string, []byte, int64) {
	b := r.rx[peer]
	if r.playbackDeadline() <= ticks() || r.interrupted || !r.listen || b == nil || !current() || !abiPermitted(b) {
		return "", nil, 0
	}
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
		return "", nil, 0
	}
	if isRED {
		var err error
		plain, err = red.ExtractPrimaryEncoding(plain)
		if err != nil {
			return "", nil, 0
		}
	}
	until := r.playbackDeadline()
	if len(plain) == 0 || len(plain) > 1275 || !current() || until <= ticks() || !abiValid(b, token) {
		return "", nil, 0
	}
	return r.live.name, plain, min(until, ticks()+160)
}
