//go:build voice_soak

package testv6

import (
	"bytes"
	"flag"
	"fmt"
	"slices"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
)

var voiceSoakSample = flag.Bool("voice-soak-sample", false, "run two real rotations per load room instead of the full soak")

func soakRounds(t *testing.T, full int) int {
	t.Helper()
	if *voiceSoakSample {
		t.Logf("short sample: 2 of %d scheduled rotations per room", full)
		return 2
	}
	return full
}

// Keep the same callers, file transfers and two real rotations in both
// runs. Run sequentially so one measurement never loads the other. The
// ordinary waiting test separately exercises a second, changing request.
func TestWaitingVoiceControl(t *testing.T) {
	for _, name := range []string{"empty", "waiting"} {
		t.Run(name, func(t *testing.T) {
			f := startGateway(t)
			ps := enrollRoom(t, f, 4)
			abc, d := ps[:3:3], ps[3]
			for i, p := range abc {
				p.audio = 4
				for _, peer := range abc[i+1:] {
					sas(t, p, peer)
				}
			}
			prepareWaitingVoice(t, abc)
			round, _ := admitInTurn(t, abc)
			a := abc[0]
			stop := refreshPermits(t, abc, round, 50)
			defer func() { stop() }()
			voice := startWaitingVoice(t, abc)
			defer voice.stop()
			if name == "waiting" {
				subscribeWaiting(t, d, "")
				st := a.state()
				var answers []group.ReportResult
				for _, p := range abc {
					p.post("/room/group/report", roomReport(st, p, d, eligibilityResult(d, 1, "eligible")), 200)
					answers = append(answers, eligibilityResult(p, 1, "unavailable"))
				}
				d.post("/room/group/report", roomReport(st, d, d, answers...), 200)
			}
			t.Log("three callers ready for load comparison")
			for n := 1; n <= 2; n++ {
				id := fmt.Sprintf("%032x", n)
				chat(t, abc, round, n-1, []byte("three callers"), false)
				_, descriptor, finish := startFile(t, f, abc, a, round, id)
				until := time.Now().Add(55 * time.Second)
				st := a.state()
				for st.Candidate == "" && time.Now().Before(until) {
					time.Sleep(500 * time.Millisecond)
					st = a.state()
				}
				if st.Active != round || len(st.Members) != 3 || st.CandidateKind != "rotate" || st.Base != round {
					t.Fatal("missing scheduled rotation for the three callers")
				}
				if name == "waiting" {
					requireWaitingOnly(t, d, round, id)
					if len(st.Waiting) != 1 || st.Waiting[0].Entry != d.entry || st.Waiting[0].Status != "checking" {
						t.Fatal("lost the original request awaiting authorization")
					}
				} else if len(st.Waiting) != 0 {
					t.Fatal("unexpected reservation in the control")
				}
				offerRound(t, abc, st, 0)
				x := newConfirmation(t, abc, st, buildReady(t, abc, st.Candidate))
				voice.switchRound(x, stop)
				round = st.Candidate
				checkReportRows(t, abc, round, []uint64{1, 1, 1})
				rejectOldContent(abc, a, st.Base, round, descriptor)
				minimum := 50
				if n == 2 {
					minimum = 5
				}
				stop = refreshPermits(t, abc, round, minimum)
				finish()
			}
			id := fmt.Sprintf("%032x", 3)
			_, _, finish := startFile(t, f, abc, abc[2], round, id)
			finish()
			if name == "waiting" {
				requireWaitingOnly(t, d, round, id)
				d.room("leave", 200)
				requireReleased(t, d)
			}
			chat(t, abc, round, 0, []byte("after release"), false)
			// After the four quick requests check steady one-second
			// exchanges and deadlines over the same interval in both cases.
			time.Sleep(6 * time.Second)
		})
	}
}

// Wall-clock test. Run separately from the regular suite with -timeout=40m.
// Each local gateway uses its ordinary rotation policy and real native peers.
func TestScheduledVoiceSoak(t *testing.T) {
	rounds := soakRounds(t, 30)
	for _, count := range []int{2, 10} {
		t.Run(fmt.Sprint(count), func(t *testing.T) {
			t.Parallel()
			ps := enrollRoom(t, startGateway(t), count)
			for i, p := range ps {
				for _, other := range ps[i+1:] {
					sas(t, p, other)
				}
			}
			round, hash := admitInTurn(t, ps)
			revisions := slices.Repeat([]uint64{1}, len(ps))
			last := time.Now()
			for n := 1; n <= rounds; n++ {
				next, digest := establish(t, ps, round, 0)
				checkReportRows(t, ps, next, revisions)
				now := time.Now()
				info := permit(t, ps[0], next).Rotation
				if next == round || bytes.Equal(digest, hash) || info.Number != n+1 || info.Reason != "scheduled_rotation" ||
					now.Sub(last) < 59*time.Second || now.Sub(last) > 64*time.Second {
					t.Fatalf("unexpected switch %d after %s", n, now.Sub(last))
				}
				t.Logf("%d members, scheduled switch %d after %s", count, n, now.Sub(last))
				last, round, hash = now, next, digest
			}
		})
	}
}

// Run with -parallel=5 to measure 30 scheduled rotations under concurrent
// load. Each room keeps its previous permits alive until the last acceptance.
func TestNineMemberRotationBudget(t *testing.T) {
	rounds := soakRounds(t, 6)
	for room := 1; room <= 5; room++ {
		t.Run(fmt.Sprintf("room%d", room), func(t *testing.T) {
			// Each gateway links the same Cargo archive. Finish linking before
			// the next subtest can republish it. No callers have joined yet.
			gateway := startGateway(t)
			t.Parallel()
			peers := enrollRoom(t, gateway, 9)
			round := joinVerifiedCallers(t, peers)
			for rotation := 1; rotation <= rounds; rotation++ {
				t.Logf("measuring scheduled rotation %d", rotation)
				round, _ = establish(t, peers, round, 0)
				checkReportRows(t, peers, round, slices.Repeat([]uint64{1}, len(peers)))
				if permit(t, peers[0], round).Rotation.Reason != "scheduled_rotation" {
					t.Fatal("expected a same-roster scheduled rotation")
				}
			}
		})
	}
}
