//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func TestRotationDisplay(t *testing.T) {
	s := &snapshot{State: &group.State{Members: make([]store.Place, 2), Active: "old"}}
	p := &rotationSample{rotation: rotation{Members: 2, Number: 2, Remaining: 30000}, requested: 100, expires: 3100}
	display := func(at int64, permitted, media bool) obj {
		o := obj{"deadline": int64(0), "ready": false, "mediaReady": false}
		p.display(o, s, at, permitted, media)
		if o["deadline"] != int64(0) || o["ready"] != false || o["mediaReady"] != false {
			t.Fatal("display modified permission")
		}
		return o
	}
	if display(99, true, true)["rotation"] != nil || display(3100, true, true)["rotation"] != nil || display(200, false, true)["rotation"] != nil {
		t.Fatal("stale estimate")
	}
	for _, at := range []int64{170, 2300} {
		if display(at, true, true)["rotationTarget"] != int64(30100) {
			t.Fatal("reset clock on republish")
		}
	}
	s.Candidate = "next"
	s.CandidateKind = "rotate"
	if display(250, true, true)["rotationUpdating"] != true || display(250, true, false)["rotation"] != nil {
		t.Fatal("ordered stream leads")
	}
	p.RotationProgress = &group.RotationProgress{Candidate: "next", Base: "old", CandidateKind: "rotate", TargetCount: 2, Ready: 1}
	if display(250, true, true)["rotation"].(rotation).Ready != 1 {
		t.Fatal("missing progress")
	}
	s.VerifyReady = true
	if display(250, true, true)["rotation"].(rotation).RotationProgress != nil || p.RotationProgress == nil {
		t.Fatal("stale advisory progress")
	}
	s.CandidateKind = "add"
	if display(250, true, true)["rotation"] != nil {
		t.Fatal("wrong addition")
	}
	s.CandidateKind = ""
	s.Candidate = ""
	s.VerifyReady = false
	if display(250, true, true)["rotationUpdating"] != true {
		t.Fatal("permit leads")
	}
	p.historical = true
	s.Active = "next"
	o := display(900, false, true)
	if o["rotationPrevious"] != true || o["switchingKeys"] != true || o["rotationTarget"] != nil || o["rotation"].(rotation).RotationProgress != nil {
		t.Fatal("stale reports in grace")
	}
	if display(900, false, false)["switchingKeys"] != false || display(900, false, false)["rotation"] != nil ||
		display(900, false, true)["rotationReports"] != true || display(3100, false, true)["rotation"] != nil {
		t.Fatal("hid audio interruption or lease expiry")
	}
	s.Members = s.Members[:1]
	if display(900, false, true)["rotation"] != nil {
		t.Fatal("retired roster")
	}
}
