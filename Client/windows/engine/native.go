//go:build windows || (darwin && cgo && chirp_native)

package main

import (
	"sync"
)

const (
	accountNew     = 1
	deviceNew      = 2
	signPublic     = 3
	kemPublic      = 4
	issue          = 5
	verifyDevice   = 6
	revokeDevice   = 7
	verifyRevoke   = 8
	backupKey      = 11
	restoreKey     = 12
	tlsStart       = 20
	tlsFeed        = 21
	tlsDrain       = 22
	tlsSend        = 23
	tlsBinding     = 24
	loginProof     = 25
	tlsClose       = 26
	verifyStatus   = 27
	onlineExpiry   = 28
	sasStart       = 30
	sasReply       = 31
	sasReceive     = 32
	sasCode        = 33
	sasConfirm     = 34
	sasFinish      = 35
	sasCancel      = 36
	candidateStart = 37
	candidateReply = 38
	roomEnter      = 40
	pairStart      = 41
	pairReply      = 42
	pairFinish     = 43
	removeEntry    = 44
	roomLeave      = 45
	retire         = 46
	prepare        = 50
	consent        = 51
	build          = 52
	activate       = 53
	discard        = 54
	chatText       = 57
	chatFile       = 58
	chatOpen       = 59
	verifyReady    = 60
	roundStart     = 63
	permitBegin    = 64
	permitFinish   = 65
	authBegin      = 66
	authFinish     = 67
	switchBegin    = 68
	suspend        = 69
	trustSet       = 70
	trustReady     = 71
	trustCheck     = 72
	trustView      = 73

	rotateChallenge = 74
	rotateReport    = 75
	rotateActivate  = 76
)
const (
	frameOK        = 0
	frameExhausted = 5
	frameInternal  = 6
)

type receipt struct{ generation, until uint64 }

// The context owns TLS, authentication, SAS and one admission. Each API
// exchange is sequenced by its owner. Close waits for outstanding calls;
// independently retained voice objects are retired by the media owner.
type core struct {
	lifetime sync.RWMutex
	ptr      handle
	failed   bool
}

func newCore(s site) (*core, error) {
	if len(s.SID) != 32 || len(s.Origin) == 0 {
		return nil, invalid
	}
	p := abiNew(s.SID, []byte(s.Origin))
	if p == nil {
		return nil, nativeError
	}
	return &core{ptr: p}, nil
}
func (c *core) close() {
	c.lifetime.Lock()
	defer c.lifetime.Unlock()
	if c.ptr != nil {
		abiFree(c.ptr)
		c.ptr = nil
	}
}
func (c *core) voice() handle {
	c.lifetime.RLock()
	defer c.lifetime.RUnlock()
	if c.ptr == nil || c.failed {
		return nil
	}
	return abiAcquire(c.ptr)
}
func (c *core) call(op uint32, args ...[]byte) ([]byte, error) {
	c.lifetime.RLock()
	if c.ptr == nil || c.failed {
		c.lifetime.RUnlock()
		return nil, nativeError
	}
	out, rc := abiCall(c.ptr, op, args)
	c.lifetime.RUnlock()
	if rc == -2 {
		c.lifetime.Lock()
		c.failed = true
		c.lifetime.Unlock()
		return nil, nativeError
	}
	if rc != 0 {
		return nil, invalid
	}
	return out, nil
}
func (c *core) run(op uint32, args ...[]byte) error { b, e := c.call(op, args...); clear(b); return e }
func flag(v bool) byte {
	if v {
		return 1
	}
	return 0
}
