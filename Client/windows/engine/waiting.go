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

func (r *admission) reportWaiting() error {
	s := r.current
	if s == nil || r.awaitingRemoval() {
		return nil
	}
	formal := find(s.Members, r.entry) != nil
	current := r.view.Load()
	for _, w := range s.Waiting {
		if current == nil || r.withdrawn(w.Entry) || ticks()-current.received >= w.ExpiresInMS {
			continue
		}
		peers := s.Members
		if formal {
			peers = []store.Place{w.Place}
		}
		q := group.Report{Room: r.room, Entry: r.entry, Session: s.Session, Revision: s.Revision, RequestID: w.Entry}
		for _, p := range peers {
			_, result := r.l.auth.Load().lookup(p.Account, p.Device)
			if result == "unavailable" && ticks() >= r.lastRefresh {
				r.lastRefresh = ticks() + 5000
				// This device may have enrolled since the previous directory snapshot.
				if e := r.l.refreshTrust(r.ctx); e != nil && !transient(e) {
					return e
				}
				_, result = r.l.auth.Load().lookup(p.Account, p.Device)
			}
			if r.pending[p.Entry] != "" {
				result = "missing"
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
		if len(q.Results) == 0 {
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
func (r *admission) pruneReports(s *group.State, formal bool) {
	// A failed save continues to suppress a previous trusted result for
	// this request, even if the formal roster changes in the meantime.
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
	for entry := range r.pending {
		if !active[entry] {
			delete(r.pending, entry)
		}
	}
	for entry := range r.reports {
		if !active[entry] {
			delete(r.reports, entry)
		}
	}
}
