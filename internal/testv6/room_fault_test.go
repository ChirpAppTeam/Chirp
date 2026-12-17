package testv6

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"slices"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
)

// Drive failures on the actual gateway at each addition barrier. The fixture
// represents an unsuccessful local save by stopping before publishing Welcome.
func TestAdditionFaultIsolation(t *testing.T) {
	requireNative(t)
	for _, stage := range []string{"handshake", "build", "pin", "wrong recipient", "bad ready tag"} {
		t.Run(stage, func(t *testing.T) {
			ps := enrollRoom(t, startGateway(t), 3)
			ab, d := slices.Clone(ps[:2]), ps[2]
			old, _ := admitInTurn(t, ab)
			stop := refreshPermits(t, ab, old, 0)
			defer stop()
			d.reserveAndSubscribe()
			st := selectAddition(t, ps, 1)
			slices.SortFunc(ps, func(a, b *occupant) int { return bytes.Compare(a.raw, b.raw) })
			creator := ps[0]
			raw := must(hex.DecodeString(st.Candidate))
			q := group.Request{Round: st.Candidate}
			switch stage {
			case "handshake":
				startRound(t, ps, st)
				from, to := ab[0], d
				if bytes.Compare(from.d.id, to.d.id) > 0 {
					from, to = to, from
				}
				one := from.c.OK(41, raw, to.raw, to.d.bundle(), from.d.secret[96:])
				from.action("pair", group.Request{Round: q.Round, Session: st.Session, Peer: to.entry, Flight: 1, Data: corrupt(one)}, 200)
				event := to.next("pair")
				to.c.Reject(42, raw, from.raw, from.d.bundle(), to.d.secret[96:], event.Data)
				creator.action("offers", q, 409)
			case "build", "pin":
				offerRound(t, ps, st, 2)
				tags, input := buildInputs(t, ps, creator, st.Candidate)
				if stage == "build" {
					creator.c.Reject(52, raw, corrupt(tags), input)
				} else {
					creator.c.OK(52, raw, tags, input)
				}
				creator.c.Reject(71, raw)
				ps[1].action("welcome", q, 409)
				creator.action("readies", q, 409)
			default:
				offerRound(t, ps, st, 2)
				digest := buildReady(t, ps, q.Round)
				var row group.Readies
				unpackInto(t, creator.action("readies", q, 200), &row)
				if stage == "wrong recipient" {
					// Sender 2's second box was addressed to 1, not 0.
					var other group.Readies
					unpackInto(t, ps[1].action("readies", q, 200), &other)
					row.TrustBoxes[1] = other.TrustBoxes[1]
				} else {
					row.TrustBoxes[1] = corrupt(row.TrustBoxes[1])
				}
				creator.c.Reject(60, raw, digest, row.Data, must(enc.Marshal(row.TrustBoxes)))
				creator.c.Reject(72, raw)
			}
			d.c.Reject(64, raw, []byte{0})
			d.c.Reject(57, []byte("not admitted"))
			d.action("abort", q, 200)
			for _, p := range ps {
				p.action("readies", q, 409)
				p.c.Reject(73, raw)
			}
			next := ab[0].state()
			if next.Active != old || next.Revision != st.Revision || next.CandidateKind != "add" || next.Candidate == q.Round {
				t.Fatal("failed attempt affected active group or survived retry")
			}
			// Terminate the retry with a real refusal in one direction.
			d.post("/room/group/report", roomReport(next, d, d, eligibilityResult(ab[0], 2, "blocked")), 200)
			d.room("heartbeat", 403)
			if s := ab[0].state(); len(s.Waiting) != 0 || s.Candidate != "" || s.Active != old {
				t.Fatal("blocked retry still present")
			}
			for _, p := range ab {
				permit(t, p, old)
			}
			chat(t, ab, old, 1, []byte("original recipients only"), false)
			frame := ab[0].c.OK(101, ab[0].raw, []byte{248, 1})
			equal(t, ab[1].c.OK(102, ab[0].raw, frame), []byte{248, 1})
			d.c.Reject(102, ab[0].raw, frame)
		})
	}
}

func TestActiveReportFaultDoesNotInterruptAudio(t *testing.T) {
	ps := enrollRoom(t, startGateway(t), 2)
	round, _ := admitInTurn(t, ps)
	a, b := ps[0], ps[1]
	raw := must(hex.DecodeString(round))
	for _, p := range ps {
		p.audio = 4
		permit(t, p, round)
	}
	sas(t, a, b)
	for _, p := range ps {
		mask := binary.BigEndian.AppendUint16(nil, p.verifiedMask(ps))
		equal(t, p.c.OK(70, raw, mask), scalar(2))
	}
	// Alter only the sealed report. The relay must route the opaque bytes
	// but must never replace them with another packet at the same sequence.
	ticket, q := a.beginPermit(round, 4)
	original := q.TrustBoxes[0]
	q.TrustBoxes[0] = corrupt(original)
	const path = "/room/group/permit"
	var lease mediaLease
	unpackInto(t, a.post(path, q, 200), &lease)
	a.finishPermit(ticket, lease)
	a.post(path, q, 200)
	q.TrustBoxes[0] = original
	a.post(path, q, 409)
	frame := a.c.OK(101, a.raw, []byte{248, 1})
	got := permit(t, b, round)
	equal(t, got.Boxes[0], (*q.AudioBoxes)[0])
	equal(t, got.TrustBoxes[0], corrupt(original))
	equal(t, b.c.OK(102, a.raw, frame), []byte{248, 1})
	b.c.Reject(102, a.raw, frame)
	var view []any
	unpackInto(t, b.c.OK(73, raw), &view)
	row := view[2].([]any)[0].([]any)
	if row[0] != uint64(1) || row[1] == uint64(2) {
		t.Fatal("unauthenticated update advanced remote trust")
	}
	refreshReportRows(t, ps, round, []uint64{2, 2})
}
