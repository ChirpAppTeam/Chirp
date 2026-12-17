package testv6

import (
	"bytes"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

// Compile a test-only executable against the exact locked native sources.
// The extra module is a child of room so a cooperating recipient can preserve
// its own MLS join state for the offline reviewer. There is no corresponding
// export in the shipped Rust library and no runtime switch or network input.
// Both samples must pass the same checks, including the Apple attachment vector.
// This is a regression test. It cannot prove distributional indistinguishability.
// The authenticated /files/received exchange runs in TestTenMemberRoomSimulation.
func TestRoomDeniabilitySimulation(t *testing.T) {
	requireNative(t)
	root := must(filepath.Abs("../.."))
	native := filepath.Join(root, "Client/apple/MLS/native")
	dir := t.TempDir()
	src := filepath.Join(dir, "src")
	check(t, os.Mkdir(src, 0700))
	for _, name := range []string{"Cargo.lock", "Cargo.toml"} {
		data := must(os.ReadFile(filepath.Join(native, name)))
		if name == "Cargo.toml" {
			data = []byte(strings.Replace(string(data), "[lib]", "[lib]\npath = "+fmt.Sprintf("%q", filepath.Join(native, "src/lib.rs")), 1))
		}
		check(t, os.WriteFile(filepath.Join(dir, name), data, 0600))
	}
	for _, f := range must(os.ReadDir(filepath.Join(native, "src"))) {
		name := f.Name()
		origin := filepath.Join(native, "src", name)
		target := filepath.Join(src, name)
		if name == "room.rs" {
			code := fmt.Sprintf("include!(%q);\n#[path=%q] pub mod simulation;\n", origin, filepath.Join(root, "internal/testv6/deniability.rs"))
			check(t, os.WriteFile(target, []byte(code), 0600))
		} else if runtime.GOOS == "windows" {
			if f.IsDir() {
				check(t, os.CopyFS(target, os.DirFS(origin)))
			} else {
				check(t, os.WriteFile(target, must(os.ReadFile(origin)), 0600))
			}
		} else {
			check(t, os.Symlink(origin, target))
		}
	}
	// Cargo compiles modules relative to this local crate root. Use the
	// original declarations and append only an entry point for the experiment.
	code := append(must(os.ReadFile(filepath.Join(native, "src/lib.rs"))), []byte("\nfn main(){room::simulation::experiment()}\n")...)
	check(t, os.WriteFile(filepath.Join(src, "main.rs"), code, 0600))
	cmd := exec.CommandContext(t.Context(), "cargo", "run", "--quiet", "--locked", "--manifest-path", filepath.Join(dir, "Cargo.toml"))
	cmd.Dir = root
	if runtime.GOOS == "windows" {
		cmd.Dir = filepath.Join(root, "Client/windows")
		cmd.Args = append(cmd.Args, "--release", "--target", "x86_64-pc-windows-msvc", "--target-dir", filepath.Join(root, ".build/room-security-rust"))
	} else {
		cmd.Env = append(os.Environ(), "CARGO_HOME="+filepath.Join(root, ".build/cargo-home"), "CARGO_TARGET_DIR="+filepath.Join(root, ".build/mls-native"))
	}
	var log bytes.Buffer
	cmd.Stderr = &log
	out, err := cmd.Output()
	if err != nil {
		t.Fatalf("native transcript experiment: %v\n%s", err, log.String())
	}
	defer clear(out)
	verifyVoiceSample(t, out)
	t.Log("\n" + strings.TrimSpace(log.String()))
}
