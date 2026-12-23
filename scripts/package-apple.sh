#!/usr/bin/env bash
# Build local Release apps or a Mac App Store package. Never install or upload.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

usage() { echo "usage: $0 ios|macos|both|macos-lldb|macos-store" >&2; exit 2; }
[[ $# == 1 ]] || usage
case "$1" in
  ios|both) : "${CHIRP_IOS_TEAM_ID:?Set CHIRP_IOS_TEAM_ID for iOS development signing}" ;;
  macos|macos-lldb|macos-store) ;;
  *) usage ;;
esac

python3 scripts/prepare-livekit-swift.py
python3 scripts/prepare-rnnoise.py
sh scripts/prepare-mls.sh

package_app() (
  local platform="$1" scheme destination derived products team postprocess=YES
  local output="$PWD/Client/apple/dist/$1" log="$PWD/.build/$1-build-run.log"
  local -a signing
  if [[ "$platform" == ios ]]; then
    scheme=Chirp-iOS
    destination=generic/platform=iOS
    if [[ -n "${CHIRP_IOS_DEVICE_ID:-}" ]]; then
      destination="platform=iOS,id=$CHIRP_IOS_DEVICE_ID"
    fi
    derived=.build/DerivedData-ios-device
    products=Release-iphoneos
    team="$CHIRP_IOS_TEAM_ID"
  else
    scheme=Chirp-macOS
    destination=platform=macOS,arch=arm64
    derived=.build/DerivedData-mac
    products=Release
    team="${CHIRP_MACOS_TEAM_ID:-}"
    if [[ "$platform" == macos-lldb ]]; then
      # Keep the development debugger entitlement and symbols out of dist.
      postprocess=NO
      derived=.build/DerivedData-mac-lldb
      output="$PWD/.build/macos-lldb"
    fi
  fi

  if [[ -n "$team" ]]; then
    signing=(-allowProvisioningUpdates -allowProvisioningDeviceRegistration
      CODE_SIGN_STYLE=Automatic "CODE_SIGN_IDENTITY=Apple Development" "DEVELOPMENT_TEAM=$team")
  else
    # A local ad-hoc Mac build cannot use the team-scoped keychain group.
    python3 - <<'PY'
from pathlib import Path
import plistlib
source = Path('Client/apple/macOS/Chirp.entitlements')
entitlements = plistlib.loads(source.read_bytes())
entitlements.pop('keychain-access-groups', None)
Path('.build/macos-adhoc.entitlements').write_bytes(plistlib.dumps(entitlements))
PY
    signing=(CODE_SIGN_STYLE=Manual CODE_SIGN_IDENTITY=- DEVELOPMENT_TEAM= ENABLE_HARDENED_RUNTIME=NO
      "CODE_SIGN_ENTITLEMENTS=$PWD/.build/macos-adhoc.entitlements")
  fi

  # Run the strip step inside Xcode, after dSYM generation and before signing.
  # Keep coverage enabled for the schemes' test actions.
  echo "Building $scheme (Release)..."
  if ! xcodebuild -project Client/apple/Chirp.xcodeproj -scheme "$scheme" \
    -configuration Release -destination "$destination" -derivedDataPath "$derived" \
    -clonedSourcePackagesDirPath .build/apple-packages -disableAutomaticPackageResolution \
    -onlyUsePackageVersionsFromResolvedFile ENABLE_CODE_COVERAGE=NO \
    ARCHS=arm64 SWIFT_OPTIMIZATION_LEVEL=-Osize DEAD_CODE_STRIPPING=YES \
    DEPLOYMENT_POSTPROCESSING="$postprocess" STRIP_INSTALLED_PRODUCT="$postprocess" \
    "${signing[@]}" CODE_SIGNING_ALLOWED=YES CODE_SIGNING_REQUIRED=YES \
    build > "$log" 2>&1; then
    tail -n 60 "$log" >&2
    return 1
  fi

  # Xcode can embed universal macOS frameworks even for an arm64-only app.
  # Verify the finished copy before replacing the previous working bundle.
  mkdir -p "$output"
  local stage
  stage="$(mktemp -d "$output/.package.XXXXXXXX")"
  cleanup_stage() {
    if [[ -d "$stage/previous.app" && ! -e "$output/Chirp.app" ]]; then
      mv "$stage/previous.app" "$output/Chirp.app" || return 1
    fi
    rm -rf "$stage"
  }
  trap cleanup_stage EXIT
  local built="$derived/Build/Products/$products/Chirp.app"
  if [[ "$platform" != ios ]]; then
    ditto --arch arm64 "$built" "$stage/Chirp.app"
  else
    ditto "$built" "$stage/Chirp.app"
  fi
  if [[ -z "$team" ]]; then
    # An incremental ad-hoc build can retain a previous runtime flag.
    codesign --force --sign - --options 0 --timestamp=none \
      --preserve-metadata=entitlements "$stage/Chirp.app"
  fi
  codesign --verify --deep --strict "$stage/Chirp.app"
  if [[ "$platform" != ios ]]; then
    python3 Client/apple/Scripts/prepare-macos-resource-bundles.py --verify "$stage/Chirp.app/Contents/Resources"
  fi
  if [[ -d "$output/Chirp.app" ]]; then
    mv "$output/Chirp.app" "$stage/previous.app"
  fi
  mv "$stage/Chirp.app" "$output/Chirp.app"
  echo "Packaged $output/Chirp.app"
)

case "$1" in
  both) package_app ios; package_app macos ;;
  macos-store) exec python3 scripts/package-macos-store.py ;;
  *) package_app "$1" ;;
esac
