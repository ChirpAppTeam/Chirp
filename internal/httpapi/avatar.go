package httpapi

import (
	"bytes"
	"context"
	"errors"
	"image"
	"image/draw"
	"image/png"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

// 240 pixels cover the 78 pt preview at 3×. Even random RGBA pixels fit
// the control tunnel without a second resize.
const avatarSize = 240

var errInvalidAvatar = errors.New("invalid avatar image")
var errAvatarBusy = errors.New("avatar processor unavailable")

func (s *Server) processAvatar(ctx context.Context, data []byte) ([]byte, error) {
	select {
	case s.avatarProcessing <- struct{}{}:
		defer func() { <-s.avatarProcessing }()
	default:
		return nil, errAvatarBusy
	}
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	return normalizeAvatar(ctx, data)
}

// Image codecs read compressed input synchronously. Check the deadline at reads
// and between stages so canceled work never outlives its processing slot.
type avatarReader struct {
	ctx context.Context
	src *bytes.Reader
}

func (r avatarReader) Read(p []byte) (int, error) {
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}
	return r.src.Read(p)
}

// Only the client crops and scales. Rebuild the PNG from visible 8-bit
// pixels so uploaded metadata and hidden RGB under zero alpha are discarded.
func normalizeAvatar(ctx context.Context, data []byte) ([]byte, error) {
	if len(data) == 0 || len(data) > store.MaxAvatarBytes {
		return nil, errInvalidAvatar
	}
	input := avatarReader{ctx: ctx, src: bytes.NewReader(data)}
	cfg, format, err := image.DecodeConfig(input)
	if deadlineErr := ctx.Err(); deadlineErr != nil {
		return nil, deadlineErr
	}
	if err != nil || format != "png" || cfg.Width != avatarSize || cfg.Height != avatarSize {
		return nil, errInvalidAvatar
	}

	input.src.Reset(data)
	src, err := png.Decode(input)
	if deadlineErr := ctx.Err(); deadlineErr != nil {
		return nil, deadlineErr
	}
	if err != nil || src.Bounds() != image.Rect(0, 0, avatarSize, avatarSize) {
		return nil, errInvalidAvatar
	}
	dst := image.NewRGBA(src.Bounds())
	draw.Draw(dst, dst.Bounds(), src, image.Point{}, draw.Src)
	var output bytes.Buffer
	if err := png.Encode(&output, dst); err != nil {
		return nil, err
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if output.Len() > store.MaxAvatarBytes {
		return nil, errInvalidAvatar
	}
	return output.Bytes(), nil
}
