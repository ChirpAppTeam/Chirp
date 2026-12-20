package testv6

import (
	"bytes"
	"cmp"
	"context"
	"encoding/binary"
	"fmt"
	"slices"
	"sync"
	"testing"
	"time"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
)

// Minimum start-to-start intervals. One in-flight request per peer, with
// no barrier between passes. The optional turn channels order only arrivals
// at the relay for reproducible comparisons with the R02 clock model.
var quickGaps = [...]int{100, 200, 300, 0}

type echoSample struct {
	start, end time.Time
	incoming   [][]byte
	audio      []cbor.RawMessage
	trust      [][4]any
}

type echoLink struct {
	rtt, offset int
	turn        [4]chan struct{}
	next        [4]chan struct{}
}

func (p *occupant) quickPermits(ctx context.Context, round string, raw []byte, link echoLink, samples []echoSample) error {
	var earliest time.Time
	half := time.Duration(link.rtt) * time.Millisecond / 2
	for k := range samples {
		time.Sleep(time.Until(earliest))
		s := &samples[k]
		s.start = time.Now()
		earliest = s.start.Add(time.Duration(quickGaps[k]) * time.Millisecond)
		ticket, q, err := p.requestPermit(round, p.switches())
		if err != nil {
			return err
		}
		for j, box := range *q.AudioBoxes {
			if len(box) != 37 || binary.BigEndian.Uint64(box) != uint64(k+1) || binary.BigEndian.Uint64(q.TrustBoxes[j]) != uint64(k+1) {
				return fmt.Errorf("first grant did not start fresh audio and trust sequences")
			}
		}
		time.Sleep(half)
		if link.turn[k] != nil {
			select {
			case <-link.turn[k]:
			case <-ctx.Done():
				return ctx.Err()
			}
		}
		wire, err := p.exchangeHTTP2("/room/group/permit", "", must(enc.Marshal(q)), 200)
		if err != nil {
			return err
		}
		if link.next[k] != nil {
			close(link.next[k])
		}
		time.Sleep(half)
		var lease mediaLease
		if err := cbor.Unmarshal(wire, &lease); err != nil || !lease.valid(p, round) || time.Now().After(p.permitUntil) {
			return fmt.Errorf("invalid or late quick permit")
		}
		s.incoming = lease.TrustBoxes
		for j, box := range lease.Boxes {
			if (box == nil) != (s.incoming[j] == nil) || box != nil && (len(box) != 37 || !bytes.Equal(box[:8], s.incoming[j][:8])) {
				return fmt.Errorf("unexpected ordinary mailbox")
			}
		}
		s.audio, err = p.applyPermit(ticket, lease)
		s.end = time.Now()
		if err != nil {
			return err
		}
		p.permitUntil = s.start.Add(time.Duration(lease.TTL) * time.Millisecond)
		view, err := p.permitCall(73, raw)
		if err != nil {
			return err
		}
		if len(view) != 3 {
			return fmt.Errorf("invalid trust view")
		}
		if err := httprequest.Decode(view[2], &s.trust); err != nil {
			return err
		}
	}
	return nil
}

