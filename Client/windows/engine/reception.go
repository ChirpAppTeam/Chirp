//go:build windows || (darwin && cgo && chirp_native)

package main

const receptionWindow = 3000

func freshReception(at, now int64) bool {
	return at > 0 && at <= now && now-at < receptionWindow
}

// All reception state, including the generation observed around an
// asynchronous packet handoff, is protected by rtc.mu.
func (a *reception) reset(group string) {
	a.generation++
	a.group = group
	a.sampled, a.measured, a.verified, a.rejectedAt, a.blockedSince = 0, 0, 0, 0, 0
	a.packets, a.rejected = 0, 0
	a.loss, a.jitter, a.rtt = nil, nil, nil
}
func (a *reception) observe(group string, now int64) {
	if a.group != group || !freshReception(a.sampled, now) {
		a.reset(group)
	}
	a.sampled = now
}
func (a *reception) record(ok bool, at int64) {
	a.packets++
	if ok {
		a.verified, a.rejectedAt, a.blockedSince = at, 0, 0
	} else {
		a.rejected++
		a.rejectedAt = at
	}
}
func (a *reception) checkDelay(now int64, muted bool) {
	// Silence is expected on an established track. A single rejected
	// packet must not turn into a permanent warning during the next pause.
	if a.group == "" || muted || a.retry || a.track != nil && (!freshReception(a.rejectedAt, now) || freshReception(a.verified, now)) {
		a.blockedSince = 0
	} else if a.blockedSince == 0 {
		a.blockedSince = now
	}
}
func (a *reception) delayed(now int64) bool {
	return a.blockedSince > 0 && now-a.blockedSince >= receptionWindow &&
		freshReception(a.sampled, now) && !a.retry && a.publication != nil && !a.publication.IsMuted() &&
		(a.track == nil || freshReception(a.rejectedAt, now) && !freshReception(a.verified, now))
}

func (m *rtc) resetReception() {
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, a := range m.slots {
		a.reset("")
	}
}

func (m *rtc) retry(entry, group, track string) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	a := m.slots[entry]
	if a == nil || a.alias == m.local || group == "" || group != a.group || !a.delayed(ticks()) || track != a.publication.SID() {
		return changed
	}
	a.retry = true
	a.reset("")
	m.touched()
	return nil
}

func (m *rtc) diagnostic(entry, group string) obj {
	m.mu.Lock()
	defer m.mu.Unlock()
	a := m.slots[entry]
	now := ticks()
	if a == nil || group == "" || a.group != group || a.retry || !freshReception(a.sampled, now) {
		return nil
	}
	v := obj{"group": group, "sampledAt": a.sampled, "quality": a.quality, "published": a.publication != nil,
		"subscribed": a.track != nil, "packets": a.packets, "rejected": a.rejected, "verifiedAt": a.verified,
		"verified": freshReception(a.verified, now), "delayed": a.delayed(now)}
	if a.publication != nil {
		v["track"] = a.publication.SID()
		v["muted"] = a.publication.IsMuted()
	}
	if freshReception(a.measured, now) {
		v["measuredAt"], v["lost"], v["jitter"], v["rtt"] = a.measured, a.loss, a.jitter, a.rtt
	}
	return v
}
