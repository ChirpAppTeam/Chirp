#!/bin/sh
# Run after prepare-mls.sh on Apple Silicon. No microphone or relay.
set -eu
cd "$(dirname "$0")/.."
case "${1:-current}" in
current)
    CHIRP_VOICE_BENCH=1 swift test -c release --package-path Client/apple/Voice --filter syntheticVoiceRoundTrip
    export CARGO_HOME="$PWD/.build/cargo-home" CARGO_TARGET_DIR="$PWD/.build/mls-native"
    CHIRP_VOICE_BENCH=1 cargo test --locked --release --manifest-path Client/apple/MLS/native/Cargo.toml synthetic_delivery -- --nocapture
    ;;
baseline)
    # Read the original implementation only into a temporary offline harness.
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    git show 9a64e83e3bfeefe1a65ac2d79a6ee225f13a21b2:Client/apple/Voice/ChirpVoiceKeys.swift >"$tmp/legacy.swift"
    cat >"$tmp/main.swift" <<'SWIFT'
import Foundation
let k = ChirpVoiceKeys(salt: Data("LKFrameEncryptionKey".utf8), authorized: { true })
k.install(Data(repeating: 1, count: 32), for: "a", index: 0)
k.activate(0)
let input = Data(repeating: 0xf8, count: 60)
var samples = [[UInt64]](repeating: [], count: 4)
var previous: UInt64 = 0
for i in 0..<1900 {
    let t = DispatchTime.now().uptimeNanoseconds
    let wire = k.seal(input, from: "a")!
    let u = DispatchTime.now().uptimeNanoseconds
    precondition(wire.count == 90 && k.open(wire, from: "a") == .audio(input))
    let v = DispatchTime.now().uptimeNanoseconds
    if i >= 100 {
        samples[0].append(u-t)
        samples[1].append(v-u)
        samples[2].append(v-t)
        samples[3].append(u-previous)
    }
    previous = u
    Thread.sleep(forTimeInterval: 0.020)
}
for (name,a) in zip(["tx","rx","total","interval"], samples) {
    print(name,"count",a.count,"mean/p99/max ns",a.reduce(0,+)/UInt64(a.count),a.sorted()[a.count*99/100],a.max()!)
}
SWIFT
    swiftc -O "$tmp/legacy.swift" "$tmp/main.swift" -o "$tmp/bench"
    "$tmp/bench"
    ;;
*) echo "usage: sh scripts/bench-voice.sh [current|baseline]" >&2; exit 2 ;;
esac
