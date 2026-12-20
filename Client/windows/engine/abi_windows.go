//go:build windows && amd64

package main

import (
	"golang.org/x/sys/windows"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"time"
	"unsafe"
)

// Windows x64 passes 16/24-byte structures by reference, including
// ChirpBytes, ChirpBuffer and ChirpFrameReceipt passed by value in C.
type inputSpan struct {
	p *byte
	n uintptr
}
type outputSpan struct {
	p      *byte
	n, cap uintptr
}
type reference struct{ addr uintptr }
type handle = *reference

func owned(addr uintptr) handle {
	if addr == 0 {
		return nil
	}
	return &reference{addr}
}
func span(b []byte) inputSpan { return inputSpan{unsafe.SliceData(b), uintptr(len(b))} }

var api map[string]*windows.Proc
var loadNative = sync.OnceValue(func() bool {
	exe, err := os.Executable()
	if err != nil {
		return false
	}
	name := filepath.Join(filepath.Dir(exe), "chirp_mls_native.dll")
	h, err := windows.LoadLibraryEx(name, 0, windows.LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR|windows.LOAD_LIBRARY_SEARCH_SYSTEM32)
	if err != nil {
		return false
	}
	dll := &windows.DLL{Name: name, Handle: h}
	methods := map[string]*windows.Proc{}
	for _, fn := range []string{"chirp_mls_new", "chirp_mls_free", "chirp_mls_call", "chirp_mls_buffer_free", "chirp_voice_acquire", "chirp_voice_binding_release", "chirp_voice_bind", "chirp_voice_unbind", "chirp_voice_permitted", "chirp_voice_intent", "chirp_voice_revoke", "chirp_voice_release", "chirp_voice_frame", "chirp_voice_valid", "chirp_voice_valid_source", "chirp_voice_take_switch_drops"} {
		proc, e := dll.FindProc(fn)
		if e != nil {
			dll.Release()
			return false
		}
		methods[fn] = proc
	}
	api = methods
	return true
})

// By-value aggregate temporaries must be 16-byte aligned even though Go
// only promises machine-word alignment. Keep referenced bytes pinned across
// the synchronous call. No address is retained by the library.
type temporary [4]uintptr

func (v *temporary) aligned() unsafe.Pointer {
	p := unsafe.Pointer(v)
	return unsafe.Add(p, -uintptr(p)&15)
}
func abiNew(sid, origin []byte) handle {
	if !loadNative() {
		return nil
	}
	var pins runtime.Pinner
	defer pins.Unpin()
	pins.Pin(unsafe.SliceData(sid))
	pins.Pin(unsafe.SliceData(origin))
	a, b := new(temporary).aligned(), new(temporary).aligned()
	*(*inputSpan)(a), *(*inputSpan)(b) = span(sid), span(origin)
	h, _, _ := api["chirp_mls_new"].Call(uintptr(a), uintptr(b))
	runtime.KeepAlive(sid)
	runtime.KeepAlive(origin)
	return owned(h)
}
func abiFree(h handle) { api["chirp_mls_free"].Call(h.addr) }
func abiCall(h handle, op uint32, args [][]byte) ([]byte, int32) {
	if len(args) > 6 {
		return nil, -1
	}
	var a [6]inputSpan
	for i, b := range args {
		a[i] = span(b)
	}
	var out outputSpan
	result, _, _ := api["chirp_mls_call"].Call(h.addr, uintptr(op), uintptr(unsafe.Pointer(&a[0])), uintptr(len(args)), uintptr(unsafe.Pointer(&out)))
	runtime.KeepAlive(args)
	if out.p != nil {
		defer func() {
			p := new(temporary).aligned()
			*(*outputSpan)(p) = out
			api["chirp_mls_buffer_free"].Call(uintptr(p))
		}()
		if out.n > out.cap || out.n > 1<<20 {
			return nil, -2
		}
		if int32(result) == 0 {
			return append([]byte{}, unsafe.Slice(out.p, out.n)...), 0
		}
	}
	return nil, int32(result)
}
func abiAcquire(h handle) handle { v, _, _ := api["chirp_voice_acquire"].Call(h.addr); return owned(v) }
func abiRevoke(v handle)         { api["chirp_voice_revoke"].Call(v.addr) }
func abiRelease(v handle)        { api["chirp_voice_release"].Call(v.addr) }
func abiIntent(v handle, mic, listen bool) int32 {
	r, _, _ := api["chirp_voice_intent"].Call(v.addr, uintptr(flag(mic)), uintptr(flag(listen)))
	return int32(r)
}
func abiBind(v handle, entry []byte, tx bool) handle {
	if len(entry) != 32 {
		return nil
	}
	b, _, _ := api["chirp_voice_bind"].Call(v.addr, uintptr(unsafe.Pointer(unsafe.SliceData(entry))), uintptr(flag(tx)))
	return owned(b)
}
func abiUnbind(b handle) {
	api["chirp_voice_unbind"].Call(b.addr)
	api["chirp_voice_binding_release"].Call(b.addr)
}
func abiPermitted(b handle) bool {
	r, _, _ := api["chirp_voice_permitted"].Call(b.addr)
	return int32(r) == 1
}
func abiValid(b handle, token receipt) bool {
	p := new(temporary).aligned()
	*(*receipt)(p) = token
	r, _, _ := api["chirp_voice_valid"].Call(b.addr, uintptr(p))
	return int32(r) == 1
}
func abiValidSource(b handle, token receipt) ([32]byte, uint64, int32) {
	var round [32]byte
	var ms uint64
	p := new(temporary).aligned()
	*(*receipt)(p) = token
	rc, _, _ := api["chirp_voice_valid_source"].Call(b.addr, uintptr(p), uintptr(unsafe.Pointer(&round)), uintptr(unsafe.Pointer(&ms)))
	return round, ms, int32(rc)
}
func abiFrame(b handle, round, input, output []byte) (int, receipt, int32) {
	var n uintptr
	var token receipt
	if round != nil && len(round) != 32 {
		return 0, token, frameInternal
	}
	rc, _, _ := api["chirp_voice_frame"].Call(b.addr, uintptr(unsafe.Pointer(unsafe.SliceData(round))), uintptr(unsafe.Pointer(unsafe.SliceData(input))), uintptr(len(input)), uintptr(unsafe.Pointer(unsafe.SliceData(output))), uintptr(len(output)), uintptr(unsafe.Pointer(&n)), uintptr(unsafe.Pointer(&token)))
	return int(n), token, int32(rc)
}
func abiDrops(v handle, on bool) uint64 {
	r, _, _ := api["chirp_voice_take_switch_drops"].Call(v.addr, uintptr(flag(on)))
	return uint64(r)
}

// Same sleep-inclusive clock as Rust and the desktop. GetTickCount64 can
// stand still for an entire scheduler tick across a short exchange.
var interruptTime = windows.NewLazySystemDLL("api-ms-win-core-realtime-l1-1-1.dll").NewProc("QueryInterruptTimePrecise")

func continuousTime() time.Duration {
	var units uint64
	interruptTime.Call(uintptr(unsafe.Pointer(&units)))
	return time.Duration(units * 100)
}
