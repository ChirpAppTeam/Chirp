//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"slices"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// Persist only these public identifiers before releasing the candidate's
// confirmation. They identify a possibly issued device even if no claim
// arrives. They are never evidence that its keys are present.
type pairingAttempt struct{ Account, Device []byte }

func (p pairingAttempt) matches(d *device) bool {
	return d != nil && bytes.Equal(p.Account, d.Account) && bytes.Equal(p.Device, d.ID)
}
func (p pairingAttempt) view(a *account) obj {
	out := obj{"account": hx(p.Account), "device": hx(p.Device)}
	if a != nil {
		for _, d := range []*device{a.Pending, a.Active} {
			if p.matches(d) {
				out["saved"] = true
				out["fingerprint"] = hx(d.fingerprint())
			}
		}
	}
	return out
}

func (x *verification) rememberCandidate() error {
	return x.vault.update(func(db *database) error {
		s := x.t.site
		h := db.History[s.slot(x.other.Account)]
		if h.Banned || h.Revoked[hx(x.other.ID)] {
			return revoked
		}
		expected, err := db.Accounts[s.slot(x.other.Account)].replacement()
		if err != nil {
			return err
		}
		if expected.Active != x.replacing || expected.Pending != x.replacingPending {
			return changed
		}
		if _, ok := db.Attempts[s.scope()]; ok || db.Pickup[s.scope()] != nil {
			return failure("PICKUP_PENDING")
		}
		db.Attempts[s.scope()] = pairingAttempt{x.other.Account, x.device}
		return nil
	})
}

// Persist the claim and key before collection. Staging a verified child
// consumes the local claim in the same atomic replacement of the vault.
type pickup struct {
	Issuer, Claim, Key, ID, Secret []byte
	Replacing, ReplacingPending    string
}

func (p *pickup) wipe() { clear(p.Key); clear(p.Secret); clear(p.Claim) }
func (t *tunnel) collect(ctx context.Context, v *vault) (*device, error) {
	if err := t.clock.require(); err != nil {
		return nil, err
	}
	p := v.snapshot().Pickup[t.site.scope()]
	if p == nil || len(p.Claim) != 32 || len(p.Key) != 32 || len(p.Secret) != 160 || len(p.ID) != 32 {
		return nil, invalid
	}
	issuer, err := t.core.verify(p.Issuer)
	if err != nil {
		return nil, err
	}
	approved := identityReplacement{p.Replacing, p.ReplacingPending}
	checkTarget := func(db *database) error {
		current := db.Pickup[t.site.scope()]
		attempt := db.Attempts[t.site.scope()]
		if current == nil || !bytes.Equal(current.Claim, p.Claim) || !bytes.Equal(attempt.Account, issuer.Account) || !bytes.Equal(attempt.Device, p.ID) {
			return changed
		}
		expected, err := db.Accounts[t.site.slot(issuer.Account)].replacement()
		if err != nil {
			return err
		}
		if expected != approved {
			return failure("REPLACEMENT_REQUIRED")
		}
		return nil
	}
	if err = checkTarget(v.snapshot()); err != nil {
		return nil, err
	}
	var box store.Pairing
	if e := t.post(ctx, "/pair/pickup", obj{"claim": p.Claim}, &box); e != nil {
		return nil, e
	}
	var account, root []byte
	var chain [][]byte
	if fields(p.Issuer, &account, &root, &chain) != nil || !bytes.Equal(account, box.Account) || !bytes.Equal(root, box.Root) || len(box.Chain) != len(chain)+1 ||
		!slices.EqualFunc(chain, box.Chain[:len(chain)], bytes.Equal) || len(box.Box) != 60 {
		return nil, changed
	}
	secret, e := cryptBox(p.Key, box.Box, p.ID, false)
	if e != nil {
		return nil, e
	}
	d := &device{Account: box.Account, ID: p.ID, Root: box.Root, Chain: box.Chain, Secret: bytes.Clone(p.Secret), Sync: secret, Confirmed: true, Kind: "pair"}
	if e = t.core.verifyLocal(d); e != nil {
		d.wipe()
		return nil, e
	}
	e = v.update(func(db *database) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		if err := checkTarget(db); err != nil {
			return err
		}
		if err := db.slot(t.site, d.Account).savePending(d, approved); err != nil {
			return err
		}
		db.Pickup[t.site.scope()].wipe()
		delete(db.Pickup, t.site.scope())
		return nil
	})
	if e != nil {
		d.wipe()
		return nil, e
	}
	return d, nil
}
