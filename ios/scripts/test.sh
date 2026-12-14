#!/usr/bin/env bash
# Headless iOS build and test driver: build, unit, ui and all, no Xcode GUI.
#
# Paths are resolved from this script's own location, so the modes work from any
# working directory, including a clean checkout of the repository root.
#
# Environment:
#   DEVELOPER_DIR   developer directory used by xcrun and xcodebuild. Must point
#                   at a full Xcode app (Command Line Tools alone cannot run
#                   xcodebuild or iOS simulators). Left untouched when set.
#   SIMULATOR_UDID  optional explicit simulator override; matched by exact
#                   string equality against the available iPhone UDIDs before
#                   xcodebuild is invoked.
#
# Every mode writes a fresh result bundle to ios/.build/TestResults/<mode>.xcresult.
# The selection logic below has its own headless regression:
# ./ios/scripts/test-simulator-selection.sh (stubbed xcrun and xcodebuild).
# See ios/README.md for prerequisites and simulator selection details.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IOS_DIR="$(dirname "$SCRIPT_DIR")"
PROJECT="$IOS_DIR/PhraseMatch.xcodeproj"
SCHEME="PhraseMatch"
BUILD_DIR="$IOS_DIR/.build"
DERIVED_DATA="$BUILD_DIR/DerivedData"
RESULTS_DIR="$BUILD_DIR/TestResults"

# Must match IPHONEOS_DEPLOYMENT_TARGET in PhraseMatch.xcodeproj: a simulator
# runtime older than the deployment target cannot run the app or its tests.
MIN_IOS_MAJOR=17

die() {
    printf 'error: %s\n' "$1" >&2
    exit 1
}

MODE="${1:-}"
case "$MODE" in
    build | unit | ui | all) ;;
    *) die "unknown mode '${MODE:-<none>}'; expected one of: build, unit, ui, all" ;;
esac

# Full Xcode only: DEVELOPER_DIR (or the system selection) must carry
# xcodebuild, otherwise no simulator mode can run at all.
if ! xcrun --find xcodebuild >/dev/null 2>&1; then
    die "no xcodebuild for DEVELOPER_DIR=${DEVELOPER_DIR:-<system selection>}; iOS builds need a full Xcode, e.g. DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer (or select it with xcode-select)"
fi

# Candidate simulators, decoded from the simctl JSON with the python3 that ships
# with Xcode: real JSON parsing, so indentation and the order of the keys within
# a device or a runtime group never affect the result. Eligible devices are
# available iPhones on installed iOS runtimes that meet the deployment target,
# sorted by runtime version descending - major, then minor, then patch compared
# numerically - ties broken by device name ascending and finally UDID ascending,
# so the choice is deterministic. Prints "<name>\t<udid>" lines, best first.
CANDIDATES_PY="$(cat <<'PY'
import json
import sys

min_major = int(sys.argv[1])
RUNTIME_PREFIX = "com.apple.CoreSimulator.SimRuntime.iOS-"
devices = json.load(sys.stdin).get("devices") or {}

eligible = []
version_len = 1
for runtime, runtime_devices in devices.items():
    if not runtime.startswith(RUNTIME_PREFIX):
        continue
    version = []
    for part in runtime[len(RUNTIME_PREFIX):].split("-"):
        if not part.isdigit():
            break
        version.append(int(part))
    if not version or version[0] < min_major:
        continue
    for device in runtime_devices or []:
        if "SimDeviceType.iPhone" not in str(device.get("deviceTypeIdentifier", "")):
            continue
        if not str(device.get("isAvailable", True)).lower() in ("true", "yes"):
            continue
        udid = device.get("udid") or ""
        if not udid:
            continue
        version_len = max(version_len, len(version))
        eligible.append((version, str(device.get("name") or ""), udid))

def sort_key(row):
    padded = row[0] + [0] * (version_len - len(row[0]))
    return tuple(-part for part in padded) + (row[1], row[2])

for version, name, udid in sorted(eligible, key=sort_key):
    print("%s\t%s" % (name, udid))
PY
)"

if ! device_list="$(xcrun simctl list devices available --json)"; then
    die "xcrun simctl list devices available --json failed; check the Xcode installation selected by DEVELOPER_DIR=${DEVELOPER_DIR:-<system selection>}"
