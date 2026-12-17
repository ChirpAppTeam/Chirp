package store

import (
	"bytes"
	"context"
	"errors"
	"math"
	"testing"
	"time"
)

func TestStatusTargetsSnapshot(t *testing.T) {
	s := openTestStore(t)
	f := registered(t, s)
	ctx := t.Context()
	if got, err := s.StatusTargets(ctx, "other"); !errors.Is(err, ErrDenied) || got != nil {
		t.Fatal("directory without a login", err)
	}
	tx, err := s.beginWrite(ctx)
	requireOK(t, err)
	defer tx.Rollback()
	_, err = tx.ExecContext(ctx, "UPDATE members SET root=randomblob(2592)")
	requireOK(t, err)
	read, cancel := context.WithTimeout(ctx, time.Second)
	defer cancel()
	got, err := s.StatusTargets(read, "original")
	requireOK(t, err)
	if len(got) != 1 || !bytes.Equal(got[0].Account, f.device.Account[:]) || !bytes.Equal(got[0].Root, f.root) ||
		len(got[0].Devices) != 1 || !bytes.Equal(got[0].Devices[0], f.device.ID[:]) {
		t.Fatal("incorrect committed snapshot")
	}
	requireOK(t, tx.Rollback())
	_, err = s.db.ExecContext(ctx, `INSERT INTO members(id,root,display_name,display_name_key,active)
		VALUES(?,randomblob(2592),'empty','empty',1)`, randomID("", 32))
	requireOK(t, err)
	if got, err = s.StatusTargets(ctx, "original"); !errors.Is(err, ErrInvalid) || got != nil {
		t.Fatal("silently omitted active account with no device", err)
	}
}

func TestPairDeliveryLifetime(t *testing.T) {
	for _, end := range []string{"expiry", "restart", "login", "revocation"} {
		t.Run(end, func(t *testing.T) {
			ctx := t.Context()
			s := openTestStore(t)
			owner, request := firstRequest(t, s)
			parent := approveFirst(t, s, owner, request)
			child := pairSecond(t, s, parent)
			check := func(box, revoked bool) {
				t.Helper()
				var cert []byte
				var claim, sealed, denied bool
				requireOK(t, s.db.QueryRowContext(ctx, `SELECT cert,claim IS NOT NULL,pair_box IS NOT NULL,
					EXISTS(SELECT 1 FROM revocations WHERE device=devices.id)
					FROM devices WHERE id=?`, child.device.ID[:]).Scan(&cert, &claim, &sealed, &denied))
				if !bytes.Equal(cert, child.cert) || claim != box || sealed != box || denied != revoked {
					t.Fatalf("unexpected enrollment or delivery state: claim=%v box=%v revoked=%v", claim, sealed, denied)
				}
			}
			// Collection alone leaves the box available for another pickup.
			requireOK(t, s.prunePairings(ctx, time.Now()))
			check(true, false)
			switch end {
			case "expiry":
				requireOK(t, s.prunePairings(ctx, time.Now().Add(PairingLifetime)))
			case "restart":
				path := s.Path()
				requireOK(t, s.Close())
				var err error
				s, err = Open(ctx, path)
				requireOK(t, err)
				defer s.Close()
				requireOK(t, s.ResetRuntime(ctx))
			case "revocation":
				statement, err := parent.device.Revoke(parent.signing, child.device)
				requireOK(t, err)
				requireOK(t, s.Revoke(ctx, parent.site, "original", child.device.ID[:], statement))
				check(false, true)
				return
			}
			if end != "login" {
				check(false, false)
			}
			// A device that saved its keys can still complete its first login.
			p, mac := child.proof(t, s, false)
			requireOK(t, s.Finish(ctx, "child", p, mac, false))
			check(false, false)
		})
	}
}

func TestSyncReadUsesCommittedSnapshotDuringWrite(t *testing.T) {
	s := openTestStore(t)
	registered(t, s)
	ctx := t.Context()
	result, err := s.Sync(ctx, "original", &Sync{Sealed: secret(60)})
	requireOK(t, err)
	tx, err := s.beginWrite(ctx)
	requireOK(t, err)
	defer tx.Rollback()
	_, err = tx.ExecContext(ctx, "UPDATE account_sync SET version=version+1,sealed=randomblob(60)")
	requireOK(t, err)
	read, cancel := context.WithTimeout(ctx, time.Second)
	defer cancel()
	got, err := s.Sync(read, "original", nil)
	requireOK(t, err)
	if got.Version != result.Version || !bytes.Equal(got.Sealed, result.Sealed) {
		t.Fatal("Sync observed an uncommitted write")
	}
}

func TestSyncVersionExhaustion(t *testing.T) {
	s := openTestStore(t)
	registered(t, s)
	ctx := t.Context()
	_, err := s.Sync(ctx, "original", &Sync{Sealed: secret(28)})
	requireOK(t, err)
	_, err = s.db.ExecContext(ctx, "UPDATE account_sync SET version=?", math.MaxInt64-1)
	requireOK(t, err)
	last, err := s.Sync(ctx, "original", &Sync{Version: math.MaxInt64 - 1, Sealed: secret(28)})
	requireOK(t, err)
	if last.Version != math.MaxInt64 {
		t.Fatal("last version was not committed")
	}
	if _, err = s.Sync(ctx, "original", &Sync{Version: math.MaxInt64, Sealed: secret(28)}); !errors.Is(err, ErrInvalid) {
		t.Fatal("exhaustion", err)
	}
	got, err := s.Sync(ctx, "original", nil)
	requireOK(t, err)
	if got.Version != last.Version || !bytes.Equal(got.Sealed, last.Sealed) {
		t.Fatal("last version changed")
	}
}
