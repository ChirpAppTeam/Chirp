package httprequest

import (
	"bytes"
	"errors"

	"github.com/fxamacker/cbor/v2"
)

var ErrCBOR = errors.New("invalid deterministic CBOR")
var encoder, decoder = modes()

func modes() (cbor.EncMode, cbor.DecMode) {
	e, err := cbor.CoreDetEncOptions().EncMode()
	if err != nil {
		panic(err)
	}
	d, err := (cbor.DecOptions{DupMapKey: cbor.DupMapKeyEnforcedAPF, IndefLength: cbor.IndefLengthForbidden, TagsMd: cbor.TagsForbidden,
		MaxNestedLevels: 16, MaxMapPairs: 32, MaxArrayElements: 32, ExtraReturnErrors: cbor.ExtraDecErrorUnknownField}).DecMode()
	if err != nil {
		panic(err)
	}
	return e, d
}

func Encode(value any) ([]byte, error) { return encoder.Marshal(value) }
func Decode(wire []byte, dst any) error {
	if decoder.Unmarshal(wire, dst) != nil {
		return ErrCBOR
	}
	canonical, err := encoder.Marshal(dst)
	if err != nil || !bytes.Equal(canonical, wire) {
		return ErrCBOR
	}
	return nil
}
