//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"context"
	"math"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"github.com/go-logr/logr"
	"github.com/livekit/protocol/codecs"
	"github.com/livekit/protocol/livekit"
	protolog "github.com/livekit/protocol/logger"
	lk "github.com/livekit/server-sdk-go/v2"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
	"golang.org/x/net/http2"
)

var silentSDK = sync.OnceFunc(func() { lk.SetLogger(protolog.LogRLogger(logr.Discard())) })

type microphone struct {
	pub   *lk.LocalTrackPublication
	track *lk.LocalTrack
}
type rtc struct {
	wake  chan struct{}
	mic   atomic.Pointer[microphone]
	muted atomic.Bool
	// The admission owns the join and refresh loop. Only that loop starts
	// readers. Room callbacks just wake it, including re-publications.
	s             *signal
	room          *lk.Room
	workers       sync.WaitGroup
	mu            sync.Mutex
	local, entry  string
	retired       []*lk.RemoteTrackPublication
	slots         map[string]*reception
	readers       map[*webrtc.TrackRemote]bool
	trackSequence uint64
}
type reception struct {
	trackGeneration                uint64 // stable across diagnostic resets and key rotations
	alias                          string
	publication                    *lk.RemoteTrackPublication
	track                          *webrtc.TrackRemote
	requested, again, blockedSince int64
	retry                          bool
	// Statistics are local and tied to a publication, track and round.
	group, quality                          string
	sampled, measured, verified, rejectedAt int64
	generation                              uint64
	packets, rejected                       uint64
	loss                                    *int32
	jitter, rtt                             *float64
}

