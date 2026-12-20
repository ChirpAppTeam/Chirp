//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"net/http/httptrace"
	"slices"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
)

// The actor owns the frozen candidate. Only the transport writes sent,
// and only after HTTP/2 wrote the request body, not on enqueue.
type confirmation struct {
	challenge            []byte
	challenges           [][]byte
	tQ, tA               time.Duration
	body                 []byte
	submission           *replacement
	cancel               context.CancelFunc
	early                time.Duration
	busyRetry, readRetry bool
}

type confirmationResult struct {
	inbox group.Readies
	err   error
}

func (c *candidate) sent() bool {
	return c.submission != nil && c.submission.sent.Load() || c.accepted && !c.uncertain
}

func validChallenges(row [][]byte, count int) bool {
	if len(row) != count {
		return false
	}
	for i, q := range row {
		if len(q) != 32 || slices.ContainsFunc(row[:i], func(p []byte) bool { return bytes.Equal(p, q) }) {
			return false
		}
	}
	return true
}

func (c *candidate) observeChallenges(row [][]byte, entry string) error {
	if c.challenges != nil && !slices.EqualFunc(c.challenges, row, bytes.Equal) {
		return reportInvalid
	}
	if row == nil {
		return nil
	}
	for i, m := range c.roster {
		if m.Entry == entry && bytes.Equal(c.challenge, row[i]) {
			c.challenges = row // immutable, owned by the decoded stream event
			return nil
		}
	}
	return reportInvalid
}

func (r *admission) cancelConfirmation() {
	if c := r.next; c != nil && c.cancel != nil {
		c.cancel()
		c.cancel = nil
	}
	r.confirmation, r.retry, r.preflight = nil, nil, nil
}

// Every attempt gets a private mailbox. Superseding a candidate disconnects
// it even if a transport completes successfully after cancellation.
func (r *admission) confirm(c *candidate) error {
	r.gate.Lock()
	defer r.gate.Unlock()
	if c.end <= ticks() || !c.preparing(r.current, c.roster) || !r.trustsCandidate(c) || !c.pinned || !c.built || c.trustBoxes == nil {
		return changed
	}
	q := group.Request{Room: r.room, Entry: r.entry, Round: c.name}
	path := "/room/group/readies"
	var body []byte
	var sent *replacement
	if !c.checked {
		if c.kind == "rotate" {
			if c.challenge == nil {
				c.tQ = continuousTime()
				challenge, err := r.l.t.core.call(rotateChallenge, c.round)
				if err != nil {
					return err
				}
				if len(challenge) != 32 {
					return reportInvalid
				}
				c.challenge = challenge
			}
			q.Challenge = c.challenge
		}
		body = pack(q)
	} else {
		if c.kind == "rotate" {
			if c.challenges == nil {
				return nil
			}
			if !r.sameBase(c) {
				return changed
			}
			if !c.uncertain && r.beforeAccept(c) {
				return nil
			}
		}
		if err := r.setCandidateTrustLocked(c); err != nil {
			return err
		}
		if err := r.l.t.core.run(trustCheck, c.round); err != nil {
			return err
		}
		if c.body == nil {
			q.Hash = c.hash
			if c.kind == "rotate" {
				state := r.localAudio()
				c.tA = continuousTime()
				raw, err := r.l.t.core.call(rotateReport, c.round, pack(c.challenges), []byte{state})
				if err != nil {
					return err
				}
				var boxes [][]byte
				if unpack(raw, &boxes) != nil || !validRotationBoxes(boxes, len(c.roster)-1) {
					return reportInvalid
				}
				q.RotateBoxes = &boxes
			}
			c.body = pack(q)
		}
		if !r.trustsCandidate(c) || ticks() >= c.end {
			return changed
		}
		if c.submission == nil {
			c.submission = &replacement{peers: c.peers, kind: c.kind, round: c.name, hash: c.hash, roster: c.roster}
		}
		sent, r.replacing = c.submission, c.submission
		body, path = c.body, "/room/group/accept"
	}
	ctx, cancel := context.WithTimeout(r.ctx, 5*time.Second)
	c.cancel = cancel
	var result confirmationResult
	var dst any = &result.inbox
	if sent != nil {
		dst = nil
		ctx = httptrace.WithClientTrace(ctx, &httptrace.ClientTrace{WroteRequest: func(info httptrace.WroteRequestInfo) {
			if info.Err == nil {
				sent.sent.Store(true)
			}
		}})
	}
	done := make(chan confirmationResult, 1)
	r.confirmation = done
	r.wg.Go(func() {
		defer cancel()
		result.err = r.l.t.postBytes(ctx, path, body, "", dst)
		done <- result
	})
	return nil
}

func (r *admission) confirmed(reply confirmationResult) error {
	c := r.next
	if !r.trustsCandidate(c) || ticks() >= c.end || !c.preparing(r.current, c.roster) {
		return changed
	}
	return r.confirmationOutcome(c, reply)
}

func (r *admission) confirmationOutcome(c *candidate, reply confirmationResult) error {
	err := reply.err
	if status(err, 429) && errors.Is(err, busy) {
		if !c.uncertain && c.checked {
			r.gate.Lock()
			r.replacing, c.submission = nil, nil
			r.gate.Unlock()
		}
		if !c.busyRetry {
			c.busyRetry = true
			r.retry = time.After(250 * time.Millisecond)
		} else if c.uncertain {
			c.accepted = true // retain the earlier ambiguous submission
		} else {
			c.busyRetry = false
			r.retry = time.After(time.Second)
		}
		return nil
	}
	c.busyRetry = false
	if c.checked {
		if err == nil {
			c.accepted = true
			return nil
		}
		if !uncertainAccept(err) {
			return err
		}
		if c.uncertain {
			c.accepted = true
		}
		c.uncertain = true
		return nil
	}
	if err != nil {
		if c.kind == "rotate" && !c.readRetry && temporaryRoundError(err) {
			c.readRetry = true
			return nil
		}
		return err
	}
	inbox := reply.inbox
	if inbox.Data == nil || len(inbox.Data) != 32*(len(c.roster)-1) || !validTrustBoxes(inbox.TrustBoxes, len(c.roster)-1, false) {
		return reportInvalid
	}
	if err = r.l.t.core.run(verifyReady, c.round, c.hash, inbox.Data, pack(inbox.TrustBoxes)); err != nil {
		if err == invalid {
			return reportInvalid
		}
		return err
	}
	c.tags, c.checked = inbox.Data, true
	return nil
}
