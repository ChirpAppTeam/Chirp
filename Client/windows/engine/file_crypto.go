//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/sha512"
	"encoding/binary"
	"io"
	"path/filepath"
	"strings"
	"unicode"
	"unicode/utf8"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

const (
	recordSize           = 256 << 10
	maxThumb             = 6 << 10
	maxImage             = 20 << 20
	maxFile              = 100 << 20
	fileInvalid  failure = "ATTACHMENT_INVALID"
	fileQuota    failure = "ATTACHMENT_QUOTA"
	fileBusy     failure = "ATTACHMENT_BUSY"
	fileConflict failure = "ATTACHMENT_CONFLICT"
	fileExpired  failure = "ATTACHMENT_EXPIRED"
	cacheFailed  failure = "ATTACHMENT_CACHE_FAILED"
	writeFailed  failure = "FILE_WRITE_FAILED"
	markFailed   failure = "FILE_ORIGIN_UNAVAILABLE"
)

type descriptor struct {
	_                      struct{} `cbor:",toarray"`
	Version                uint64
	SID, Session           []byte
	Room, Sender           string
	Roster                 []byte
	ID, Name, MIME         string
	Size                   int64
	Digest, Key, Thumbnail []byte
}

func (d *descriptor) records() int64        { return max(1, (d.Size+recordSize-1)/recordSize) }
func (d *descriptor) ciphertextSize() int64 { return d.Size + 16*d.records() }
func (d *descriptor) image() bool {
	switch d.MIME {
	case "image/jpeg", "image/png", "image/gif", "image/webp", "image/heic", "image/heif":
		return true
	}
	return false
}
func (d *descriptor) valid() bool {
	return d.Version == 6 && len(d.SID) == 32 && len(d.Session) == 32 && store.ValidRoomID(d.Room) && key(d.Sender) != nil && len(d.Roster) == 48 && store.ValidAttachmentID(d.ID) &&
		len(d.Name) >= 1 && len(d.Name) <= 255 && utf8.ValidString(d.Name) && d.Name != "." && d.Name != ".." && !strings.ContainsAny(d.Name, "/\\\u2028\u2029") && strings.IndexFunc(d.Name, unicode.IsControl) < 0 &&
		len(d.MIME) <= 100 && utf8.ValidString(d.MIME) && strings.IndexFunc(d.MIME, unicode.IsControl) < 0 && d.Size >= 0 && d.Size <= maxFile && (!d.image() || d.Size <= maxImage) &&
		len(d.Digest) == 48 && len(d.Key) == 32 && (d.Thumbnail == nil || len(d.Thumbnail) >= 28 && len(d.Thumbnail) <= maxThumb)
}

// Never use a remote file name to select a folder or an alternate data stream.
func saveName(name string) string {
	name = strings.TrimRight(strings.Map(func(c rune) rune {
		if strings.ContainsRune("<>:\"/\\|?*", c) || unicode.IsControl(c) || unicode.Is(unicode.Cf, c) {
			return '_'
		}
		return c
	}, name), " .")
	stem, _, _ := strings.Cut(name, ".")
	switch strings.ToUpper(strings.TrimSpace(stem)) {
	case "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$":
		name = "_" + name
	default:
		u := strings.ToUpper(strings.TrimSpace(stem))
		if strings.HasPrefix(u, "COM") || strings.HasPrefix(u, "LPT") {
			if strings.Contains("0123456789¹²³", u[3:]) {
				name = "_" + name
			}
		}
	}
	if name == "" || len(name) > 255 || !filepath.IsLocal(name) || name != filepath.Base(name) {
		return "attachment.bin"
	}
	return name
}
func (d *descriptor) matches(r *admission, a *activeRound, sender string) bool {
	return a != nil && d.Room == r.room && d.Sender == sender && bytes.Equal(d.SID, r.l.t.site.SID) && bytes.Equal(d.Session, a.session) && bytes.Equal(d.Roster, a.audience)
}
func (d *descriptor) aad(index any) []byte {
	return array(d.Version, d.SID, d.Session, d.Room, d.Sender, d.Roster, d.ID, d.Size, index)
}
func (d *descriptor) thumbnail(data []byte, seal bool, log *clientLog) (result []byte, err error) {
	event := "thumbnailDecrypt"
	if seal {
		event = "thumbnailEncrypt"
	}
	finish := log.measure(logOp{"crypto", event})
	defer func() { finish(err) }()
	if len(data) > maxThumb || seal && len(data) > maxThumb-28 || !seal && len(data) < 28 {
		return nil, fileInvalid
	}
	k, e := hkdf.Key(sha512.New384, d.Key, []byte(d.ID), "chirp-v6-attachment-thumbnail", 32)
	if e != nil {
		return nil, fileInvalid
	}
	defer clear(k)
	v, e := cryptBox(k, data, d.aad("thumbnail"), seal)
	if e != nil {
		return nil, fileInvalid
	}
	return v, nil
}
func (d *descriptor) aead() (cipher.AEAD, error) {
	if !d.valid() {
		return nil, fileInvalid
	}
	c, e := aes.NewCipher(d.Key)
	if e != nil {
		return nil, fileInvalid
	}
	return cipher.NewGCM(c)
}
func recordNonce(i int64) []byte                 { return binary.BigEndian.AppendUint64(make([]byte, 4), uint64(i)) }
func (d *descriptor) recordLength(i int64) int64 { return min(recordSize, d.Size-i*recordSize) }
func (d *descriptor) openRecord(g cipher.AEAD, i int64, record []byte) ([]byte, error) {
	if i < 0 || i >= d.records() || int64(len(record)) != d.recordLength(i)+16 {
		return nil, fileInvalid
	}
	b, e := g.Open(nil, recordNonce(i), record, d.aad(i))
	if e != nil {
		return nil, fileInvalid
	}
	return b, nil
}

// Encrypt exactly once into a private, immutable ciphertext file. A resumed
// PUT reads those same bytes. Even an empty input produces one GCM tag.
func (d *descriptor) transform(ctx context.Context, src io.Reader, dst io.Writer, seal bool, log *clientLog) (sum []byte, err error) {
	event := "attachmentDecrypt"
	if seal {
		event = "attachmentEncrypt"
	}
	finish := log.measure(logOp{"crypto", event})
	defer func() { finish(err) }()
	g, e := d.aead()
	if e != nil {
		return nil, e
	}
	h := sha512.New384()
	buffer := make([]byte, recordSize+16)
	defer clear(buffer)
	for i := int64(0); i < d.records(); i++ {
		if e = ctx.Err(); e != nil {
			return nil, e
		}
		n := d.recordLength(i)
		if !seal {
			n += 16
		}
		b := buffer[:n]
		if _, e = io.ReadFull(src, b); e != nil {
			return nil, fileInvalid
		}
		var out []byte
		if seal {
			out = g.Seal(nil, recordNonce(i), b, d.aad(i))
			h.Write(out)
		} else {
			h.Write(b)
			out, e = d.openRecord(g, i, b)
			if e != nil {
				return nil, e
			}
		}
		count, err := dst.Write(out)
		clear(out)
		if err != nil || count != len(out) {
			if !seal {
				return nil, writeFailed
			}
			return nil, cacheFailed
		}
	}
	if n, e := src.Read(buffer[:1]); n != 0 || e != io.EOF {
		return nil, fileInvalid
	}
	if !seal && !bytes.Equal(d.Digest, h.Sum(nil)) {
		return nil, fileInvalid
	}
	return h.Sum(nil), ctx.Err()
}