func newRTC() *rtc {
	m := &rtc{wake: make(chan struct{}, 1), slots: map[string]*reception{}, readers: map[*webrtc.TrackRemote]bool{}}
	m.muted.Store(true)
	return m
}
func (m *rtc) touched() {
	select {
	case m.wake <- struct{}{}:
	default:
	}
}
func (m *rtc) mute(v bool) { m.muted.Store(v); m.touched() }
func (m *rtc) available() bool {
	mic := m.mic.Load()
	if mic == nil || !mic.track.IsBound() {
		return false
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	assigned := m.slots[m.entry]
	return assigned != nil && m.local != "" && m.local == assigned.alias
}
func (m *rtc) trackID(entry, alias string) uint64 {
	m.mu.Lock()
	defer m.mu.Unlock()
	a := m.slots[entry]
	if a == nil || a.alias != alias || a.track == nil || a.retry {
		return 0
	}
	return a.trackGeneration
}
func (m *rtc) roster(members []store.Place) {
	m.mu.Lock()
	next := map[string]*reception{}
	for _, p := range members {
		if p.Alias == "" {
			continue
		}
		slot := m.slots[p.Entry]
		if slot == nil || slot.alias != p.Alias {
			slot = &reception{alias: p.Alias}
		}
		next[p.Entry] = slot
	}
	// Stop consuming removed publications immediately, even while the SFU
	// is still publishing a stale participant list. Send the unsubscribe
	// outside the room actor and the roster mutex.
	for entry, slot := range m.slots {
		if next[entry] != slot && slot.publication != nil {
			m.retired = append(m.retired, slot.publication)
		}
	}
	m.slots = next
	m.mu.Unlock()
	m.touched()
}
func (m *rtc) start(ctx context.Context, r *admission) error {
	return m.run(ctx, r, r.l.t.h2)
}

// Signalling is pinned to this already-established HTTP/2 connection.
func (m *rtc) run(ctx context.Context, r *admission, conn *http2.ClientConn) error {
	silentSDK()
	cb := lk.NewRoomCallback()
	ended := func() { r.stop(mediaFailure) }
	cb.OnReconnecting = ended
	cb.OnDisconnected = ended
	cb.OnLocalTrackUnpublished = func(*lk.LocalTrackPublication, *lk.LocalParticipant) { ended() }
	cb.OnParticipantDisconnected = func(*lk.RemoteParticipant) { m.touched() }
	cb.OnTrackPublished = func(*lk.RemoteTrackPublication, *lk.RemoteParticipant) { m.touched() }
	cb.OnTrackUnpublished = cb.OnTrackPublished
	cb.OnTrackSubscribed = func(*webrtc.TrackRemote, *lk.RemoteTrackPublication, *lk.RemoteParticipant) { m.touched() }
	cb.OnTrackUnsubscribed = cb.OnTrackSubscribed
	cb.OnTrackSubscriptionFailed = func(string, *lk.RemoteParticipant) { m.touched() }
	cb.OnConnectionQualityChanged = func(info *livekit.ConnectionQualityInfo, p lk.Participant) {
		alias := p.Identity()
		m.mu.Lock()
		for _, a := range m.slots {
			if a.alias == alias {
				a.quality = info.GetQuality().String()
			}
		}
		m.mu.Unlock()
	}
	m.room = lk.NewRoom(cb)
	sdk, ok := any(m.room).(admittedSDK)
	if !ok {
		return mediaFailure
	}
	m.s = newSignal(r, conn)
	m.s.handler = sdk.ChirpTransport(ctx, m.s, ended)
	if e := m.room.JoinWithContextAndToken(ctx, "wss://admitted.invalid", "admitted",
		lk.WithSinglePeerConnection(), lk.WithAutoSubscribe(false), lk.WithDisableRegionDiscovery(), lk.WithDisableTURN(), lk.WithConnectTimeout(10*time.Second)); e != nil {
		return mediaFailure
	}
	local := m.room.LocalParticipant
	pc := local.GetPublisherPeerConnection()
	if pc == nil || local.GetSubscriberPeerConnection() != nil || m.room.Name() != r.room || key(local.Identity()) == nil || ctx.Err() != nil {
		return mediaFailure
	}
	m.mu.Lock()
	m.local, m.entry = local.Identity(), r.entry
	m.mu.Unlock()
	track, e := lk.NewLocalTrack(codecs.OpusCodecParameters.RTPCodecCapability)
	if e != nil {
		return mediaFailure
	}
	// The SFU can acknowledge AddTrack before the SDP exchange finishes.
	// Register first so a fast answer cannot race the wait for the sender.
	bound := make(chan struct{})
	track.OnBind(sync.OnceFunc(func() { close(bound) }))
	pub, e := local.PublishTrack(track, &lk.TrackPublicationOptions{Name: "Microphone", Source: livekit.TrackSource_MICROPHONE, Encryption: livekit.Encryption_GCM})
	if e != nil || !microphoneInfo(pub.TrackInfo()) {
		return mediaFailure
	}
	pub.SetMuted(true)
	select {
	case <-ctx.Done():
		return nil
	case <-time.After(10 * time.Second):
		return failure("MEDIA_NEGOTIATION_TIMEOUT")
	case <-bound:
	}
	mic := &microphone{pub: pub, track: track}
	m.mic.Store(mic)
	defer m.mic.Store(nil)
	sample := time.NewTicker(time.Second)
	defer sample.Stop()
	var current string
	for ctx.Err() == nil {
		r.gate.Lock()
		group := ""
		send := r.allowed()
		if send || r.playbackDeadline() > ticks() {
			group = r.live.name
		}
		listen := group != "" && r.listen && !r.interrupted
		muted := !send || !m.available() || m.muted.Load() || !r.mic || r.interrupted || r.txExhausted
		r.gate.Unlock()
		if pub.IsMuted() != muted {
			pub.SetMuted(muted)
		}
		if e = m.subscribe(r, group, listen); e != nil {
			return e
		}
		// Rotation itself is published atomically by the actor.
		if current == "" && group != "" {
			r.requestView()
		}
		current = group
		select {
		case <-ctx.Done():
			return nil
		case <-m.wake:
		case <-sample.C:
			m.sample(pc)
		}
	}
	return nil
}

func microphoneInfo(t *livekit.TrackInfo) bool {
	return t != nil && t.Sid != "" && t.Type == livekit.TrackType_AUDIO && t.Source == livekit.TrackSource_MICROPHONE && t.Encryption == livekit.Encryption_GCM
}
func (m *rtc) send(r *admission, group string, packet []byte, level uint8) {
	mic := m.mic.Load()
	if mic == nil || m.muted.Load() || level > 127 || !m.available() || mic.pub.IsMuted() {
		return
	}
	r.sealVoice(group, packet, func(out []byte) {
		if m.mic.Load() == mic && !m.muted.Load() && !mic.pub.IsMuted() && m.available() {
			r.gate.Lock()
			send := r.voiceAllowed(group) && abiPermitted(r.tx)
			r.gate.Unlock()
			if send {
				_ = mic.track.WriteSample(media.Sample{Data: out, Duration: 20 * time.Millisecond}, &lk.SampleWriteOptions{AudioLevel: &level})
			}
		}
	})
}
func (m *rtc) close() {
	if m.s != nil {
		m.s.Close()
	}
	if m.room != nil {
		m.room.Disconnect()
	}
	if m.s != nil {
		m.s.workers.Wait()
	}
	m.workers.Wait()
}

func (m *rtc) subscribe(r *admission, group string, listen bool) error {
	// Discover existing tracks as well as publications and aliases which arrived
	// in either order. Ambiguous tracks never occupy the sole microphone slot.
	pubs := map[string]*lk.RemoteTrackPublication{}
	for _, remote := range m.room.GetRemoteParticipants() {
		alias := remote.Identity()
		for _, p := range remote.TrackPublications() {
			pub, ok := p.(*lk.RemoteTrackPublication)
			if !ok || !microphoneInfo(pub.TrackInfo()) {
				continue
			}
			if _, exists := pubs[alias]; exists {
				pubs[alias] = nil
			} else {
				pubs[alias] = pub
			}
		}
	}
	type request struct {
		pub     *lk.RemoteTrackPublication
		enabled bool
	}
	var send []request
	m.mu.Lock()
	now := ticks()
	for _, pub := range m.retired {
		send = append(send, request{pub, false})
	}
	m.retired = nil
	// LiveKit may publish a remote track before the ordered roster contains
	// this client's alias. A reader started in that window exits immediately
	// and would otherwise prevent the same track from ever being handled.
	self := m.slots[r.entry]
	if self != nil && self.alias != m.local {
		m.mu.Unlock()
		return changed
	}
	for entry, a := range m.slots {
		if entry == r.entry {
			continue
		}
		if a.alias == m.local {
			m.mu.Unlock()
			return changed
		}
		var pub *lk.RemoteTrackPublication
		if self != nil {
			pub = pubs[a.alias]
		}
		if a.publication != pub || a.retry {
			if a.publication != nil {
				send = append(send, request{a.publication, false})
			}
			next := &reception{alias: a.alias, publication: pub, quality: a.quality}
			if a.retry {
				// Retire the old reader before a quick resubscribe returns
				// the very same TrackRemote object.
				if a.track != nil {
					_ = a.track.SetReadDeadline(time.Now())
				}
				next.again = now + 500
			}
			m.slots[entry] = next
			a = next
		}
		sampleGroup := group
		if !listen {
			sampleGroup = ""
		}
		a.observe(sampleGroup, now)
		if pub == nil || now < a.again {
			continue
		}
		track := pub.TrackRemote()
		if a.requested == 0 || track == nil && now-a.requested >= 5000 {
			send = append(send, request{pub, true})
			a.requested = now
		}
		if track != a.track {
			// A fast unsubscribe/subscribe may reuse a TrackRemote. Hand off
			// only when its previous reader is completely out of ReadRTP.
			if m.readers[track] {
				continue
			}
			a.track = track
			a.reset(sampleGroup)
			a.sampled = now
			if track != nil && track.Kind() == webrtc.RTPCodecTypeAudio {
				m.trackSequence++
				a.trackGeneration = m.trackSequence
				m.readers[track] = true
				owner := a
				m.workers.Go(func() { m.read(r, entry, owner, pub, track) })
			}
		}
		a.checkDelay(now, pub.IsMuted())
	}
	m.mu.Unlock()
	for _, v := range send {
		// A failed request for one remote microphone must not disconnect
		// the remaining participants. An absent track is retried by the
		// monitor. A closed signal stream independently stops the call.
		_ = v.pub.SetSubscribed(v.enabled)
	}
	return nil
}

func (m *rtc) read(r *admission, entry string, a *reception, pub *lk.RemoteTrackPublication, track *webrtc.TrackRemote) {
	defer func() {
		m.mu.Lock()
		delete(m.readers, track)
		if a.track == track {
			a.track = nil
		}
		m.mu.Unlock()
		m.touched()
	}()
	current := func() bool {
		m.mu.Lock()
		self := m.slots[m.entry]
		valid := self != nil && self.alias == m.local && m.slots[entry] == a && a.track == track && !a.retry
		m.mu.Unlock()
		return valid && pub.TrackRemote() == track && microphoneInfo(pub.TrackInfo())
	}
	for r.ctx.Err() == nil && current() {
		_ = track.SetReadDeadline(time.Now().Add(time.Second))
		pkt, _, e := track.ReadRTP()
		if e != nil {
			if timeout, ok := e.(net.Error); ok && timeout.Timeout() {
				continue
			}
			m.mu.Lock()
			if a.track == track && m.slots[entry] == a {
				a.track = nil
				a.retry = true
			}
			m.mu.Unlock()
			return
		}
		if pub.IsMuted() {
			continue
		}
		m.mu.Lock()
		generation, trackID := a.generation, a.trackGeneration
		m.mu.Unlock()
		verifiedGroup := ""
		ok := r.openVoice(entry, track.Codec().MimeType, pkt.Payload, current, func(d voiceDelivery, plain []byte) {
			verifiedGroup = d.group
			r.deliverAudio(entry, trackID, d, current, func() {
				r.notify("audio", obj{"entry": r.entry, "peer": entry, "group": d.source, "deliveryGroup": d.group,
					"deliveryGeneration": d.generation, "leaseRevision": d.revision, "deadline": d.until, "packet": plain,
					"trackGeneration": trackID, "rtpSequence": pkt.SequenceNumber, "rtpTimestamp": pkt.Timestamp})
			})
		})
		m.mu.Lock()
		if a.track == track && m.slots[entry] == a && !a.retry && generation == a.generation &&
			a.group != "" && (!ok || verifiedGroup == a.group) {
			a.record(ok, ticks())
		}
		m.mu.Unlock()
	}
}

func metric(n float64) *float64 {
	if math.IsNaN(n) || math.IsInf(n, 0) || n < 0 {
		return nil
	}
	return &n
}
func (m *rtc) sample(pc *webrtc.PeerConnection) {
	stats := pc.GetStats()
	var rtt *float64
	if s := pc.SCTP(); s != nil && s.Transport() != nil && s.Transport().ICETransport() != nil {
		if pair, ok := s.Transport().ICETransport().GetSelectedCandidatePairStats(); ok && pair.ResponsesReceived > 0 {
			rtt = metric(pair.CurrentRoundTripTime * 1000)
		}
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, a := range m.slots {
		a.measured = ticks()
		a.rtt = rtt
		a.loss, a.jitter = nil, nil
		if a.track == nil {
			continue
		}
		for _, v := range stats {
			if s, ok := v.(webrtc.InboundRTPStreamStats); ok && s.Kind == "audio" && s.SSRC == a.track.SSRC() && s.PacketsReceived != 0 {
				if s.PacketsLost >= 0 {
					a.loss = &s.PacketsLost
				}
				a.jitter = metric(s.Jitter * 1000)
			}
		}
	}
}
