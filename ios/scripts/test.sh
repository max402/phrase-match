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
#   SIMULATOR_UDID  optional explicit simulator override; validated against the
#                   available iPhone devices before xcodebuild is invoked.
#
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

# Candidate simulators: available iPhones on an installed runtime new enough for
# the deployment target. Emitted as "<sort key>\t<name>\t<udid>", newest runtime
# first, then by device name, so the choice is deterministic.
candidates() {
    awk -v min_major="$MIN_IOS_MAJOR" '
        function value(line,     pos, val) {
            pos = index(line, "\" : ")
            if (pos == 0) return ""
            val = substr(line, pos + 4)
            sub(/,[[:space:]]*$/, "", val)
            gsub(/^[[:space:]]+/, "", val)
            gsub(/[[:space:]]+$/, "", val)
            sub(/^"/, "", val)
            sub(/"$/, "", val)
            return val
        }
        function emit(    inverted_major, inverted_minor, parts) {
            if (udid == "" || major == "") return
            if (available != "true") return
            if (device !~ /SimDeviceType[.]iPhone/) return
            if (major + 0 < min_major + 0) return
            inverted_major = 999 - (major + 0)
            inverted_minor = 999 - (minor + 0)
            printf "%03d%03d\t%s\t%s\n", inverted_major, inverted_minor, name, udid
        }
        index($0, "com.apple.CoreSimulator.SimRuntime.") > 0 && index($0, " : [") > 0 {
            emit()
            runtime = substr($0, index($0, "com.apple.CoreSimulator.SimRuntime.") + 35)
            gsub(/[^A-Za-z0-9._-]/, "", runtime)
            major = ""
            minor = "0"
            if (substr(runtime, 1, 4) == "iOS-") {
                split(substr(runtime, 5), parts, "-")
                if (parts[1] ~ /^[0-9]+$/) major = parts[1]
                if (parts[2] ~ /^[0-9]+$/) minor = parts[2]
            }
            udid = ""
            available = ""
            device = ""
            name = ""
            next
        }
        /^[[:space:]]*"udid"[[:space:]]*:/ {
            emit()
            udid = value($0)
            available = ""
            device = ""
            name = ""
            next
        }
        /^[[:space:]]*"isAvailable"[[:space:]]*:/ { available = value($0); next }
        /^[[:space:]]*"deviceTypeIdentifier"[[:space:]]*:/ { device = value($0); next }
        /^[[:space:]]*"name"[[:space:]]*:/ { name = value($0); next }
        END { emit() }
    '
}

if ! device_list="$(xcrun simctl list devices available --json)"; then
    die "xcrun simctl list devices available --json failed; check the Xcode installation selected by DEVELOPER_DIR=${DEVELOPER_DIR:-<system selection>}"
fi

runnable="$(printf '%s\n' "$device_list" | candidates | LC_ALL=C sort)"

if [ -z "$runnable" ]; then
    die "no available iPhone simulator with an installed iOS $MIN_IOS_MAJOR+ runtime; download one in Xcode (Settings - Platforms - iOS) or remove unavailable ones (xcrun simctl delete unavailable), or set SIMULATOR_UDID to an available iPhone UDID"
fi

if [ -n "${SIMULATOR_UDID:-}" ]; then
    if ! printf '%s\n' "$runnable" | cut -f3 | grep -q -x "$SIMULATOR_UDID"; then
        printf 'error: SIMULATOR_UDID=%s is not an available iPhone on an installed iOS %s+ runtime.\n' "$SIMULATOR_UDID" "$MIN_IOS_MAJOR" >&2
        printf 'error: destination platform=iOS Simulator,id=%s would be rejected by xcodebuild.\n' "$SIMULATOR_UDID" >&2
        printf 'error: usable iPhone UDIDs:\n' >&2
        printf '%s\n' "$runnable" | head -n 5 | awk -F'\t' '{ printf "  %s  %s\n", $2, $3 }' >&2
        printf 'error: unset SIMULATOR_UDID to select one automatically.\n' >&2
        exit 1
    fi
    SIMULATOR_UDID_CHOSEN="$SIMULATOR_UDID"
else
    SIMULATOR_UDID_CHOSEN="$(printf '%s\n' "$runnable" | head -n 1 | cut -f3)"
fi

SIMULATOR_NAME="$(printf '%s\n' "$runnable" | awk -F'\t' -v udid="$SIMULATOR_UDID_CHOSEN" '$3 == udid { print $2; exit }')"
printf 'Using simulator: %s (%s)\n' "$SIMULATOR_NAME" "$SIMULATOR_UDID_CHOSEN"

mkdir -p "$BUILD_DIR"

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
        xcodebuild_for_simulator build
        ;;
    unit | ui | all)
        # Distinct bundle per mode, replaced on every run: xcodebuild refuses an
        # existing -resultBundlePath, and a stale bundle would hide this run's
        # results.
        RESULT_BUNDLE="$RESULTS_DIR/$MODE.xcresult"
        rm -rf "$RESULT_BUNDLE"
        mkdir -p "$RESULTS_DIR"
        case "$MODE" in
            unit) xcodebuild_for_simulator -resultBundlePath "$RESULT_BUNDLE" -only-testing:PhraseMatchTests test ;;
            ui) xcodebuild_for_simulator -resultBundlePath "$RESULT_BUNDLE" -only-testing:PhraseMatchUITests test ;;
            # No filter: the shared scheme enables both test targets, and a
            # failure in either one fails this mode.
            all) xcodebuild_for_simulator -resultBundlePath "$RESULT_BUNDLE" test ;;
        esac
        printf 'Test results: %s\n' "$RESULT_BUNDLE"
        ;;
esac
