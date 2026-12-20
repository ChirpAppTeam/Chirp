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
	return r.muting.Load() == 0 && r.mic && !r.interrupted && !r.txExhausted && r.tx != nil &&
		(r.security.warning == 0 || r.security.waitUntil > 0 && ticks() >= r.security.waitUntil) &&
		r.allowed() && r.live.name == group && (r.media == nil || r.media.available())
}

type voiceDelivery struct {
	source, group        string
	generation, revision uint64
	until                int64
}

func (r *admission) openVoice(peer, codec string, packet []byte, current func() bool, deliver func(voiceDelivery, []byte)) bool {
	start := ticks()
	isRED := strings.EqualFold(codec, "audio/red")
	if len(packet) < 31 || len(packet) > 4126 || !isRED && !strings.EqualFold(codec, webrtc.MimeTypeOpus) {
		return false
	}
	buffer := make([]byte, len(packet)-30)
	defer clear(buffer)
	r.gate.Lock()
	d, plain := r.decryptVoice(peer, packet, buffer, isRED, current)
	r.gate.Unlock()
	d.until = min(d.until, start+160)
	if plain == nil || !current() || ticks() >= d.until {
		return false
	}
	deliver(d, plain)
	return true
}

func (r *admission) decryptVoice(peer string, packet, plain []byte, isRED bool, current func() bool) (voiceDelivery, []byte) {
	b := r.rx[peer]
	if r.playbackDeadline() <= ticks() || r.interrupted || !r.listen || b == nil || !current() || !abiPermitted(b) {
		return voiceDelivery{}, nil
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
		return voiceDelivery{}, nil
	}
	if isRED {
		var err error
		plain, err = red.ExtractPrimaryEncoding(plain)
		if err != nil {
			return voiceDelivery{}, nil
		}
	}
	if len(plain) == 0 || len(plain) > 1275 || !current() {
		return voiceDelivery{}, nil
	}
	// The receipt is opaque. Only Rust can distinguish a predecessor packet
	// from a current one, including while the first permit is outstanding.
	at := ticks()
	source, left, rc := abiValidSource(b, token)
	if rc == frameInternal {
		r.stop(nativeError)
	}
	if rc != frameOK || left == 0 || left > 3000 {
		return voiceDelivery{}, nil
	}
	group := hx(source[:])
	live, old := r.receiveDeadlines()
	until := live
	if group != r.live.name {
		if group != r.prior || !r.previousDirection(peer) {
			return voiceDelivery{}, nil
		}
		until = old
	}
	until = min(until, at+int64(left))
	if !current() || ticks() >= until {
		return voiceDelivery{}, nil
	}
	return voiceDelivery{group, r.live.name, r.delivery, r.revision, until}, plain
}
