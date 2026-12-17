package httpapi

import (
	"context"
	"crypto/rand"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httprequest"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

const (
	DirectoryTimeout     = 12 * time.Second
	DirectoryPartDevices = 32
	MaxDirectoryParts    = 2304
	MaxDirectoryItem     = 4096
	MaxDirectoryBytes    = 8 << 20
)

type DirectoryPart struct {
	Kind     string `cbor:"kind"`
	Snapshot []byte `cbor:"snapshot"`
	Index    int    `cbor:"index"`
	Offset   int    `cbor:"offset"`
	store.StatusAccount
}

type DirectoryEnd struct {
	Kind     string `cbor:"kind"`
	Snapshot []byte `cbor:"snapshot"`
	Index    int    `cbor:"index"`
	Accounts int    `cbor:"accounts"`
	Devices  int    `cbor:"devices"`
}

// Keep individual encodings so every limit, including the end item, is
// checked before committing a 200, without a second large contiguous copy.
type directorySequence [][]byte

func encodeDirectory(ctx context.Context, accounts []store.StatusAccount) (directorySequence, error) {
	snapshot := make([]byte, 32)
	rand.Read(snapshot)
	var seq directorySequence
	remaining := MaxDirectoryBytes
	add := func(v any) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		b, err := httprequest.Encode(v)
		if err != nil {
			return err
		}
		if len(b) > MaxDirectoryItem || len(b) > remaining {
			return store.ErrDirectoryLimit
		}
		remaining -= len(b)
		seq = append(seq, b)
		return nil
	}
	devices := 0
	for _, a := range accounts {
		devices += len(a.Devices)
		for offset := 0; offset < len(a.Devices); offset += DirectoryPartDevices {
			if len(seq) == MaxDirectoryParts {
				return nil, store.ErrDirectoryLimit
			}
			part := DirectoryPart{Kind: "account", Snapshot: snapshot, Index: len(seq), Offset: offset, StatusAccount: a}
			part.Devices = a.Devices[offset:min(offset+DirectoryPartDevices, len(a.Devices))]
			if err := add(part); err != nil {
				return nil, err
			}
		}
	}
	if err := add(DirectoryEnd{Kind: "end", Snapshot: snapshot, Index: len(seq), Accounts: len(accounts), Devices: devices}); err != nil {
		return nil, err
	}
	return seq, nil
}
