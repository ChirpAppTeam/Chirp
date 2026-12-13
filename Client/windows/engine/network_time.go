//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"cmp"
	"context"
	"crypto/rand"
	"encoding/binary"
	"net"
	"slices"
	"sync"
	"time"
)

const (
	timeRequired  failure = "NETWORK_TIME_REQUIRED"
	timeTolerance         = 2 * time.Second
	sampleTimeout         = 4 * time.Second
	clockLifetime         = 15 * 60 * 1000
	clockRetry            = 60 * 1000
	clockRefresh          = 10 * 60 * 1000
	clockManual           = 16 * 1000
)

// NTP is only a local sanity check. It never sets the OS clock, changes
// a signed expiry or replaces the monotonic timers used to grant media.
type timeSample struct {
	utc  time.Time
	at   int64
	trip time.Duration
}

func (s timeSample) estimate(now int64) time.Time {
	return s.utc.Add(time.Duration(now-s.at) * time.Millisecond)
}

type clockReading struct {
	status       string
	retry        bool
	offsetTenths int64
}

func (r clockReading) view() obj {
	return obj{"status": r.status, "retry": r.retry, "offsetTenths": r.offsetTenths}
}

type networkClock struct {
	mu                        sync.Mutex
	sample                    timeSample
	started, running, success bool
	last                      int64
	retry                     chan struct{}
}

func newNetworkClock() *networkClock { return &networkClock{retry: make(chan struct{}, 1)} }

func (c *networkClock) readAt(now int64, wall time.Time) clockReading {
	c.mu.Lock()
	defer c.mu.Unlock()
	r := clockReading{status: "checking", retry: c.started && !c.running && now-c.last >= clockManual}
	if s := c.sample; !s.utc.IsZero() && now >= s.at && now-s.at < clockLifetime {
		diff := wall.Sub(s.estimate(now))
		r.status = "ready"
		if diff > timeTolerance || diff < -timeTolerance {
			r.status = "offset"
			r.offsetTenths = int64(diff.Round(time.Second/10) / (time.Second / 10))
		}
	} else if c.started && !c.running {
		r.status = "unavailable"
	}
	return r
}
func (c *networkClock) read() clockReading { return c.readAt(ticks(), time.Now()) }
func (c *networkClock) require() error {
	if c == nil || c.read().status != "ready" {
		return timeRequired
	}
	return nil
}
func (c *networkClock) begin(now int64, manual bool) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	interval := int64(clockRetry)
	if manual {
		interval = clockManual
	} else if c.success {
		interval = clockRefresh
	}
	if c.running || c.started && now-c.last < interval {
		return false
	}
	c.started = true
	c.running = true
	c.last = now
	return true
}
func (c *networkClock) finish(samples []timeSample, now int64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.running = false
	c.success = len(samples) > 0
	// Failed refreshes do not extend or invalidate a previously usable
	// sample. Compare estimates at one instant, independent of reply order.
	if len(samples) == 0 {
		return
	}
	if len(samples) == 2 {
		c.sample = slices.MinFunc(samples, func(a, b timeSample) int { return cmp.Compare(a.trip, b.trip) })
		return
	}
	slices.SortFunc(samples, func(a, b timeSample) int { return a.estimate(now).Compare(b.estimate(now)) })
	c.sample = samples[len(samples)/2]
}
func (c *networkClock) manual() {
	if !c.read().retry {
		return
	}
	select {
	case c.retry <- struct{}{}:
	default:
	}
}
func (c *networkClock) monitor(ctx context.Context, notify eventSink) {
	timer := time.NewTicker(time.Second)
	defer timer.Stop()
	var previous clockReading
	publish := func() {
		if reading := c.read(); reading != previous && ctx.Err() == nil {
			previous = reading
			notify("clock", reading.view())
		}
	}
	manual := false
	for ctx.Err() == nil {
		if c.begin(ticks(), manual) {
			publish()
			samples := queryTime(ctx)
			c.finish(samples, ticks())
		}
		publish()
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
			manual = false
		case <-c.retry:
			manual = true
		}
	}
}
func queryTime(ctx context.Context) []timeSample {
	ctx, cancel := context.WithTimeout(ctx, sampleTimeout)
	defer cancel()
	servers := [...]string{"time.windows.com", "ntp.aliyun.com", "time.cloudflare.com"}
	replies := make(chan timeSample, len(servers))
	for _, host := range servers {
		go func() { replies <- measureTime(ctx, net.JoinHostPort(host, "123")) }()
	}
	var samples []timeSample
	for range servers {
		select {
		case s := <-replies:
			if !s.utc.IsZero() {
				samples = append(samples, s)
			}
		case <-ctx.Done():
			return samples
		}
	}
	return samples
}
func measureTime(ctx context.Context, addr string) timeSample {
	var d net.Dialer
	conn, err := d.DialContext(ctx, "udp", addr)
	if err != nil {
		return timeSample{}
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	if conn.SetDeadline(time.Now().Add(sampleTimeout)) != nil {
		return timeSample{}
	}
	var request [48]byte
	request[0] = 0x23
	for binary.BigEndian.Uint64(request[40:]) == 0 {
		rand.Read(request[40:])
	}
	var reply [512]byte
	start := time.Now()
	if n, err := conn.Write(request[:]); err != nil || n != len(request) {
		return timeSample{}
	}
	n, err := conn.Read(reply[:])
	trip, now := time.Since(start), ticks()
	if err != nil || ctx.Err() != nil {
		return timeSample{}
	}
	utc := estimateUTC(reply[:n], request[40:], trip)
	return timeSample{utc, now, trip}
}
func estimateUTC(b, nonce []byte, trip time.Duration) time.Time {
	if len(b) < 48 || b[0]&7 != 4 || (b[0]>>3)&7 < 3 || (b[0]>>3)&7 > 4 || b[0]>>6 == 3 ||
		b[1] == 0 || b[1] > 15 || len(nonce) != 8 || !bytes.Equal(b[24:32], nonce) || trip < 0 || trip > sampleTimeout {
		return time.Time{}
	}
	stamp := func(raw []byte) time.Time {
		if binary.BigEndian.Uint64(raw) == 0 {
			return time.Time{}
		}
		// Unfold the 2036 rollover into 1970–2106 without consulting
		// the wall clock being checked.
		sec := binary.BigEndian.Uint32(raw) - uint32(2208988800)
		ns := (int64(binary.BigEndian.Uint32(raw[4:])) * 1_000_000_000) >> 32
		return time.Unix(int64(sec), ns).UTC()
	}
	received, sent := stamp(b[32:]), stamp(b[40:])
	if received.IsZero() || sent.IsZero() || sent.Before(received) || sent.Sub(received) > trip {
		return time.Time{}
	}
	return sent.Add((trip - sent.Sub(received)) / 2)
}
