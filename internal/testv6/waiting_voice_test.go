package testv6

import (
	"bytes"
	"context"
	"fmt"
	"runtime"
	"sync/atomic"
	"testing"
	"time"
)

func (p *occupant) switches() byte {
	if p.audio != 0 {
		return p.audio
	}
	return 4 // The protocol probe sends and listens.
}

// Like independent clients, do not serialize the first media permits of
// continuous senders behind a different endpoint's HTTP round trip.
func grantVoiceRound(ctx context.Context, callers []*occupant, round string) []<-chan error {
	results := make([]<-chan error, len(callers))
	for i, p := range callers {
		done := make(chan error, 1)
		results[i] = done
		go func() {
			start, _, lease, _, err := p.renew(ctx, round)
			if err == nil && (!lease.valid(p, round) || time.Since(start) >= time.Duration(lease.TTL)*time.Millisecond) {
				err = fmt.Errorf("invalid or expired first voice permit for caller %d", i)
			}
			done <- err
		}()
	}
	return results
}

// Pausing one local caller must not prevent another from obtaining its
// own grant. Both responses go through the gateway and the native core.
func TestIndependentVoicePermits(t *testing.T) {
	ps := enrollRoom(t, startGateway(t), 2)
	for _, p := range ps {
		p.audio = 4
	}
	round, _ := admitInTurn(t, ps)
	first, second := ps[0], ps[1]
	before := second.permitUntil
	// Separate the two starts even on hosts where multiple local round
	// trips can complete within the same monotonic clock tick.
	for !time.Now().After(before.Add(-3 * time.Second)) {
		time.Sleep(time.Millisecond)
	}
	first.permitMu.Lock()
	done := grantVoiceRound(t.Context(), ps, round)
	select {
	case err := <-done[1]:
		first.permitMu.Unlock()
		check(t, <-done[0])
		check(t, err)
	case <-time.After(time.Second):
		first.permitMu.Unlock()
		<-done[0]
		<-done[1]
		t.Fatal("first caller stalled another caller's grant")
	}
	if !second.permitUntil.After(before) {
		t.Fatal("independent renewal did not advance the deadline")
	}
}

type waitingVoice struct {
	// Even between rotations, odd from the last confirmation until all
	// endpoints have activated. Ordinary HTTP renewals are steady voice.
	switching atomic.Int32
	stop      func()
}

func (v *waitingVoice) switchRound(x *confirmation, stop func()) {
	x.confirm(func() {
		stop()
		v.switching.Add(1)
	})
	x.rotate(nil, false, func() { v.switching.Add(1) })
	x.probe()
}

// Open the test codecs before the first three-second grants. Each decoder
// must reject a standard silent Opus packet as evidence of the marker.
func prepareWaitingVoice(t *testing.T, abc []*occupant) {
	t.Helper()
	if runtime.GOOS != "darwin" {
		return
	}
	start := time.Now()
	for _, p := range abc {
		p.c.OK(103)
		for i := range abc {
			p.c.Reject(104, []byte{byte(i)}, []byte{0xf8, 0xff, 0xfe})
		}
	}
	t.Logf("test codec setup before admission %s", time.Since(start))
}

