//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"os"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

type readAfterRecord struct {
	r         *bytes.Reader
	interrupt context.CancelFunc
}

func (r *readAfterRecord) Read(b []byte) (int, error) {
	if r.r.Len() <= recordSize+16 && r.interrupt != nil {
		r.interrupt()
		r.interrupt = nil
	}
	return r.r.Read(b)
}

// The first authenticated record has already been written to a temporary
// file. A revoked room, a cancelled save, or a bad tail must discard it.
func TestInterruptedExport(t *testing.T) {
	data := bytes.Repeat([]byte{0x49}, recordSize*2)
	d := descriptor{
		Version: 6, SID: id(), Session: id(), Room: "tea", Sender: hx(id()), Roster: digest(id()),
		ID: hx(id()[:16]), Key: id(), Digest: make([]byte, 48), Name: "测试.bin", Size: int64(len(data)),
	}
	var encrypted bytes.Buffer
	sum, err := d.transform(t.Context(), bytes.NewReader(data), &encrypted, true, nil)
	check(t, err)
	d.Digest = sum
	for _, scenario := range []string{"leave", "revoked", "bad tail", "bad digest"} {
		t.Run(scenario, func(t *testing.T) {
			dir := t.TempDir()
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			room, revoke := context.WithCancel(t.Context())
			defer revoke()
			ciphertext := bytes.Clone(encrypted.Bytes())
			r := &readAfterRecord{r: bytes.NewReader(ciphertext)}
			item := d
			want := noRoom
			switch scenario {
			case "leave":
				r.interrupt = cancel
			case "revoked":
				r.interrupt = revoke
			case "bad tail":
				ciphertext[len(ciphertext)-1] ^= 1
				want = cacheFailed
			case "bad digest":
				item.Digest = make([]byte, len(d.Digest))
				want = cacheFailed
			}
			if name, err := item.export(ctx, room, r, dir, nil); !errors.Is(err, want) || name != "" || r.interrupt != nil {
				t.Fatalf("export result %q, %v", name, err)
			}
			list, err := os.ReadDir(dir)
			check(t, err)
			if len(list) != 0 {
				t.Fatal("partial export left behind")
			}
		})
	}
}

func TestAppleAttachment(t *testing.T) {
	raw, e := os.ReadFile("../../../internal/testv6/testdata/attachment.cbor")
	check(t, e)
	var vector [3][]byte
	check(t, unpack(raw, &vector))
	seed := func(i byte) []byte { return bytes.Repeat([]byte{i}, 32) }
	roster := rosterHash([]store.Place{{Entry: hx(seed(3)), Account: hx(seed(4)), Device: seed(5)}, {Entry: hx(seed(6)), Account: hx(seed(7)), Device: seed(8)}})
	var d descriptor
	check(t, unpack(vector[0], &d))
	if !d.valid() || !bytes.Equal(d.Roster, roster) || d.Name != "像素.png" || d.MIME != "image/png" {
		t.Fatal("Apple descriptor")
	}
	_, e = d.thumbnail(d.Thumbnail, false, nil)
	check(t, e)
	_, e = d.transform(t.Context(), bytes.NewReader(vector[1]), io.Discard, false, nil)
	check(t, e)
	d.Thumbnail[0] ^= 1
	if _, e = d.thumbnail(d.Thumbnail, false, nil); e == nil {
		t.Fatal("thumbnail tag")
	}
	check(t, unpack(vector[2], &d))
	if d.records() != 2 || !d.valid() || d.Thumbnail != nil {
		t.Fatal("record count")
	}
	src := bytes.Repeat([]byte{0x5a}, recordSize+1)
	var out bytes.Buffer
	hash, e := d.transform(t.Context(), bytes.NewReader(src), &out, true, nil)
	check(t, e)
	if !bytes.Equal(hash, d.Digest) || int64(out.Len()) != d.ciphertextSize() {
		t.Fatal("nonzero record counter or short tail")
	}
	out.Bytes()[1] ^= 1
	d.Digest = digest(out.Bytes())
	if _, e = d.transform(t.Context(), &out, io.Discard, false, nil); e == nil {
		t.Fatal("digest alone authorized content")
	}
	for _, v := range []string{"CON.txt", "a.zip:stream", "../b.exe", "A\\x", "LPT1", "file. ", "a\\u202etest"} {
		if saveName(v) == v {
			t.Fatal("unsafe file name")
		}
	}
}
