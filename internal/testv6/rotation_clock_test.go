package testv6

import (
	"bytes"
	"cmp"
	"encoding/hex"
	"encoding/json"
	"os"
	"slices"
	"testing"
)

// Activation uses local integer milliseconds relative to SWITCH_BEGIN.
// HTTP completion and retries never set a new time origin.
type activationCase struct {
	Name     string `json:"name"`
	Ages     [3]int `json:"ages_ms"`
	Delay    int    `json:"delay_ms"`
	TTL      *int   `json:"ttl_ms"`
	Auth     *int   `json:"auth_ms,omitempty"`
	Base     *int   `json:"base_ms,omitempty"`
	Hard     *int   `json:"hard_ms,omitempty"`
	Old409   *int   `json:"old_409_ms,omitempty"`
	Recovery bool   `json:"recovery,omitempty"`
	Veto     bool   `json:"veto,omitempty"`
	Result   string `json:"result"`
	Left     [3]int `json:"left_ms"`
}

// Two members, a valid ready row and fresh authenticated supplements. All
// non-time checks except suspension and the continuity veto have succeeded.
func (c activationCase) evaluate() (string, [3]int) {
	deadline := func(v *int, otherwise int) int {
		if v == nil {
			return otherwise
		}
		return *v
	}
	now := c.Delay
	q, a, s := -c.Ages[0], -c.Ages[1], -c.Ages[2]
	auth, base, hard := deadline(c.Auth, 30000), deadline(c.Base, 2200), deadline(c.Hard, 108000)
	if q < -120000 || q > a || a > s || s > 0 || now < 0 || now >= min(auth, base, hard) ||
		c.TTL != nil && (*c.TTL < 1 || *c.TTL > 3000) {
		return "reject", [3]int{}
	}
	old := max(0, min(s+1000, base, auth)-now)
	if c.TTL == nil || c.Recovery || c.Veto || c.Old409 != nil && *c.Old409 < now {
		return "ordinary", [3]int{0, 0, old}
	}
	end := min(a+*c.TTL, auth, hard)
	if end-now <= 1000 {
		return "ordinary", [3]int{0, 0, old}
	}
	proof := min(q+5000, s+1000, end)
	return "install", [3]int{end - now, max(0, proof-now), old}
}

type evidenceCase struct {
	Name     string  `json:"name"`
	Floor    [2]int  `json:"floor"`
	Ready    [2]int  `json:"ready"`
	Box      *[4]int `json:"box"`
	Last     [2]int  `json:"last"`
	Revision int     `json:"revision"`
	Trust    string  `json:"trust"`
	Audio    int     `json:"audio"`
}

// The two rows use the same roster. No display credit comes from ready.
// Last is the authenticated audio high-water mark even if no longer visible.
func (c evidenceCase) evaluate() (int, string, int) {
	rev, mask := c.Floor[0], c.Floor[1]
	if c.Ready[0] == rev && c.Ready[1] != mask {
		return rev, "reject", 0
	}
	if c.Ready[0] > rev {
		rev, mask = c.Ready[0], c.Ready[1]
	}
	if c.Box == nil {
		return rev, "pending", 0
	}
	p := *c.Box
	state := p[2]
	if c.Last[0] > p[3] && c.Last[1] != state {
		state = 0
	}
	switch {
	case p[0] < rev:
		return rev, "pending", state
	case p[0] == rev && p[1] != mask:
		return rev, "conflict", state
	default:
		return p[0], "fresh", state
	}
}

type replayStep struct {
	Time   int    `json:"ms"`
	Op     string `json:"op"`
	Change string `json:"change,omitempty"`
	Want   string `json:"want"`
}

