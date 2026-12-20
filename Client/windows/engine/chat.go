//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/group"
)

func validText(text string) bool {
	return len(text) <= 4096 && utf8.ValidString(text) && strings.TrimSpace(text) != "" && strings.IndexFunc(text, func(r rune) bool { return unicode.IsControl(r) && r != '\n' && r != '\t' }) < 0
}
func (r *admission) messageView(a *activeRound, sender, text string) obj {
	names := []obj{}
	author := ""
	var authorDetails obj
	directory := r.l.auth.Load()
	for _, m := range a.members {
		profile := r.l.profile(m.Account)
		p := a.peers[m.Entry]
		state, label, fp := "self", "", hx(p.Hash)
		if m.Entry == r.entry {
			fp = hx(r.l.own.fingerprint())
		} else {
			state, label = directory.deviceTrust(p)
		}
		member := obj{"entry": m.Entry, "account": m.Account, "name": profile.DisplayName, "label": label,
			"platform": group.DevicePlatform(m.Platform),
			"avatar":   profile.AvatarRevision, "device": hx(m.Device), "fingerprint": fp, "trust": state}
		if m.Entry == sender {
			author = profile.DisplayName
			if label != "" {
				author = label
			}
			authorDetails = member
			continue
		}
		names = append(names, member)
	}
	return obj{"entry": r.entry, "group": a.name, "id": hx(id()), "sender": sender, "author": authorDetails, "name": author, "self": sender == r.entry, "text": text, "audience": names, "sentAt": nowMS()}
}
func (r *admission) openMessage(e group.Event) error {
	if e.Round == r.retired && e.Round != "" {
		return nil
	}
	r.gate.Lock()
	a := r.live
	if r.deniedAt != 0 {
		r.gate.Unlock()
		return nil
	}
	// Messages can follow the ordered switch before our first permit.
	// Authenticate them against the installed roster independently of send.
	if !r.authorizedRound() || e.Round != a.name || r.grant > 0 && ticks() >= r.grant ||
		find(a.members, e.From) == nil || e.From == r.entry || len(e.Data) > 16<<10 {
		r.gate.Unlock()
		return changed
	}
	out, err := r.l.t.core.call(chatOpen, e.Data)
	current := r.authorizedRound() && (r.grant == 0 || ticks() < r.grant)
	r.gate.Unlock()
	if err != nil {
		return err
	}
	defer clear(out)
	if !current || len(out) <= 33 || hx(out[:32]) != e.From {
		return changed
	}
	if out[32] == 1 {
		if r.files == nil {
			return invalid
		}
		return r.files.received(a, e.From, out[33:])
	}
	if out[32] != 0 || !validText(string(out[33:])) {
		return invalid
	}
	r.notify("chat", r.messageView(a, e.From, string(out[33:])))
	return nil
}
func (r *admission) sendText(ctx context.Context, a arguments) error {
	r.gate.Lock()
	matches := r.allowed() && a.Group == r.live.name && a.Audience == hx(r.live.audience)
	r.gate.Unlock()
	if !matches {
		return failure("RECIPIENTS_CHANGED")
	}
	// Seal under the gate with the same round. A different roster necessarily
	// means a different signed round and cannot pass the second check.
	return r.sendMessage(ctx, a.Group, chatText, []byte(a.Text))
}

// The first permit can arrive while the call is still connecting. A media
// transport with a pending binding isn't ready to publish room content.
// A text-only admission has no media transport. Caller holds gate.
func (r *admission) chatReady() bool {
	return r.allowed() && (r.media == nil || r.media.available())
}

func (r *admission) sendMessage(ctx context.Context, round string, kind uint32, data []byte) error {
	// A prepared file can still be cancelled while a text submission owns
	// the chain. Let publishFile wait with its own context and recheck the
	// signed audience before trying to seal again.
	if kind == chatFile {
		if !r.sender.TryLock() {
			return noPermit
		}
	} else {
		r.sender.Lock()
	}
	defer r.sender.Unlock()
	if kind != chatFile && (kind != chatText || !validText(string(data))) {
		return invalid
	}
	r.gate.Lock()
	a := r.live
	if ctx.Err() != nil || !r.chatReady() || a.name != round {
		r.gate.Unlock()
		return noPermit
	}
	packet, e := r.l.t.core.call(kind, data)
	r.gate.Unlock()
	if e != nil {
		if e == nativeError {
			r.stop(e)
		}
		return e
	}
	if len(packet) == 0 || len(packet) > 16<<10 {
		r.stop(invalid)
		return invalid
	}
	q := group.Request{Room: r.room, Entry: r.entry, Round: round, Data: packet}
	// Never replay a message after an ambiguous response. All recipients and
	// attachment metadata remain bound to the original, immutable audience.
	// Once sealed, cancellation of the file task cannot cancel this step of
	// the shared text/descriptor chain. Admission cancellation still can.
	if kind == chatFile {
		// Measure the actual descriptor submission, not retries waiting for
		// another sender or for a replacement permit.
		finish := r.l.t.log.measure(logOp{"chat", "sendAttachment"})
		defer func() { finish(e) }()
	}
	// Even a local post-seal refusal consumes a message key. Never
	// retry a sealed descriptor under a different roster.
	var echo obj
	if kind == chatText {
		echo = r.messageView(a, r.entry, string(data))
	}
	r.gate.Lock()
	current := r.live == a && r.chatReady()
	r.gate.Unlock()
	if current {
		e = r.l.t.post(r.ctx, "/room/group/chat", q, nil)
	} else {
		e = failure("CHAT_SEND_FAILED")
	}
	if e != nil {
		r.gate.Lock()
		if r.live == a && !r.suspended && r.ctx.Err() == nil {
			if err := r.suspendSending(r.replacing != nil && r.replacing.sent.Load()); err != nil {
				r.stop(err)
			} else {
				r.gate.Unlock()
				r.publish()
				r.requireReplacement(a, true)
				return e
			}
		}
		r.gate.Unlock()
		return e
	}
	if kind == chatText && r.ctx.Err() == nil {
		r.notify("chat", echo)
	}
	return nil
}

// A state read may run ahead of the ordered stream. It can justify waiting
// for a removal or a known decision, never activate the round itself.
func (r *admission) requireReplacement(a *activeRound, allow bool) {
	ctx, cancel := context.WithTimeout(r.ctx, 3*time.Second)
	defer cancel()
	var state group.State
	e := r.l.t.post(ctx, "/room/group/state", group.Request{Room: r.room, Entry: r.entry}, &state)
	r.gate.Lock()
	defer r.gate.Unlock()
	if r.ctx.Err() != nil || r.live != a {
		return
	}
	if _, err := validateState(&state, r.entry, r.l.own); e != nil || err != nil || !bytes.Equal(state.Session, a.session) || find(state.Members, r.entry) == nil {
		r.stop(changed)
		return
	}
	for _, member := range a.members {
		p := find(state.Members, member.Entry)
		if p == nil {
			r.grace = 0
			r.deniedAt = ticks()
			return
		}
		if !samePlace(member, *p) {
			r.stop(changed)
			return
		}
	}
	if state.Active == "" {
		r.grace = 0
		r.deniedAt = ticks()
		return
	}
	if expected := r.replacing; allow && expected != nil && expected.sent.Load() && expected.round == state.Active && bytes.Equal(expected.hash, state.Hash) &&
		sameRoster(expected.roster, state.Members) && r.trustsRoster(expected.roster, expected.peers) {
		return
	}
	if allow {
		r.stop(failure("CHAT_SEND_FAILED"))
	} else {
		r.stop(denied)
	}
}