// Dispatch one endpoint as soon as its own switch is installed. Delayed
// activations still use the original stream timestamp when computing ages.
func (x *confirmation) rotate(links []echoLink, reverse bool, installed func()) {
	t, n := x.t, len(x.ps)
	injected := links != nil
	if !injected {
		links = make([]echoLink, n)
	}
	count := len(quickGaps)
	if n == 1 {
		count = 1
	}
	ctx, cancel := context.WithCancel(t.Context())
	var wg sync.WaitGroup
	defer func() { cancel(); wg.Wait() }()
	samples := make([][]echoSample, n)
	errs := make([]error, n)
	start := time.Now()
	var firstFrame []byte
	for i, p := range x.ps {
		ev := x.decision(i)
		time.Sleep(time.Until(start.Add(time.Duration(links[i].offset) * time.Millisecond)))
		if i > 0 {
			p.c.Reject(102, x.ps[0].raw, firstFrame)
		}
		x.expectContinuous(i, x.activate(i, ev))
		p.c.Reject(56, x.ps[0].raw)
		plain := []byte{248, 1}
		frame := p.c.OK(101, p.raw, plain) // No ordinary permit yet.
		if i == 0 {
			firstFrame = frame
		} else {
			equal(t, plain, p.c.openVoice(x.ps[0].raw, firstFrame, x.raw, 3000))
			p.c.Reject(102, x.ps[0].raw, firstFrame)
		}
		view := p.trustView(x.raw, n)
		if view.Revision != x.state.Revision {
			t.Fatal("wrong initial roster")
		}
		for j, row := range view.Rows {
			if row[0] != x.members[j].revision || row[1] != uint64(x.ps[j].verifiedMask(x.ps)) ||
				i != j && (row[3] != "fresh" || row[2] == uint64(0) || row[2].(uint64) > x.members[i].result.Proof) {
				t.Fatalf("initial trust missing or stale %d->%d", j, i)
			}
		}
		samples[i] = make([]echoSample, count)
		wg.Go(func() {
			errs[i] = p.quickPermits(ctx, x.state.Candidate, x.raw, links[i], samples[i])
			if errs[i] != nil {
				cancel()
			}
		})
	}
	if installed != nil {
		installed()
	}
	wg.Wait()
	for _, err := range errs {
		check(t, err)
	}
	for i, steps := range samples {
		var starts, ends []int64
		for k, s := range steps {
			if len(s.audio) != n-1 || len(s.trust) != n {
				t.Fatal("incomplete permit")
			}
			if k > 0 && (s.start.Before(steps[k-1].end) || s.start.Sub(steps[k-1].start) < time.Duration(quickGaps[k-1])*time.Millisecond) {
				t.Fatal("overlapping or early supplement")
			}
			starts = append(starts, s.start.Sub(start).Milliseconds())
			ends = append(ends, s.end.Sub(start).Milliseconds())
		}
		t.Logf("quick member=%d starts=%v finishes=%v ms", i, starts, ends)
	}
	for i := range samples {
		for j := range samples {
			if i == j {
				continue
			}
			first, pass := x.checkEcho(samples, i, j)
			model := 0
			if injected {
				a, b := min(i, j), max(i, j)
				if reverse {
					a, b = b, a
				}
				c := echoCase{RTT: [2]int{links[a].rtt, links[b].rtt}, Offset: [2]int{links[a].offset, links[b].offset}}
				expected, trace := c.simulate()
				receiver := 0
				if b == i {
					receiver = 1
				}
				model = expected[receiver]
				if !slices.ContainsFunc(trace, func(r [8]int) bool { return r[0] == receiver && r[3] == model && r[4] == pass }) {
					t.Fatalf("direction %d->%d first native echo at pass %d differs from R02", j, i, pass)
				}
			}
			m := x.members[i]
			local := first.Sub(m.activated).Milliseconds()
			t.Logf("echo %d->%d pass=%d model=%d actual=%d local=%d proof=%d grant=%d gap=%d ms", j, i, pass, model,
				first.Sub(start).Milliseconds(), local, m.result.Proof, m.result.Grant, max(0, local-int64(m.result.Proof)))
		}
	}
}

// Infer the echoed challenge independently from the relay's public sequence
// prefixes. A fresh initial row alone cannot count as an ordinary echo.
func (x *confirmation) checkEcho(samples [][]echoSample, i, j int) (time.Time, int) {
	t := x.t
	m := x.members[i]
	until := m.received.Add(time.Second)
	var first time.Time
	var pass int
	for k, s := range samples[i] {
		in := s.incoming[slot(j, i)]
		echo := false
		if in != nil {
			seq := binary.BigEndian.Uint64(in)
			if seq == 0 || seq > uint64(len(samples[j])) {
				t.Fatal("invalid ordinary sequence")
			}
			// The sender could acknowledge only what it had already received
			// on the preceding completed request, before beginning seq.
			echo = seq > 1 && samples[j][seq-2].incoming[slot(i, j)] != nil
		}
		var audio []uint64
		unpackInto(t, s.audio[slot(j, i)], &audio)
		row := s.trust[j]
		left := row[2].(uint64)
		if echo && first.IsZero() {
			first, pass = s.end, k+1
		}
		if !first.IsZero() {
			if len(audio) != 2 || audio[1] <= 1000 || left <= 1000 {
				t.Fatalf("missing regular evidence %d->%d pass %d", j, i, k+1)
			}
		} else {
			if s.end.Before(until) && (len(audio) != 2 || left == 0) {
				t.Fatalf("empty or zero echo cleared initial evidence %d->%d", j, i)
			}
			if left > m.result.Proof || len(audio) == 2 && audio[1] > m.result.Proof {
				t.Fatalf("empty or zero echo renewed initial evidence %d->%d", j, i)
			}
		}
		if row[0] != x.members[j].revision || (left != 0 && (row[3] != "fresh" || row[1] != uint64(x.ps[j].verifiedMask(x.ps)))) ||
			(audio != nil && (len(audio) != 2 || audio[0] != uint64(x.ps[j].switches()) || audio[1] == 0)) {
			t.Fatal("incorrect report after renewal")
		}
	}
	if first.IsZero() {
		t.Fatalf("no qualifying echo %d->%d", j, i)
	}
	return first, pass
}

