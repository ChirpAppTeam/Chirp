//go:build darwin && cgo && chirp_native

package main

/*
#cgo CFLAGS: -I${SRCDIR}/../../apple/MLS/native/include
#cgo LDFLAGS: ${SRCDIR}/../../../.build/mls-native/release/libchirp_mls_native.a -framework Security -framework CoreFoundation -framework AudioToolbox
#include "ChirpMLSNative.h"
*/
import "C"
import (
	"runtime"
	"time"
	"unsafe"
)

// Host-only adapter for testing the same Go engine with the shared static
// library. No substitute cryptography, credentials or Windows SDK required.
type handle = unsafe.Pointer

func ptr(b []byte) *C.uint8_t          { return (*C.uint8_t)(unsafe.Pointer(unsafe.SliceData(b))) }
func span(b []byte) C.ChirpBytes       { return C.ChirpBytes{ptr: ptr(b), len: C.size_t(len(b))} }
func abiNew(sid, origin []byte) handle { return handle(C.chirp_mls_new(span(sid), span(origin))) }
func abiFree(h handle)                 { C.chirp_mls_free((*C.ChirpMLSContext)(h)) }
func abiCall(h handle, op uint32, args [][]byte) ([]byte, int32) {
	var p runtime.Pinner
	defer p.Unpin()
	a := make([]C.ChirpBytes, len(args))
	for i, b := range args {
		if len(b) > 0 {
			p.Pin(&b[0])
			a[i] = span(b)
		}
	}
	var out C.ChirpBuffer
	code := C.chirp_mls_call((*C.ChirpMLSContext)(h), C.uint32_t(op), unsafe.SliceData(a), C.size_t(len(a)), &out)
	if out.ptr != nil {
		defer C.chirp_mls_buffer_free(out)
		if out.len > out.capacity || out.len > 1<<20 {
			return nil, -2
		}
		if code == 0 {
			return C.GoBytes(unsafe.Pointer(out.ptr), C.int(out.len)), 0
		}
	}
	return nil, int32(code)
}
func abiAcquire(h handle) handle { return handle(C.chirp_voice_acquire((*C.ChirpMLSContext)(h))) }
func abiRevoke(v handle)         { C.chirp_voice_revoke((*C.ChirpVoiceSession)(v)) }
func abiRelease(v handle)        { C.chirp_voice_release((*C.ChirpVoiceSession)(v)) }
func abiIntent(v handle, mic, listen bool) int32 {
	return int32(C.chirp_voice_intent((*C.ChirpVoiceSession)(v), C.uint8_t(flag(mic)), C.uint8_t(flag(listen))))
}
func abiBind(v handle, entry []byte, tx bool) handle {
	if len(entry) != 32 {
		return nil
	}
	return handle(C.chirp_voice_bind((*C.ChirpVoiceSession)(v), ptr(entry), C.uint8_t(flag(tx))))
}
func abiUnbind(b handle) {
	C.chirp_voice_unbind((*C.ChirpVoiceBinding)(b))
	C.chirp_voice_binding_release((*C.ChirpVoiceBinding)(b))
}
func abiPermitted(b handle) bool { return C.chirp_voice_permitted((*C.ChirpVoiceBinding)(b)) == 1 }
func abiValid(b handle, token receipt) bool {
	return C.chirp_voice_valid((*C.ChirpVoiceBinding)(b), C.ChirpFrameReceipt{generation: C.uint64_t(token.generation), until: C.uint64_t(token.until)}) == 1
}
func abiValidSource(b handle, token receipt) ([32]byte, uint64, int32) {
	var round [32]byte
	var ms C.uint64_t
	r := C.ChirpFrameReceipt{generation: C.uint64_t(token.generation), until: C.uint64_t(token.until)}
	rc := C.chirp_voice_valid_source((*C.ChirpVoiceBinding)(b), r, ptr(round[:]), &ms)
	return round, uint64(ms), int32(rc)
}
func abiFrame(b handle, round, input, output []byte) (int, receipt, int32) {
	var n C.size_t
	var r C.ChirpFrameReceipt
	if round != nil && len(round) != 32 {
		return 0, receipt{}, frameInternal
	}
	rc := C.chirp_voice_frame((*C.ChirpVoiceBinding)(b), ptr(round), ptr(input), C.size_t(len(input)), ptr(output), C.size_t(len(output)), &n, &r)
	return int(n), receipt{uint64(r.generation), uint64(r.until)}, int32(rc)
}
func abiDrops(v handle, on bool) uint64 {
	return uint64(C.chirp_voice_take_switch_drops((*C.ChirpVoiceSession)(v), C.uint8_t(flag(on))))
}

var started = time.Now()

func continuousTime() time.Duration { return time.Since(started) }
