package store

import (
	"context"
	"crypto/sha512"
	"encoding/hex"
	"errors"
	"slices"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
)

// Only public material crosses the boundary from the offline initializer.
type DemoAccount struct {
	Name string
	ID   [32]byte
	Root []byte
}

type DemoRoots [3][sha512.Size384]byte

type demoRecovery struct {
	site  identity.Site
	roots DemoRoots
}

func (d *demoRecovery) allows(site identity.Site, root []byte) bool {
	return d != nil && d.site == site && slices.Contains(d.roots[:], sha512.Sum384(root))
}

// SeedDemo consumes the same one-time gate as Bootstrap. No placeholder
// device or session is created. Each client must prove its own device key.
func (s *Store) SeedDemo(ctx context.Context, i Instance, accounts [3]DemoAccount) error {
	tx, err := s.beginWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err = changed(tx.ExecContext(ctx, `UPDATE registration_settings SET admin_bootstrapped=1
		WHERE id=1 AND admin_bootstrapped=0 AND closed=0
		AND EXISTS(SELECT 1 FROM instance WHERE generation=1 AND sid=? AND origin=? AND root=?)
		AND NOT EXISTS(SELECT 1 FROM members) AND NOT EXISTS(SELECT 1 FROM requests)
		AND NOT EXISTS(SELECT 1 FROM retired_identifiers)`, i.Site.SID[:], i.Site.Origin, i.Root)); err != nil {
		return err
	}
	for j, account := range accounts {
		name, err := parseNickname(account.Name)
		if err != nil {
			return err
		}
		id := hex.EncodeToString(account.ID[:])
		if _, err = tx.ExecContext(ctx, `INSERT INTO members(id,root,display_name,display_name_key,is_admin)
			VALUES(?,?,?,?,?)`, id, account.Root, name.name, name.key, j == 0); err != nil {
			return err
		}
		if _, err = tx.ExecContext(ctx, "INSERT INTO registered_keys VALUES(?,?)", account.Root, id); err != nil {
			return err
		}
	}
	return tx.Commit()
}

// EnableDemoRecovery is called only at startup, before the gateway starts.
// Deleted demo users must stay deleted even across service restarts.
func (s *Store) EnableDemoRecovery(ctx context.Context, site identity.Site, roots DemoRoots) error {
	var adminRoot []byte
	err := s.db.QueryRowContext(ctx, `SELECT root FROM members WHERE is_admin AND enabled
		AND EXISTS(SELECT 1 FROM instance WHERE sid=? AND origin=?)
		AND EXISTS(SELECT 1 FROM registration_settings WHERE admin_bootstrapped)`, site.SID[:], site.Origin).Scan(&adminRoot)
	if err != nil {
		return err
	}
	if roots[0] != sha512.Sum384(adminRoot) {
		return errors.New("demo administrator does not match this site")
	}
	s.demo = &demoRecovery{site: site, roots: roots}
	return nil
}