func orderArrivals(links []echoLink, reverse bool) {
	type arrival struct{ at, i, k int }
	var uploads []arrival
	for i, link := range links {
		at := link.offset
		for k, gap := range quickGaps {
			uploads = append(uploads, arrival{at + link.rtt/2, i, k})
			at += max(link.rtt, gap)
		}
	}
	slices.SortFunc(uploads, func(a, b arrival) int {
		if a.at != b.at {
			return cmp.Compare(a.at, b.at)
		}
		if reverse {
			return cmp.Compare(b.i, a.i)
		}
		return cmp.Compare(a.i, b.i)
	})
	turn := make(chan struct{})
	close(turn)
	for _, u := range uploads {
		links[u.i].turn[u.k] = turn
		turn = make(chan struct{})
		links[u.i].next[u.k] = turn
	}
}

func scheduledConfirmation(t *testing.T, ps []*occupant, old string) *confirmation {
	t.Helper()
	st := ps[0].state()
	deadline := time.Now().Add(55 * time.Second)
	for st.Candidate == "" && time.Now().Before(deadline) {
		time.Sleep(250 * time.Millisecond)
		st = ps[0].state()
	}
	if st.CandidateKind != "rotate" || st.Active != old || st.Base != old || st.VerifyReady || st.RotateChallenges != nil {
		t.Fatal("expected scheduled preparation")
	}
	offerRound(t, ps, st, 0)
	q := group.Request{Round: st.Candidate, Challenge: pattern(0x42, 32)}
	ps[0].action("readies", q, 409)
	digest := buildReady(t, ps, st.Candidate)
	ps[0].action("readies", q, 409)
	return newConfirmation(t, ps, st, digest)
}

// Each measurement starts with a fresh real rotation. No reuse of mailbox
// sequence numbers or echo windows between network profiles.
func TestScheduledRotationEcho(t *testing.T) {
	requireNative(t)
	for _, n := range []int{1, 2, 10} {
		for _, tc := range []struct {
			name            string
			even, odd, skew int
			reverse         bool
		}{
			{"50", 50, 50, 0, false},
			{"150", 150, 150, 0, false},
			{"300", 300, 300, 0, false},
			{"reverse", 300, 300, 0, true},
			{"fast_slow", 50, 300, 0, false},
			{"slow_fast", 300, 50, 0, false},
			{"skew", 300, 300, 200, false},
		} {
			t.Run(fmt.Sprintf("%d/%s", n, tc.name), func(t *testing.T) {
				f := startGateway(t)
				t.Parallel()
				ps := enrollRoom(t, f, n)
				old, _ := admitInTurn(t, ps)
				stop := refreshPermits(t, ps, old, 50)
				defer stop()
				x := scheduledConfirmation(t, ps, old)
				x.confirm(stop)
				links := make([]echoLink, n)
				for i := range links {
					links[i].rtt = tc.even
					if i%2 == 1 {
						links[i].rtt = tc.odd
					}
					if i >= n/2 {
						links[i].offset = tc.skew
					}
				}
				orderArrivals(links, tc.reverse)
				x.rotate(links, tc.reverse, nil)
				x.probe()
			})
			if n == 1 {
				break
			}
		}
	}
}
