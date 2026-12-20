//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"errors"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type report struct {
	row group.ReportResult
	ack bool
}

// Slow directory refreshes and qualification reports must not stall the
// ordered switch or removal. Only this worker owns the per-peer sequence.
type waitingReporter struct {
	*admission
	reports     map[string]*report
	lastRefresh int64
}

func (r *admission) requestWaiting() {
	select {
	case r.waiting <- struct{}{}:
	default:
	}
}

func (r *admission) waitingReports() {
	reporter := waitingReporter{admission: r}
	var previous *snapshot
	for {
		select {
		case <-r.ctx.Done():
			return
		case <-r.waiting:
		}
		v := r.view.Load()
		if v == nil || r.awaitingRemoval() {
			continue
		}
		if previous == nil || previous.Revision != v.Revision || !bytes.Equal(previous.Session, v.Session) {
			reporter.reports = make(map[string]*report)
		}
		previous = v
		if err := reporter.reportWaiting(v); err != nil {
			r.stop(err)
			return
		}
	}
}

func (r *waitingReporter) reportWaiting(current *snapshot) error {
	s := current.State
	formal := find(s.Members, r.entry) != nil
	r.pruneReports(s, formal)
	for _, w := range s.Waiting {
		if ticks()-current.received >= w.ExpiresInMS {
			continue
		}
		peers := s.Members
		if formal {
			peers = []store.Place{w.Place}
		}
		q := group.Report{Room: r.room, Entry: r.entry, Session: s.Session, Revision: s.Revision, RequestID: w.Entry}
		// Refresh before taking the snapshot for the entire batch. A new
		// directory may invalidate a direction we examined earlier.
		for _, p := range peers {
			if _, state := r.l.auth.Load().eligibility(p.Account, p.Device); state == "unavailable" && ticks() >= r.lastRefresh {
				r.lastRefresh = ticks() + 5000
				// A newly enrolled device can also belong to a new account.
				// Refresh display profiles independently of the signed grant.
				if e := r.l.refresh(r.ctx); e != nil && !transient(e) &&
					!(e == changed && len(r.l.auth.Load().conflicts) > 0 && r.l.requireCurrent() == nil) {
					return e
				}
				break
			}
		}
		d := r.l.auth.Load()
		for _, p := range peers {
			_, result := d.eligibility(p.Account, p.Device)
			if r.withdrawn(p.Entry) {
				result = "blocked"
			}
			a := r.reports[p.Entry]
			if a == nil || a.row.Result != result {
				seq := uint64(1)
				if a != nil {
					if !bytes.Equal(a.row.Device, p.Device) {
						return changed
					}
					seq = a.row.Seq + 1
				}
				if seq == 0 {
					return invalid
				}
				a = &report{row: group.ReportResult{Peer: p.Entry, Device: p.Device, Seq: seq, Result: result}}
				r.reports[p.Entry] = a
			}
			if !a.ack {
				q.Results = append(q.Results, a.row)
			}
		}
		if len(q.Results) == 0 || r.view.Load() != current || r.awaitingRemoval() || ticks()-current.received >= w.ExpiresInMS {
			continue
		}
		e := r.l.t.post(r.ctx, "/room/group/report", q, nil)
		if transient(e) || status(e, 409) || errors.Is(e, denied) {
			continue
		}
		if e != nil {
			return e
		}
		for _, a := range q.Results {
			r.reports[a.Peer].ack = true
		}
	}
	return nil
}

// Called only on a full state. A switch notification may omit waiting
// requests until the next ordered snapshot supplies their new reports.
func (r *waitingReporter) pruneReports(s *group.State, formal bool) {
	active := map[string]bool{}
	for _, w := range s.Waiting {
		if formal {
			active[w.Entry] = true
		} else {
			for _, m := range s.Members {
				active[m.Entry] = true
			}
		}
	}
	for entry := range r.reports {
		if !active[entry] {
			delete(r.reports, entry)
		}
	}
}
