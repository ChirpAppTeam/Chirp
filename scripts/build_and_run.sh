#!/usr/bin/env bash
set -euo pipefail

CHIRP_RUN_MODE="${1:-run}"
case "$CHIRP_RUN_MODE" in
  run|--debug|--logs|--telemetry|--verify) ;;
  *) echo "usage: $0 [--debug|--logs|--telemetry|--verify]" >&2; exit 2 ;;
esac

CHIRP_ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$CHIRP_ROOT_DIR"
pkill -x Chirp >/dev/null 2>&1 || true

if [[ "$CHIRP_RUN_MODE" == --debug ]]; then
  ./scripts/package-apple.sh macos-lldb
  exec lldb -- "$CHIRP_ROOT_DIR/.build/macos-lldb/Chirp.app/Contents/MacOS/Chirp"
fi

./scripts/package-apple.sh macos
CHIRP_APP_BUNDLE="$CHIRP_ROOT_DIR/Client/apple/dist/macos/Chirp.app"
/usr/bin/open "$CHIRP_APP_BUNDLE"
case "$CHIRP_RUN_MODE" in
  --logs) exec /usr/bin/log stream --info --style compact --predicate 'process == "Chirp"' ;;
  --telemetry) exec /usr/bin/log stream --info --style compact --predicate 'subsystem == "cn.youzifeile.chirp"' ;;
  --verify)
    CHIRP_LAUNCHED_PID=
    for ((attempt = 0; attempt < 40; attempt++)); do
      while IFS= read -r candidate; do
        if [[ "$(ps -ww -p "$candidate" -o comm=)" == "$CHIRP_APP_BUNDLE/Contents/MacOS/Chirp" ]]; then
          CHIRP_LAUNCHED_PID="$candidate"
          break
        fi
      done < <(pgrep -x Chirp || true)
      [[ -n "$CHIRP_LAUNCHED_PID" ]] && break
      sleep 0.25
    done
    if [[ -z "$CHIRP_LAUNCHED_PID" ]]; then
      echo 'Chirp did not start. Check ~/Library/Logs/DiagnosticReports/Chirp-*.ips.' >&2
      exit 1
    fi
    for ((attempt = 0; attempt < 40; attempt++)); do
      if ! kill -0 "$CHIRP_LAUNCHED_PID" 2>/dev/null || \
        [[ "$(ps -ww -p "$CHIRP_LAUNCHED_PID" -o comm=)" != "$CHIRP_APP_BUNDLE/Contents/MacOS/Chirp" ]]; then
        echo 'Chirp exited during launch verification. Check ~/Library/Logs/DiagnosticReports/Chirp-*.ips.' >&2
        exit 1
      fi
      sleep 0.25
    done
    echo "Chirp build and launch verified: PID $CHIRP_LAUNCHED_PID stayed running for 10 seconds."
    ;;
esac