// Deliver each authenticated frame directly to both peers. Operations 101
// and 102 rebind per frame. On macOS also encode a synthetic tone (103) and
// require the marker in the decoded PCM of each independent direction (104).
func startWaitingVoice(t *testing.T, abc []*occupant) *waitingVoice {
	t.Helper()
	const decode = runtime.GOOS == "darwin"
	type path struct {
		last                time.Time
		maxGap              time.Duration
		gapEnd              time.Duration
		gapPhase            int32
		frames              [3]int
		send, receive, gaps int
	}
	var paths [3][3]path
	cancel, done := make(chan struct{}), make(chan struct{})
	v := &waitingVoice{}
	start := time.Now()
	lastTick := start
	var longestIdle, idleEnd, longestWork, workEnd time.Duration
	tick := func() error {
		// Separate a late driver wake-up from time spent encoding, moving
		// and opening frames. Both still count against the decoded gap.
		began := time.Now()
		if idle := began.Sub(lastTick); idle > longestIdle {
			longestIdle, idleEnd = idle, began.Sub(start)
		}
		defer func() {
			lastTick = time.Now()
			if work := lastTick.Sub(began); work > longestWork {
				longestWork, workEnd = work, lastTick.Sub(start)
			}
		}()
		for i, sender := range abc {
			plain := []byte{0xf8, 0xff, 0xfe}
			if decode {
				var ok bool
				var err error
				plain, ok, err = sender.c.exchange(103)
				if !ok || err != nil || len(plain) == 0 {
					return fmt.Errorf("tone encoding failed (%v)", err)
				}
			}
			phase := v.switching.Load()
			wire, sent, err := sender.c.exchange(101, sender.raw, plain)
			if err != nil {
				return err
			}
			for j, receiver := range abc {
				if i == j {
					continue
				}
				p := &paths[i][j]
				var opened []byte
				var received bool
				if sent {
					opened, received, err = receiver.c.exchange(102, sender.raw, wire)
					if err != nil {
						return err
					}
				}
				if !received {
					if phase%2 == 0 && phase == v.switching.Load() {
						return fmt.Errorf("voice %d→%d denied outside cutover (sent %t, last frame %s ago)", i, j, sent, time.Since(p.last))
					}
					if sent {
						p.receive++
					} else {
						p.send++
					}
					continue
				}
				if !bytes.Equal(opened, plain) {
					return fmt.Errorf("voice %d→%d payload mismatch", i, j)
				}
				if decode {
					if _, ok, err := receiver.c.exchange(104, []byte{byte(i)}, opened); !ok || err != nil {
						return fmt.Errorf("voice %d→%d missing decoded tone (%v)", i, j, err)
					}
				}
				now := time.Now()
				if !p.last.IsZero() {
					gap := now.Sub(p.last)
					if gap > p.maxGap {
						p.maxGap, p.gapEnd, p.gapPhase = gap, now.Sub(start), phase
					}
					if gap >= 100*time.Millisecond {
						p.gaps++
					}
				}
				p.last = now
				if phase%2 == 0 && phase == v.switching.Load() {
					p.frames[phase/2]++
				}
			}
		}
		return nil
	}
	check(t, tick()) // Require a real sample on every path before D reserves.
	go func() {
		defer close(done)
		ticker := time.NewTicker(20 * time.Millisecond)
		defer ticker.Stop()
		for {
			select {
			case <-cancel:
				return
			case <-ticker.C:
				if err := tick(); err != nil {
					t.Error(err)
					return
				}
			}
		}
	}()
	v.stop = func() {
		close(cancel)
		<-done
		complete := !t.Failed()
		end := time.Now()
		t.Logf("longest wait between ticks %s ending at +%s, longest six-path tick %s ending at +%s",
			longestIdle, idleEnd, longestWork, workEnd)
		for i, row := range paths {
			for j, p := range row {
				if i == j {
					continue
				}
				tail := end.Sub(p.last)
				t.Logf("voice %d→%d PCM=%t steady frames=%v switch drops tx/rx=%d/%d max gap=%s ending at +%s phase=%d gaps >=100ms=%d tail=%s",
					i, j, decode, p.frames, p.send, p.receive, p.maxGap, p.gapEnd, p.gapPhase, p.gaps, tail)
				// Include both edges. This local loop also measures driver
				// scheduling and cannot certify a WebRTC playout interval.
				if complete && (p.send != 0 || p.frames[0] == 0 || p.frames[1] == 0 || p.frames[2] == 0 ||
					p.gaps != 0 || tail >= 100*time.Millisecond) {
					t.Errorf("missing or interrupted voice on %d→%d", i, j)
				}
			}
		}
	}
	return v
}
