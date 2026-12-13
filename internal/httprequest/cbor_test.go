package httprequest

import (
	"bytes"
	"errors"
	"testing"
)

func TestDeterministicCBORRoundTripAndRejectsNonCanonicalInput(t *testing.T) {
	type payload struct {
		Room  string `cbor:"room"`
		Index int64  `cbor:"index,omitempty"`
	}
	wire, err := Encode(payload{Room: "friends", Index: 3})
	if err != nil {
		t.Fatal(err)
	}
	var got payload
	if err := Decode(wire, &got); err != nil || got.Room != "friends" || got.Index != 3 {
		t.Fatalf("unexpected decode: %+v, err=%v", got, err)
	}

	// Trailing bytes, unknown fields, tags, indefinite-length maps and non-canonical
	// key order must all fail with ErrCBOR.
	badInputs := [][]byte{
		append(bytes.Clone(wire), 0x00),
		// {"room":"friends","extra":1}
		append([]byte{0xa2, 0x64}, append([]byte("room"), append([]byte{0x67}, append([]byte("friends"), 0x65, 'e', 'x', 't', 'r', 'a', 0x01)...)...)...),
		// Indefinite-length empty map: 0xbf 0xff
		{0xbf, 0xff},
		// CBOR tag 1 around empty map: 0xc1 0xa0
		{0xc1, 0xa0},
		// Non-canonical key ordering: {"room":"a","id":"b"} ("room" len 4 before "id" len 2)
		{0xa2, 0x64, 'r', 'o', 'o', 'm', 0x61, 'a', 0x62, 'i', 'd', 0x61, 'b'},
	}
	for i, bad := range badInputs {
		var dst struct {
			ID   string `cbor:"id,omitempty"`
			Room string `cbor:"room,omitempty"`
		}
		if err := Decode(bad, &dst); !errors.Is(err, ErrCBOR) {
			t.Fatalf("case %d accepted invalid CBOR: %v", i, err)
		}
	}
}
