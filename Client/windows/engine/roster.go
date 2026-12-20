//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"math"
	"slices"
	"strings"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func find(list []store.Place, id string) *store.Place {
	for i := range list {
		if list[i].Entry == id {
			return &list[i]
		}
	}
	return nil
}
func samePlace(a, b store.Place) bool {
	return a.Entry == b.Entry && a.Account == b.Account && bytes.Equal(a.Device, b.Device) && (a.Alias == "" || a.Alias == b.Alias)
}
func sameRoster(a, b []store.Place) bool {
	return slices.EqualFunc(a, b, samePlace)
}
func rosterHash(members []store.Place) []byte {
	rows := make([][][]byte, len(members))
	for i, p := range members {
		rows[i] = [][]byte{key(p.Entry), key(p.Account), p.Device}
	}
	return digest(pack(rows))
}
func validateRoster(members []store.Place, waiting []group.WaitingEntry) error {
	if n := len(members) + len(waiting); n < 1 || n > 10 {
		return invalid
	}
	entries, devices, accounts, aliases := map[string]bool{}, map[string]bool{}, map[string]bool{}, map[string]bool{}
	check := func(p store.Place, admitted bool, last string) bool {
		if p.Entry <= last || key(p.Entry) == nil || key(p.Account) == nil || len(p.Device) != 32 || p.Admitted != admitted || entries[p.Entry] || devices[hx(p.Device)] || accounts[p.Account] {
			return false
		}
		if p.Alias != "" {
			if !admitted || aliases[p.Alias] || key(p.Alias) == nil {
				return false
			}
			aliases[p.Alias] = true
		}
		entries[p.Entry] = true
		devices[hx(p.Device)] = true
		accounts[p.Account] = true
		return true
	}
	last := ""
	for _, p := range members {
		if !check(p, true, last) {
			return invalid
		}
		last = p.Entry
	}
	last = ""
	for _, p := range waiting {
		if !check(p.Place, false, last) {
			return invalid
		}
		last = p.Entry
	}
	return nil
}
func validateWaiting(w group.WaitingEntry, visible []store.Place, total int, preparing bool) error {
	if len(w.Pairs) != len(visible) || w.Pairs == nil || w.ExpiresInMS < 0 || w.ExpiresInMS > math.MaxInt64/1000000 || (w.Status == "preparing") != preparing {
		return invalid
	}
	complete := total > 0
	for i, p := range w.Pairs {
		if p.Peer != visible[i].Entry {
			return invalid
		}
		for _, s := range []string{p.WaitingResult, p.MemberResult} {
			switch s {
			case "eligible":
			case "", "unavailable", "blocked":
				complete = false
			default:
				return invalid
			}
		}
	}
	switch w.Status {
	case "preparing":
		if total > 0 && !complete {
			return invalid
		}
	case "queued":
		if !complete {
			return invalid
		}
	case "checking":
		if complete && len(visible) >= total {
			return invalid
		}
	default:
		return invalid
	}
	return nil
}
func validateState(s *group.State, entry string, d *device) ([]store.Place, error) {
	if s == nil || s.VoiceProfile != group.VoiceProfile || len(s.Session) != 32 || s.Revision == 0 || s.Members == nil || s.Waiting == nil || validateRoster(s.Members, s.Waiting) != nil {
		return nil, invalid
	}
	me := find(s.Members, entry)
	visible := s.Members
	if me == nil {
		if len(s.Waiting) != 1 || s.Waiting[0].Entry != entry || s.Active != "" {
			return nil, changed
		}
		me = &s.Waiting[0].Place
		for _, p := range s.Members {
			if p.Alias != "" {
				return nil, invalid
			}
		}
	} else {
		visible = []store.Place{*me}
	}
	if me.Account != hx(d.Account) || !bytes.Equal(me.Device, d.ID) {
		return nil, changed
	}
	if s.Active != "" {
		if key(s.Active) == nil || len(s.Hash) != 48 || len(s.Members) == 0 {
			return nil, invalid
		}
	} else if s.Hash != nil {
		return nil, invalid
	}
	for _, w := range s.Waiting {
		if e := validateWaiting(w, visible, len(s.Members), slices.Contains(s.Target, w.Entry)); e != nil {
			return nil, e
		}
	}
	if s.RotateChallenges != nil && (s.CandidateKind != "rotate" || !s.VerifyReady || !validChallenges(s.RotateChallenges, len(s.Members))) {
		return nil, invalid
	}
	if s.Candidate == "" {
		if s.Creator != "" || s.CandidateKind != "" || s.Target != nil || s.Base != "" || s.VerifyReady {
			return nil, invalid
		}
		return nil, nil
	}
	if key(s.Candidate) == nil || s.Candidate == s.Active || s.Base != s.Active || !slices.Contains(s.Target, entry) {
		return nil, invalid
	}
	target := slices.Clone(s.Members)
	switch s.CandidateKind {
	case "first":
		if len(s.Members) != 0 || len(s.Waiting) != 1 {
			return nil, invalid
		}
		target = []store.Place{s.Waiting[0].Place}
	case "rebuild":
		if s.Active != "" || !me.Admitted {
			return nil, invalid
		}
	case "rotate":
		if s.Active == "" {
			return nil, invalid
		}
	case "add":
		if len(s.Members) == 0 || me.Admitted && s.Active == "" {
			return nil, invalid
		}
		for _, w := range s.Waiting {
			if w.Status == "preparing" {
				target = append(target, w.Place)
			}
		}
		if len(target) != len(s.Members)+1 {
			return nil, invalid
		}
		slices.SortFunc(target, func(a, b store.Place) int { return strings.Compare(a.Entry, b.Entry) })
	default:
		return nil, invalid
	}
	if len(target) != len(s.Target) || len(target) == 0 || s.Creator != s.Target[0] {
		return nil, invalid
	}
	for i, p := range target {
		if p.Entry != s.Target[i] {
			return nil, invalid
		}
	}
	return target, nil
}
func validSwitch(old *group.State, c *candidate, e group.Event) bool {
	if c == nil || old == nil || !old.VerifyReady || !c.checked || !c.sent() || c.end <= ticks() || old.Candidate != c.name ||
		e.Kind != "switch" || e.State != nil || e.From != "" || e.Flight != 0 || e.Data != nil ||
		(c.kind == "rotate") != (e.RotateInit != nil) || e.Round != c.name || e.CandidateKind != c.kind || e.Base != c.base || !bytes.Equal(e.Session, old.Session) ||
		!slices.Equal(old.Target, e.Target) || !sameRoster(c.roster, e.Members) || validateRoster(e.Members, nil) != nil ||
		len(e.Hash) != 48 || !bytes.Equal(e.Hash, c.hash) || e.OldReceiveMS < 0 || e.OldReceiveMS > 1000 || e.Base == "" && e.OldReceiveMS != 0 {
		return false
	}
	for _, p := range old.Members {
		current := find(e.Members, p.Entry)
		if current == nil || !samePlace(p, *current) {
			return false
		}
	}
	expected := old.Revision
	if c.kind == "first" || c.kind == "add" {
		expected++
	}
	return expected != 0 && e.Revision == expected
}
