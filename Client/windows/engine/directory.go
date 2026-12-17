//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"io"
	"time"

	"github.com/fxamacker/cbor/v2"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpapi"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

const (
	directoryInvalid failure = "DIRECTORY_INVALID"
	directoryLimit   failure = "DIRECTORY_LIMIT"
)

type directoryReader struct {
	snapshot []byte
	accounts []store.StatusAccount
	seen     map[[32]byte]bool
	parts    int
	self     bool
	ended    bool
}

func (d *directoryReader) accept(raw []byte, own *device) error {
	var p httpapi.DirectoryPart
	if unpack(raw, &p) != nil {
		var end httpapi.DirectoryEnd
		if unpack(raw, &end) != nil || end.Kind != "end" {
			return directoryInvalid
		}
		if end.Index > httpapi.MaxDirectoryParts || end.Accounts > store.MaxDirectoryAccounts || end.Devices > store.MaxDirectoryDevices {
			return directoryLimit
		}
		if !d.self || !bytes.Equal(end.Snapshot, d.snapshot) || end.Index != d.parts ||
			end.Accounts != len(d.accounts) || end.Devices != len(d.seen) {
			return directoryInvalid
		}
		d.ended = true
		return nil
	}
	if d.parts >= httpapi.MaxDirectoryParts || len(p.Devices) > httpapi.DirectoryPartDevices ||
		len(d.seen)+len(p.Devices) > store.MaxDirectoryDevices {
		return directoryLimit
	}
	if p.Kind != "account" || len(p.Snapshot) != 32 || p.Index != d.parts || len(p.Account) != 32 ||
		len(p.Root) != 2592 || len(p.Devices) == 0 {
		return directoryInvalid
	}
	if d.parts == 0 {
		d.snapshot = p.Snapshot
	} else if !bytes.Equal(p.Snapshot, d.snapshot) {
		return directoryInvalid
	}
	d.parts++
	var last *store.StatusAccount
	if n := len(d.accounts); n > 0 {
		last = &d.accounts[n-1]
	}
	if last == nil || bytes.Compare(last.Account, p.Account) < 0 {
		if len(d.accounts) == store.MaxDirectoryAccounts {
			return directoryLimit
		}
		d.accounts = append(d.accounts, store.StatusAccount{Account: p.Account, Root: p.Root})
		last = &d.accounts[len(d.accounts)-1]
	} else if !bytes.Equal(last.Account, p.Account) || !bytes.Equal(last.Root, p.Root) ||
		len(last.Devices)%httpapi.DirectoryPartDevices != 0 {
		return directoryInvalid
	}
	if p.Offset != len(last.Devices) {
		return directoryInvalid
	}
	for _, id := range p.Devices {
		n := len(last.Devices)
		if len(id) != 32 || d.seen[[32]byte(id)] || n != 0 && bytes.Compare(last.Devices[n-1], id) >= 0 {
			return directoryInvalid
		}
		if bytes.Equal(id, own.ID) {
			if !bytes.Equal(own.Account, p.Account) {
				return directoryInvalid
			}
			if !bytes.Equal(own.Root, p.Root) {
				return changed
			}
			d.self = true
		}
		d.seen[[32]byte(id)] = true
		last.Devices = append(last.Devices, id)
	}
	return nil
}

func readDirectory(ctx context.Context, body io.Reader, own *device) ([]store.StatusAccount, error) {
	d := directoryReader{seen: make(map[[32]byte]bool)}
	var buf [httpapi.MaxDirectoryItem]byte
	used, total := 0, 0
	deadline, timed := ctx.Deadline()
	for {
		// Count bytes when read, even if they only form a partial CBOR
		// header. Leave room for a real EOF probe at the exact byte limit.
		n, readErr := body.Read(buf[used:min(len(buf), used+httpapi.MaxDirectoryBytes-total+1)])
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if timed && !time.Now().Before(deadline) {
			return nil, context.DeadlineExceeded
		}
		total += n
		if total > httpapi.MaxDirectoryBytes {
			return nil, directoryLimit
		}
		tail := buf[:used+n]
		for len(tail) > 0 {
			if d.ended {
				return nil, directoryInvalid
			}
			var raw cbor.RawMessage
			rest, err := dec.UnmarshalFirst(tail, &raw)
			if err == io.ErrUnexpectedEOF {
				if len(tail) == len(buf) {
					return nil, directoryLimit
				}
				break
			}
			if err != nil {
				return nil, directoryInvalid
			}
			if err = d.accept(raw, own); err != nil {
				return nil, err
			}
			tail = rest
		}
		used = copy(buf[:], tail)
		if readErr != nil {
			if readErr != io.EOF {
				return nil, readErr
			}
			if !d.ended {
				return nil, directoryInvalid
			}
			return d.accounts, nil
		}
	}
}
