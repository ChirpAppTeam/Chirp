package group

import (
	"bytes"
	"encoding/hex"
	"slices"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type material struct {
	offer               [][]byte
	trust               [][]byte
	pkg, consent, ready []byte
	consented, built    bool
	challenge           []byte
	rotateBoxes         [][]byte
}
type candidate struct {
	id            string
	session       []byte
	joining       string
	members       []store.Place // Frozen target in the entry byte order used by Rust.
	start         time.Time
	progress      time.Time
	flights       map[[2]string][][]byte // Only this candidate, in initiator/responder order.
	rows          map[string]*material
	welcome, hash []byte
	published     bool
	challenges    [][]byte // Complete and immutable once published, otherwise nil.
	accepts       acceptDigests
	committing    bool
	readyCount    int
	verifyReady   bool
	kind, base    string
}

func (c *candidate) includes(entry string) bool {
	return c != nil && find(c.members, entry) != nil
}

// Request is shared by the HTTP endpoints. Reject material for a different
// step, including a recipient override on a directed inbox read.
func (q Request) validFields(op string) bool {
	switch op {
	case "permit":
		q.Session, q.AudioBoxes = nil, nil
	case "pair":
		q.Session, q.Peer, q.Flight, q.Data = nil, "", 0, nil
	case "offer":
		q.Data, q.Package = nil, nil
	case "consent", "publish", "chat":
		q.Data = nil
	case "packages":
		q.Peer = ""
	case "ready":
		q.Data, q.Hash = nil, nil
	case "readies":
		if q.Challenge != nil && len(q.Challenge) != 32 {
			return false
		}
		q.Challenge = nil
	case "accept":
		if len(q.Hash) != 48 {
			return false
		}
		q.Hash, q.RotateBoxes = nil, nil
	}
	return q.Session == nil && q.Peer == "" && q.Flight == 0 && q.Data == nil &&
		q.Package == nil && q.Hash == nil && q.AudioBoxes == nil && q.Challenge == nil && q.RotateBoxes == nil
}

func (r *room) pairsReady(c *candidate) bool {
	for i := range c.members {
		for j := i + 1; j < len(c.members); j++ {
			key := pairKey(&c.members[i], &c.members[j])
			if !(r.paired[key[0]] && r.paired[key[1]]) && len(c.flights[key]) != 3 {
				return false
			}
		}
	}
	return true
}

func flightLength(f int, data []byte) bool {
	if f == 3 {
		return len(data) == 80
	}
	if len(data) > 4<<10 {
		return false
	}
	var fields [][]byte
	if httprequest.Decode(data, &fields) != nil {
		return false
	}
	return len(fields) == f+1 && len(fields[0]) == 1568 && len(fields[1]) == 1584 && (f == 1 || len(fields[2]) == 16)
}

func validChat(e string, a *active, wire []byte) bool {
	if len(wire) > 16<<10 {
		return false
	}
	var p [][]byte
	if httprequest.Decode(wire, &p) != nil || len(p) != 3 || len(p[1]) <= 16 || len(p[2]) != 33*(len(a.entries)-1) {
		return false
	}
	var header []any
	if httprequest.Decode(p[0], &header) != nil || len(header) != 5 {
		return false
	}
	conf, _ := header[1].([]byte)
	sender, _ := header[2].([]byte)
	_, seq := header[3].(uint64)
	kind, ok := header[4].(uint64)
	if header[0] != uint64(6) || !seq || !ok || kind > 1 || (kind == 0 && len(p[1]) > 4096+16) || !bytes.Equal(conf, a.hash) || hex.EncodeToString(sender) != e {
		return false
	}
	j := 0
	for i, other := range a.entries {
		if other != e {
			if p[2][33*j] != byte(i) {
				return false
			}
			j++
		}
	}
	return true
}

func (c *candidate) inbox(to string, ready bool) (Readies, error) {
	slot := slices.IndexFunc(c.members, func(p store.Place) bool { return p.Entry == to })
	if slot < 0 {
		return Readies{}, store.ErrDenied
	}
	count := len(c.members) - 1
	out := Readies{Data: make([]byte, 0, 32*count)}
	if ready {
		out.TrustBoxes = make([][]byte, 0, count)
	}
	for i, p := range c.members {
		m := c.rows[p.Entry]
		if m == nil || (!ready && !m.consented) || (ready && !m.built) {
			return Readies{}, store.ErrConflict
		}
		if i == slot {
			continue
		}
		j := slot
		if i < slot {
			j--
		}
		row := m.consent
		if ready {
			row = m.ready
			out.TrustBoxes = append(out.TrustBoxes, bytes.Clone(m.trust[j]))
		}
		out.Data = append(out.Data, row[32*j:32*j+32]...)
	}
	return out, nil
}
func (c *candidate) handle(op string, q ReportRequest, r *room) (any, error) {
	e := q.Entry
	me := c.rows[e]
	creator := e == c.members[0].Entry
	n := len(c.members)
	var stage buildStage
	switch op {
	case "offer":
		if me != nil || !r.pairsReady(c) {
			return nil, store.ErrConflict
		}
		var offer [][]byte
		if len(q.Package) > 32<<10 || httprequest.Decode(q.Data, &offer) != nil || len(offer) != 4 || hex.EncodeToString(offer[0]) != e || len(offer[1]) != 32 || len(offer[2]) != 2592 {
			return nil, store.ErrInvalid
		}
		if creator {
			if len(q.Package) != 0 || len(offer[3]) != 0 {
				return nil, store.ErrInvalid
			}
		} else if len(offer[3]) != 48 || !bytes.HasPrefix(q.Package, []byte{0, 1, 0, 0x22}) {
			return nil, store.ErrInvalid
		}
		for _, other := range c.rows {
			if bytes.Equal(other.offer[1], offer[1]) || bytes.Equal(other.offer[2], offer[2]) {
				return nil, store.ErrInvalid
			}
		}
		c.rows[e] = &material{offer: offer, pkg: q.Package}
		c.progress = time.Now()
		// Wake peers when the next operation becomes possible. Signalling
		// every partial row makes each peer poll the same closed barrier.
		if len(c.rows) != n {
			return nil, nil
		}
		stage = offeredStage
	case "offers":
		if len(c.rows) != n {
			return nil, store.ErrConflict
		}
		rows := make([][][]byte, 0, n)
		for _, p := range c.members {
			rows = append(rows, c.rows[p.Entry].offer)
		}
		return rows, nil
	case "consent":
		if len(c.rows) != n || me.consented {
			return nil, store.ErrConflict
		}
		if len(q.Data) != 32*(n-1) {
			return nil, store.ErrInvalid
		}
		me.consent = q.Data
		me.consented = true
		c.progress = time.Now()
		for _, row := range c.rows {
			if !row.consented {
				return nil, nil
			}
		}
		stage = consentedStage
	case "consents":
		inbox, err := c.inbox(e, false)
		return inbox.Data, err
	case "packages":
		if !creator {
			return nil, store.ErrDenied
		}
		if _, err := c.inbox(e, false); err != nil {
			return nil, err
		}
		if q.Peer == e || c.rows[q.Peer] == nil {
			return nil, store.ErrInvalid
		}
		return c.rows[q.Peer].pkg, nil
	case "publish":
		if !creator {
			return nil, store.ErrDenied
		}
		if _, err := c.inbox(e, false); err != nil {
			return nil, err
		}
		if c.published {
			return nil, store.ErrConflict
		}
		if len(q.Data) > 256<<10 || (n == 1 && len(q.Data) != 0) || (n > 1 && !bytes.HasPrefix(q.Data, []byte{0, 1, 0, 3, 0, 0x22})) {
			return nil, store.ErrInvalid
		}
		c.welcome = q.Data
		c.published = true
		c.progress = time.Now()
		stage = publishedStage
	case "welcome":
		if creator {
			return nil, store.ErrDenied
		}
		if !c.published {
			return nil, store.ErrConflict
		}
		return c.welcome, nil
	case "ready":
		if !c.published || me == nil {
			return nil, store.ErrConflict
		}
		if len(q.Hash) != 48 || len(q.Data) != 32*(n-1) || !validReportBoxes(q.TrustBoxes, n-1, candidateBoxSize) {
			return nil, store.ErrInvalid
		}
		if c.hash == nil {
			c.hash = bytes.Clone(q.Hash)
		} else if !bytes.Equal(c.hash, q.Hash) {
			return nil, store.ErrConflict
		}
		if me.built {
			if !bytes.Equal(me.ready, q.Data) || !slices.EqualFunc(me.trust, q.TrustBoxes, bytes.Equal) {
				return nil, store.ErrConflict
			}
			return nil, nil // Lost reply. Do not advance readiness or renew the build.
		}
		me.ready = bytes.Clone(q.Data)
		me.trust = cloneBoxes(q.TrustBoxes)
		me.built = true
		c.readyCount++
		c.progress = time.Now()
		if c.readyCount != n {
			return nil, nil
		}
		stage = readyStage
	case "readies":
		if (q.Challenge != nil) != (c.kind == "rotate") || !q.validFields(op) {
			return nil, store.ErrInvalid
		}
		if !c.verifyReady || c.readyCount != n {
			return nil, store.ErrConflict
		}
		in, err := c.inbox(e, true)
		if err != nil || c.kind != "rotate" {
			return in, err
		}
		if err := c.recordChallenge(r, me, q.Challenge); err != nil {
			return nil, err
		}
		return in, nil
	case "accept":
		digest, err := q.acceptDigest(c.kind == "rotate", n)
		if err != nil {
			return nil, err
		}
		if !c.verifyReady || c.readyCount != n || !bytes.Equal(q.Hash, c.hash) ||
			(c.kind == "rotate" && c.challenges == nil) {
			return nil, store.ErrConflict
		}
		if _, err := c.inbox(e, true); err != nil {
			return nil, err
		}
		if prior, ok := c.accepts[e]; ok {
			if prior != digest {
				return nil, store.ErrConflict
			}
			return nil, nil
		}
		if c.accepts == nil {
			c.accepts = make(acceptDigests, n)
		}
		c.accepts[e] = digest
		if c.kind == "rotate" {
			me.rotateBoxes = cloneBoxes(*q.RotateBoxes)
		}
		c.progress = time.Now()
		return nil, nil // The committed cutover signals all streams.
	default:
		return nil, store.ErrNotFound
	}
	r.buildProgress(c, stage, c.progress)
	if stage == readyStage {
		r.refreshRounds(c.progress)
	}
	r.signal(c.members)
	return nil, nil
}
