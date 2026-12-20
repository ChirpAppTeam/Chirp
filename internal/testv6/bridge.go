// Package testv6 drives real native clients through the shared C ABI in tests.
package testv6

import (
	"bytes"
	"encoding/binary"
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"sync"
	"testing"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
)

func requireNative(t *testing.T) {
	t.Helper()
	if testing.Short() {
		t.Skip("skipping Rust integration test in short mode")
	}
}

func BuildBridge(t *testing.T) string {
	t.Helper()
	requireNative(t)
	root := must(filepath.Abs("../.."))
	native := filepath.Join(root, "Client/apple/MLS/native")
	// The tunnel and room tests use real deadlines. Run the same optimized
	// crypto as the apps, including during the two Argon2id backup operations.
	var cmd *exec.Cmd
	var lib string
	if runtime.GOOS == "windows" {
		// Use the Windows toolchain and the same Rust DLL as Build-Native.ps1.
		const triple = "x86_64-pc-windows-msvc"
		target := filepath.Join(root, ".build/winui-native")
		cmd = exec.Command("cargo", "rustc", "--locked", "--target", triple, "--release", "--lib",
			"--manifest-path", filepath.Join(native, "Cargo.toml"), "--target-dir", target, "--crate-type", "cdylib")
		cmd.Dir = filepath.Join(root, "Client/windows")
		lib = filepath.Join(target, triple, "release/chirp_mls_native.dll.lib")
	} else {
		target := filepath.Join(root, ".build/mls-native")
		cmd = exec.Command("cargo", "build", "--release", "--locked", "--manifest-path", filepath.Join(native, "Cargo.toml"))
		cmd.Dir = root
		cmd.Env = append(os.Environ(), "CARGO_HOME="+filepath.Join(root, ".build/cargo-home"), "CARGO_TARGET_DIR="+target)
		lib = filepath.Join(target, "release/libchirp_mls_native.a")
	}
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("building Rust core: %v\n%s", err, out)
	}
	exe := filepath.Join(t.TempDir(), "bridge")
	if runtime.GOOS == "windows" {
		exe += ".exe"
		// Keep each test's DLL next to its executable, even on a different volume.
		const dll = "chirp_mls_native.dll"
		data := must(os.ReadFile(filepath.Join(filepath.Dir(lib), dll)))
		check(t, os.WriteFile(filepath.Join(filepath.Dir(exe), dll), data, 0600))
	}
	args := []string{"-std=c11", "-Wall", "-Werror", "-I" + filepath.Join(native, "include"), filepath.Join(root, "internal/testv6/testdata/bridge.c"), lib, "-o", exe}
	if runtime.GOOS == "darwin" {
		args = append(args, "-framework", "Security", "-framework", "CoreFoundation", "-framework", "AudioToolbox")
	} else if runtime.GOOS != "windows" {
		args = append(args, "-ldl", "-lpthread", "-lm")
	}
	if out, err := exec.Command("cc", args...).CombinedOutput(); err != nil {
		t.Fatalf("linking public C ABI: %v\n%s", err, out)
	}
	return exe
}

type Bridge struct {
	mu     sync.Mutex
	closed bool
	t      *testing.T
	in     io.Writer
	out    io.Reader
}

func frame(b []byte) []byte  { return append(binary.BigEndian.AppendUint32(nil, uint32(len(b))), b...) }
func scalar(n uint64) []byte { return binary.BigEndian.AppendUint64(nil, n) }
func Launch(t *testing.T, exe string, site identity.Site) *Bridge {
	t.Helper()
	cmd := exec.Command(exe)
	in := must(cmd.StdinPipe())
	out := must(cmd.StdoutPipe())
	cmd.Stderr = os.Stderr
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	bridge := &Bridge{t: t, in: in, out: out}
	// Close the child process, even on a failed assertion.
	t.Cleanup(func() {
		bridge.mu.Lock()
		defer bridge.mu.Unlock()
		bridge.closed = true
		_, _ = in.Write(make([]byte, 4))
		_ = in.Close()
		if err := cmd.Wait(); err != nil {
			t.Errorf("native process: %v", err)
		}
	})
	if _, err := in.Write(append(frame(site.SID[:]), frame([]byte(site.Origin))...)); err != nil {
		t.Fatal(err)
	}
	return bridge
}

func (c *Bridge) Call(op uint32, args ...[]byte) ([]byte, bool) {
	c.t.Helper()
	v, ok, err := c.exchange(op, args...)
	if err != nil {
		c.t.Fatal(err)
	}
	return v, ok
}

func (c *Bridge) exchange(op uint32, args ...[]byte) ([]byte, bool, error) {
	out, ok, err := c.callRaw(op, args...)
	if op == 102 && ok {
		// The local adapter prefixes only authenticated inbound frames.
		// This metadata is never sent to another client.
		if len(out) <= 40 || binary.BigEndian.Uint64(out[32:40]) == 0 {
			return nil, false, errors.New("missing native voice source")
		}
		out = out[40:]
	}
	return out, ok, err
}

func (c *Bridge) openVoice(from, wire, round []byte, limit uint64) []byte {
	c.t.Helper()
	out, ok, err := c.callRaw(102, from, wire)
	check(c.t, err)
	if !ok || len(out) <= 40 || !bytes.Equal(out[:32], round) {
		c.t.Fatal("wrong authenticated voice source")
	}
	if ms := binary.BigEndian.Uint64(out[32:40]); ms == 0 || ms > limit {
		c.t.Fatalf("invalid voice source lifetime %d ms", ms)
	}
	return out[40:]
}

func (c *Bridge) callRaw(op uint32, args ...[]byte) ([]byte, bool, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return nil, false, io.ErrClosedPipe
	}
	msg := binary.BigEndian.AppendUint32(nil, op)
	msg = binary.BigEndian.AppendUint32(msg, uint32(len(args)))
	for _, a := range args {
		msg = append(msg, frame(a)...)
	}
	if _, err := c.in.Write(msg); err != nil {
		return nil, false, err
	}
	var header [8]byte
	if _, err := io.ReadFull(c.out, header[:]); err != nil {
		return nil, false, err
	}
	status := int32(binary.BigEndian.Uint32(header[:4]))
	n := binary.BigEndian.Uint32(header[4:])
	if n > 1<<20 || status != 0 && status != -1 && status != -2 {
		return nil, false, errors.New("invalid ABI result")
	}
	out := make([]byte, n)
	if _, err := io.ReadFull(c.out, out); err != nil {
		return nil, false, err
	}
	if status == -2 {
		return nil, false, errors.New("native bridge reported an internal failure")
	}
	return out, status == 0, nil
}

func (c *Bridge) OK(op uint32, args ...[]byte) []byte {
	c.t.Helper()
	v, ok := c.Call(op, args...)
	if !ok {
		c.t.Fatalf("native operation %d rejected: %s", op, v)
	}
	return v
}

func (c *Bridge) Reject(op uint32, args ...[]byte) {
	c.t.Helper()
	if _, ok := c.Call(op, args...); ok {
		c.t.Fatalf("native operation %d accepted invalid input", op)
	}
}

func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}
