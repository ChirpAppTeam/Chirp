package httpapi

import (
	"bytes"
	"context"
	"errors"
	"image"
	"image/color"
	"image/jpeg"
	"image/png"
	"math/rand/v2"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func encodePNG(t testing.TB, src image.Image) []byte {
	t.Helper()
	var data bytes.Buffer
	if err := png.Encode(&data, src); err != nil {
		t.Fatal(err)
	}
	return data.Bytes()
}

func photoPNG(t testing.TB) []byte {
	t.Helper()
	src := image.NewNRGBA(image.Rect(0, 0, avatarSize, avatarSize))
	rng := rand.New(rand.NewPCG(1, 2))
	for i := range src.Pix {
		src.Pix[i] = byte(rng.Uint32())
	}
	src.SetNRGBA(0, 0, color.NRGBA{R: 255})
	src.SetNRGBA(1, 0, color.NRGBA{G: 255, A: 255})
	return encodePNG(t, src)
}

func TestAvatarRebuildsPixelsWithinTunnelLimit(t *testing.T) {
	t.Parallel()
	upload := append(photoPNG(t), "private metadata"...)
	data, err := normalizeAvatar(t.Context(), upload)
	if err != nil {
		t.Fatal(err)
	}
	if len(data) > store.MaxAvatarBytes || bytes.Contains(data, []byte("private metadata")) {
		t.Fatal("expected a bounded, re-encoded PNG")
	}
	got, err := png.Decode(bytes.NewReader(data))
	if err != nil {
		t.Fatal(err)
	}
	if got.Bounds() != image.Rect(0, 0, 240, 240) {
		t.Fatalf("unexpected size %v", got.Bounds())
	}
	if color.NRGBAModel.Convert(got.At(0, 0)) != (color.NRGBA{}) ||
		color.NRGBAModel.Convert(got.At(1, 0)) != (color.NRGBA{G: 255, A: 255}) {
		t.Fatal("expected transparent pixels to be cleared and visible detail to be retained")
	}
}

func TestAvatarRequiresExactPNG(t *testing.T) {
	t.Parallel()
	var jpg bytes.Buffer
	if err := jpeg.Encode(&jpg, image.NewRGBA(image.Rect(0, 0, 240, 240)), nil); err != nil {
		t.Fatal(err)
	}
	valid := photoPNG(t)
	for name, data := range map[string][]byte{
		"jpeg":         jpg.Bytes(),
		"rectangle":    encodePNG(t, image.NewRGBA(image.Rect(0, 0, 240, 241))),
		"wrong square": encodePNG(t, image.NewRGBA(image.Rect(0, 0, 512, 512))),
		"truncated":    valid[:len(valid)/2],
		"too large":    append(valid, make([]byte, store.MaxAvatarBytes+1-len(valid))...),
	} {
		if _, err := normalizeAvatar(t.Context(), data); !errors.Is(err, errInvalidAvatar) {
			t.Errorf("%s: got %v", name, err)
		}
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := normalizeAvatar(ctx, valid); !errors.Is(err, context.Canceled) {
		t.Fatalf("canceled processing: %v", err)
	}
}