fi

if ! runnable="$(printf '%s\n' "$device_list" | python3 -c "$CANDIDATES_PY" "$MIN_IOS_MAJOR")"; then
    die "could not decode the xcrun simctl list devices available --json output; check the Xcode installation selected by DEVELOPER_DIR=${DEVELOPER_DIR:-<system selection>}"
fi

if [ -z "$runnable" ]; then
    die "no available iPhone simulator with an installed iOS $MIN_IOS_MAJOR+ runtime; download one in Xcode (Settings - Platforms - iOS) or remove unavailable ones (xcrun simctl delete unavailable), or set SIMULATOR_UDID to an available iPhone UDID"
fi

if [ -n "${SIMULATOR_UDID:-}" ]; then
    # Exact string equality of the whole value: -F and -x stop grep from
    # reading the value as a regular expression, but grep still splits a
    # multiline override into one pattern per line, so backslash-newline-UDID
    # matched the UDID's line. python3 compares the complete override to each
    # eligible UDID with == instead, so only the exact string can pass.
    if ! printf '%s\n' "$runnable" | cut -f2 | python3 -c '
import sys

target = sys.argv[1]
sys.exit(0 if any(line.rstrip("\n") == target for line in sys.stdin) else 1)
' "$SIMULATOR_UDID"; then
        printf 'error: SIMULATOR_UDID=%s is not an available iPhone on an installed iOS %s+ runtime.\n' "$SIMULATOR_UDID" "$MIN_IOS_MAJOR" >&2
        printf 'error: destination platform=iOS Simulator,id=%s would be rejected by xcodebuild.\n' "$SIMULATOR_UDID" >&2
        printf 'error: usable iPhone UDIDs:\n' >&2
        printf '%s\n' "$runnable" | head -n 5 | awk -F'\t' '{ printf "  %s  %s\n", $1, $2 }' >&2
        printf 'error: unset SIMULATOR_UDID to select one automatically.\n' >&2
        exit 1
    fi
    SIMULATOR_UDID_CHOSEN="$SIMULATOR_UDID"
else
    SIMULATOR_UDID_CHOSEN="$(printf '%s\n' "$runnable" | head -n 1 | cut -f2)"
fi

SIMULATOR_NAME="$(printf '%s\n' "$runnable" | awk -F'\t' -v udid="$SIMULATOR_UDID_CHOSEN" '$2 == udid { print $1; exit }')"
printf 'Using simulator: %s (%s)\n' "$SIMULATOR_NAME" "$SIMULATOR_UDID_CHOSEN"

# Distinct bundle per mode, replaced on every run: xcodebuild refuses an existing
# -resultBundlePath, and a stale bundle would hide this run's results.
RESULT_BUNDLE="$RESULTS_DIR/$MODE.xcresult"
rm -rf "$RESULT_BUNDLE"
mkdir -p "$RESULTS_DIR"

# Run xcodebuild for the shared project/scheme/destination; the caller supplies
# the action and any test filter, so failures propagate through set -e.
xcodebuild_for_simulator() {
    xcodebuild \
        -project "$PROJECT" \
        -scheme "$SCHEME" \
        -configuration Debug \
        -destination "platform=iOS Simulator,id=$SIMULATOR_UDID_CHOSEN" \
        -derivedDataPath "$DERIVED_DATA" \
        "$@"
}

case "$MODE" in
    build)
        xcodebuild_for_simulator -resultBundlePath "$RESULT_BUNDLE" build
        ;;
    unit)
        xcodebuild_for_simulator -resultBundlePath "$RESULT_BUNDLE" -only-testing:PhraseMatchTests test
        ;;
    ui)
        xcodebuild_for_simulator -resultBundlePath "$RESULT_BUNDLE" -only-testing:PhraseMatchUITests test
        ;;
    # No filter: the shared scheme enables both test targets, and a
    # failure in either one fails this mode.
    all)
        xcodebuild_for_simulator -resultBundlePath "$RESULT_BUNDLE" test
        ;;
esac
printf 'Results: %s\n' "$RESULT_BUNDLE"
