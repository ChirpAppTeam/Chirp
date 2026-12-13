package store

import (
	"bytes"
	"context"
	"testing"
	"time"
)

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
