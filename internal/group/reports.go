package group

import (
	"bytes"
	"crypto/sha256"
	"encoding/binary"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

const (
	candidateBoxSize = 26
	rotateBoxSize    = 35
	activeBoxSize    = 42
	refreshMS        = 1000
)

func (a *active) permitTTL(now time.Time) time.Duration {
	return min(3*time.Second, a.start.Add(hardStop).Sub(now))
}

// ReportRequest is the mandatory wire shape for ready and permit. Keeping
// the array outside Request prevents omitempty from dropping a solo [].
type ReportRequest struct {
	Request
	TrustBoxes [][]byte `cbor:"trust_boxes"`
}

// Readies contains only packets addressed to the requesting member.
type Readies struct {
	Data       []byte   `cbor:"data"`
	TrustBoxes [][]byte `cbor:"trust_boxes"`
}

func validReportBoxes(boxes [][]byte, count, size int) bool {
	if boxes == nil || len(boxes) != count {
		return false
	}
	for _, box := range boxes {
		if len(box) != size || size == activeBoxSize && binary.BigEndian.Uint64(box) == 0 {
			return false
		}
	}
	return true
}

func cloneBoxes(boxes [][]byte) [][]byte {
	out := make([][]byte, len(boxes))
	for i, box := range boxes {
		out[i] = bytes.Clone(box)
	}
	return out
}

// Only the sequence is visible. Keep the high water mark and a digest
// after expiry so a retry cannot revive or replace an expired packet.
// The entire map belongs to a single active round (at most 90 directions).
type trustReport struct {
	seq    uint64
	digest [sha256.Size]byte
	box    []byte
	until  time.Time
}

func (a *active) expireTrust(now time.Time) {
	for direction, report := range a.trust {
		if report.box != nil && !now.Before(report.until) {
			report.box = nil
			a.trust[direction] = report
		}
	}
}

// Both rows were validated against this active roster. Check all directions
// for conflicts before updating either the trust or the audio mailbox.
func (a *active) trustSnapshot(entry string, boxes [][]byte, now time.Time, ttl time.Duration) ([][]byte, error) {
	out := make([][]byte, 0, len(boxes))
	updates := make(map[[2]string]trustReport, len(boxes))
	for _, peer := range a.entries {
		if peer == entry {
			continue
		}
		key := [2]string{entry, peer}
		box := boxes[len(out)]
		seq := binary.BigEndian.Uint64(box)
		previous := a.trust[key]
		switch {
		case seq > previous.seq:
			updates[key] = trustReport{
				seq: seq, digest: sha256.Sum256(box), box: bytes.Clone(box), until: now.Add(ttl),
			}
		case seq == previous.seq && sha256.Sum256(box) != previous.digest:
			return nil, store.ErrConflict
		}
		in := a.trust[[2]string{peer, entry}]
		if now.Before(in.until) {
			out = append(out, bytes.Clone(in.box))
		} else {
			out = append(out, nil)
		}
	}
	if len(updates) != 0 && a.trust == nil {
		a.trust = make(map[[2]string]trustReport)
	}
	for key, report := range updates {
		a.trust[key] = report
	}
	return out, nil
}