// For a single fixed candidate, replay the exact two-member envelopes on
// either side of commit. One bit of a same-size report must change the
// acceptance digest even though the confirmation hash is identical.
func checkRotationReplay(t *testing.T, steps []replayStep) {
	var corpus struct {
		Cases []struct {
			HTTP map[string]string `json:"http"`
		} `json:"cases"`
	}
	check(t, json.Unmarshal(must(os.ReadFile(vectorDir+"rotation.json")), &corpus))
	if len(corpus.Cases) != 3 {
		t.Fatal("missing replay envelopes")
	}
	http := corpus.Cases[1].HTTP
	digests := map[string][]byte{}
	start := map[string]int{}
	var activated bool
	for _, step := range steps {
		op := step.Op
		got := ""
		switch op {
		case "readies", "accept", "switch":
			body := must(hex.DecodeString(http[op]))
			switch step.Change {
			case "challenge", "rotate_boxes":
				// Both fields are last in their respective deterministic maps.
				body[len(body)-1] ^= 1
			case "grant":
				body = must(hex.DecodeString(http["switch_null"]))
			case "":
			default:
				t.Fatal("unknown mutation")
			}
			digest := rotationHash(body)
			switch {
			case digests[op] == nil:
				digests[op], start[op], got = digest, step.Time, "record"
			case !bytes.Equal(digests[op], digest):
				got = "conflict"
			case op == "switch":
				got = "ignore"
			default:
				got = "retry"
			}
		case "activate":
			got = "reject"
			if !activated && len(digests) == 3 {
				activated, got = true, "install"
			}
		case "grant", "proof":
			until := start["accept"] + 3000
			if op == "proof" {
				until = min(until, start["readies"]+5000, start["switch"]+1000)
			}
			if activated && step.Time >= until {
				got = "expired"
			}
		}
		if got != step.Want {
			t.Fatalf("%s at %d: got %q, want %q", op, step.Time, got, step.Want)
		}
	}
}

type echoCase struct {
	Name   string   `json:"name"`
	RTT    [2]int   `json:"rtt_ms"`
	Offset [2]int   `json:"offset_ms"`
	First  [2]int   `json:"first_ms"`
	Trace  [][8]int `json:"trace"`
}

// One request in flight per endpoint. At upload time the echo is fixed by
// the preceding *completed* response. Each response snapshots the other
// endpoint's mailbox at the server, never at client receive time.
func (c echoCase) simulate() ([2]int, [][8]int) {
	var trace [][8]int
	for i, start := range c.Offset {
		for seq, gap := range []int{100, 200, 300, 0} {
			end := start + c.RTT[i]
			trace = append(trace, [8]int{i, start, start + c.RTT[i]/2, end, seq + 1})
			start = max(start+gap, end)
		}
	}
	slices.SortStableFunc(trace, func(a, b [8]int) int { return cmp.Compare(a[2], b[2]) })
	var first, received [2]int
	var mailbox [2][2]int
	for idx := range trace {
		r := &trace[idx]
		i := r[0]
		r[5] = received[i]
		r[6], r[7] = mailbox[1-i][0], mailbox[1-i][1]
		mailbox[i] = [2]int{r[4], r[5]}
		if r[6] > received[i] {
			received[i] = r[6]
			if first[i] == 0 && r[7] > 0 && r[7] < r[4] {
				first[i] = r[3]
			}
		}
	}
	return first, trace
}

func TestRotationClock(t *testing.T) {
	const file = "rotation-clock.json"
	var samples struct {
		Activation []activationCase `json:"activation"`
		Evidence   []evidenceCase   `json:"evidence"`
		Replay     []replayStep     `json:"replay"`
		Echo       []echoCase       `json:"echo"`
	}
	check(t, json.Unmarshal(must(os.ReadFile(vectorDir+file)), &samples))
	checkReportJSON(t, file, samples)
	if len(samples.Activation) != 26 || len(samples.Evidence) != 10 || len(samples.Echo) != 4 || len(samples.Replay) != 16 {
		t.Fatal("incomplete clock corpus")
	}
	t.Run("replay", func(t *testing.T) { checkRotationReplay(t, samples.Replay) })
	for _, c := range samples.Activation {
		t.Run(c.Name, func(t *testing.T) {
			if result, left := c.evaluate(); result != c.Result || left != c.Left {
				t.Fatalf("got %s %v, want %s %v", result, left, c.Result, c.Left)
			}
		})
	}
	for _, c := range samples.Evidence {
		t.Run(c.Name, func(t *testing.T) {
			if rev, trust, state := c.evaluate(); rev != c.Revision || trust != c.Trust || state != c.Audio {
				t.Fatalf("got %d %s %d, want %d %s %d", rev, trust, state, c.Revision, c.Trust, c.Audio)
			}
		})
	}
	for _, c := range samples.Echo {
		t.Run(c.Name, func(t *testing.T) {
			first, trace := c.simulate()
			if first != c.First || !slices.Equal(trace, c.Trace) {
				t.Fatalf("first echo %v, trace %v", first, trace)
			}
		})
	}
}
