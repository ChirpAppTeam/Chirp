//go:build windows && amd64

package main

import (
	"golang.org/x/sys/windows"
	"unsafe"
)

func protect(data []byte, encrypt bool) ([]byte, error) {
	if len(data) == 0 || len(data) > 32<<20 {
		return nil, storeError
	}
	input := windows.DataBlob{Size: uint32(len(data)), Data: &data[0]}
	var output windows.DataBlob
	var err error
	if encrypt {
		err = windows.CryptProtectData(&input, nil, nil, 0, nil, windows.CRYPTPROTECT_UI_FORBIDDEN, &output)
	} else {
		err = windows.CryptUnprotectData(&input, nil, nil, 0, nil, windows.CRYPTPROTECT_UI_FORBIDDEN, &output)
	}
	if err != nil {
		return nil, storeError
	}
	defer windows.LocalFree(windows.Handle(unsafe.Pointer(output.Data)))
	raw := unsafe.Slice(output.Data, output.Size)
	defer clear(raw)
	return append([]byte(nil), raw...), nil
}
