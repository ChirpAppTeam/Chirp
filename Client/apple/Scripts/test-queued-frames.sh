#!/bin/sh
# The fixture includes the production bridge and simulates both WebRTC queues.
set -eu
cd "$(dirname "$0")/../../.."
apple=Client/apple
framework="$PWD/.build/apple-packages/artifacts/webrtc-xcframework/LiveKitWebRTC/LiveKitWebRTC.xcframework/macos-arm64_x86_64"
headers="$apple/Vendor/client-sdk-swift-2.21.0/Sources/ChirpVoiceReceiver/webrtc-headers"
if [ ! -d "$headers" ] || [ ! -d "$framework/LiveKitWebRTC.framework" ]; then
    echo "Prepare LiveKit and resolve the Apple project packages first (see $apple/README.md)." >&2
    exit 1
fi
work=$(mktemp -d "$PWD/.build/apple-queue.XXXXXX")
trap 'rm -rf "$work"' EXIT
xcrun clang++ -std=c++20 -arch arm64 -fobjc-arc -DWEBRTC_MAC -DWEBRTC_POSIX \
    -D_LIBCPP_ABI_ENABLE_UNIQUE_PTR_TRIVIAL_ABI -DNDEBUG \
    -I "$apple/Voice/include" -isystem "$headers" \
    -F "$framework" -framework LiveKitWebRTC -framework Foundation \
    -Xlinker -rpath -Xlinker "$framework" \
    "$apple/MediaChecks/Native/QueuedFrames.mm" -o "$work/queued"
"$work/queued"
