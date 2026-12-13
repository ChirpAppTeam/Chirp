//go:build windows || (darwin && cgo && chirp_native)

package main

import "time"

// Aggregates only. All counters are protected by admission.gate and reset
// across a change of consent or a clear, even between two sampling ticks.
type voiceDiagnostics struct {
	nativeEpoch, epoch uint64
	voiceMeasurements
}
type voiceMeasurements struct {
	frames, oversize uint64
	total, longest   int64
}

func (d *voiceDiagnostics) forEpoch(g uint64) *voiceMeasurements {
	if d.epoch != g {
		d.epoch = g
		d.voiceMeasurements = voiceMeasurements{}
	}
	return &d.voiceMeasurements
}
func (m *voiceMeasurements) measure(elapsed time.Duration) {
	m.frames++
	m.total += elapsed.Nanoseconds()
	m.longest = max(m.longest, elapsed.Nanoseconds())
}
func (r *admission) logVoice() {
	log := r.l.t.log
	if log == nil {
		return
	}
	timer := time.NewTicker(5 * time.Second)
	defer timer.Stop()
	for {
		select {
		case <-r.ctx.Done():
			r.flushVoiceDiagnostics(log)
			return
		case <-timer.C:
			r.flushVoiceDiagnostics(log)
		}
	}
}

func (r *admission) flushVoiceDiagnostics(log *clientLog) {
	r.gate.Lock()
	g := log.epoch()
	sample := *r.diagnostics.forEpoch(g)
	r.diagnostics.voiceMeasurements = voiceMeasurements{}
	var drops uint64
	if r.voice != nil {
		drops = abiDrops(r.voice, g != 0)
		if r.diagnostics.nativeEpoch != g {
			drops = 0
		}
		r.diagnostics.nativeEpoch = g
	}
	r.gate.Unlock()
	if g == 0 {
		return
	}
	if sample.frames > 0 {
		log.record(g, logEntry{op: logOp{"crypto", "voiceDecrypt"}, details: obj{
			"frames": sample.frames, "total_ns": sample.total, "max_ns": sample.longest,
		}})
	}
	if sample.oversize > 0 {
		log.record(g, logEntry{op: logOp{"crypto", "voicePayloadTooLarge"}, details: obj{"count": sample.oversize}})
	}
	if drops > 0 {
		log.record(g, logEntry{op: logOp{"crypto", "voiceDropsWhileStaged"}, details: obj{"count": drops}})
	}
}
