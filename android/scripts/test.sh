#!/usr/bin/env bash
# PhraseMatch Android headless test runner (run from the repository root):
#
#   ./android/scripts/test.sh build   -> :app:assembleDebug
#   ./android/scripts/test.sh unit    -> :app:testDebugUnitTest
#   ./android/scripts/test.sh ui      -> :app:connectedDebugAndroidTest
#   ./android/scripts/test.sh all     -> assembleDebug, testDebugUnitTest,
#                                        lintDebug, connectedDebugAndroidTest
#
# Prerequisites are validated up front; task failures propagate; every test
# mode fails on a fresh Gradle XML report with zero executed cases, where an
# executed case is a <testcase> without a <skipped> child and a missing or
# invalid report counts as zero. Emulator selection is bounded by elapsed-time
# deadlines and every adb call is capped, so a stalled adb cannot hang the run;
# the selected serial must report API level 36. Only an emulator this run
# launched is stopped again, on success and on failure, and it is stopped by
# launch token plus process start identity rather than by a bare PID. A
# physical device is never selected: ANDROID_SERIAL is exported so AGP's
# connected-test and install tasks target only that emulator even when other
# adb devices are connected, and a non-emulator ANDROID_SERIAL is rejected.
set -euo pipefail

MODE="${1:-}"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ANDROID_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$ANDROID_DIR/.." && pwd)"

UNIT_RESULTS_DIR="$ANDROID_DIR/app/build/test-results/testDebugUnitTest"
CONNECTED_RESULTS_DIR="$ANDROID_DIR/app/build/outputs/androidTest-results/connected"
APK_DIR="$ANDROID_DIR/app/build/outputs/apk/debug"

EMULATOR_PORT="${EMULATOR_PORT:-5554}"
ADB_CALL_TIMEOUT="${ADB_CALL_TIMEOUT:-60}"
DEVICE_WAIT_TIMEOUT="${DEVICE_WAIT_TIMEOUT:-120}"
DIAGNOSTIC_ADB_TIMEOUT="${DIAGNOSTIC_ADB_TIMEOUT:-10}"
POLL_INTERVAL=0.5

RUNNER_OWNED_EMULATOR=0
LAUNCH_TOKEN=""

# ANDROID_HOME is validated in check_prerequisites; the adb path is only used
# afterwards.
ADB_BIN="${ANDROID_HOME:-}/platform-tools/adb"

log() { printf 'test.sh: %s\n' "$*"; }
die() { printf 'test.sh: error: %s\n' "$*" >&2; exit 1; }
usage() { printf 'usage: test.sh build | unit | ui | all\n' >&2; exit 2; }

case "$MODE" in build | unit | ui | all) ;; *) usage ;; esac

now_epoch() { date +%s; }

cleanup() {
    local status=$?
    if [ "$RUNNER_OWNED_EMULATOR" = 1 ]; then
        RUNNER_OWNED_EMULATOR=0
        log "cleaning up the emulator this run started on port $EMULATOR_PORT"
        EMULATOR_PORT="$EMULATOR_PORT" bash "$SCRIPT_DIR/emulator.sh" stop "$LAUNCH_TOKEN" || {
            [ "$status" -ne 0 ] || status=1
        }
    fi
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Run "$@" with stdout captured, bounded by the epoch deadline in $1. Prints
# whatever the command wrote and returns its exit status, or 124 when the
# deadline expired (the command is killed in that case).
run_bounded() {
    local deadline="$1"
    shift
    local out rc=0 pid status
    [ "$(now_epoch)" -lt "$deadline" ] || return 124
    out="$(mktemp "${TMPDIR:-/tmp}/phrasematch-adb.XXXXXX")" || return 1
    # stdin comes from /dev/null rather than being closed: an adb client with no
    # fd 0 concludes the adb daemon is absent and then fails to start one,
    # because the running daemon already holds port 5037.
    "$@" </dev/null >"$out" 2>/dev/null &
    pid=$!
    while kill -0 "$pid" 2>/dev/null; do
        if [ "$(now_epoch)" -ge "$deadline" ]; then
            kill -KILL "$pid" 2>/dev/null || true
            rc=124
            break
        fi
        sleep "$POLL_INTERVAL"
    done
    status=0
    wait "$pid" 2>/dev/null || status=$?
    [ "$rc" -eq 0 ] || status="$rc"
    cat "$out"
    rm -f "$out"
    [ "$status" -eq 0 ] || [ "$(now_epoch)" -lt "$deadline" ] || status=124
    return "$status"
}

# Sleep at most 2 s, never past the epoch deadline in $1.
sleep_before_retry() {
    local remaining=$(( $1 - $(now_epoch) ))
    [ "$remaining" -gt 0 ] || return 1
    if [ "$remaining" -gt 2 ]; then
        remaining=2
    fi
    sleep "$remaining"
}

adb_deadline() { printf '%s' "$(( $(now_epoch) + ADB_CALL_TIMEOUT ))"; }

require_android_home() {
    if [ -z "${ANDROID_HOME:-}" ]; then
        die "ANDROID_HOME is not set. Set it to your Android SDK directory (run ./android/scripts/sdk.sh install; see android/README.md), then re-run."
    fi
    [ -d "$ANDROID_HOME" ] || die "ANDROID_HOME=$ANDROID_HOME is not a directory; run ./android/scripts/sdk.sh install"
}

select_jdk21() {
    local candidate="" major=""
    if [ "$(uname -s)" = "Darwin" ]; then
        candidate="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
        [ -n "$candidate" ] || die "JDK 21 not found (java_home -v 21 returned nothing). Install JDK 21 (e.g. brew install --cask temurin@21); Gradle must run on Java 21."
    else
        candidate="${JAVA_HOME:-}"
        [ -n "$candidate" ] || die "JAVA_HOME is not set; point it at a JDK 21 (on CI use actions/setup-java with java-version: 21)."
    fi
    major="$("$candidate/bin/java" -version 2>&1 | sed -ne 's/.*version "\([0-9][0-9]*\).*/\1/p' | head -n 1)"
    [ "$major" = "21" ] || die "incompatible JDK: $candidate reports Java major version '${major:-unknown}', but Gradle must run on JDK 21."
    export JAVA_HOME="$candidate"
    export PATH="$JAVA_HOME/bin:$PATH"
    log "using JDK 21 at $JAVA_HOME"
}

require_component() {
    local path="$1" package="$2"
    [ -e "$path" ] || die "missing SDK component $package ($path not found). Run ./android/scripts/sdk.sh install"
}

check_prerequisites() {
    require_android_home
    select_jdk21
    ADB_BIN="$ANDROID_HOME/platform-tools/adb"
    [ -x "$ANDROID_DIR/gradlew" ] || die "android/gradlew missing or not executable; the Gradle wrapper must be committed"
    require_component "$ANDROID_HOME/platforms/android-36/android.jar" "platforms;android-36"
    require_component "$ANDROID_HOME/build-tools/35.0.0/aapt2" "build-tools;35.0.0"
    if [ "$MODE" != "build" ]; then
        command -v python3 >/dev/null ||
            die "python3 is required to count executed cases in the Gradle JUnit XML reports; install Python 3 and add it to PATH"
    fi
    if [ "$MODE" = "ui" ] || [ "$MODE" = "all" ]; then
        require_component "$ADB_BIN" "platform-tools"
        if [ -z "${ANDROID_SERIAL:-}" ]; then
            require_component "$ANDROID_HOME/emulator/emulator" "emulator"
            local avd_home="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
            [ -f "$avd_home/PhraseMatch_API_36.ini" ] || die "AVD PhraseMatch_API_36 not found in $avd_home. Run ./android/scripts/sdk.sh avd"
        fi
    fi
}

adb_prop() {
    # $1: epoch deadline, $2: serial, $3: property name. Prints the trimmed
    # value; fails when adb failed or the call outlived the deadline.
    local deadline="$1" serial="$2" property="$3" value
    value="$(run_bounded "$deadline" "$ADB_BIN" -s "$serial" shell getprop "$property")" || return 1
    value="${value//[[:space:]]/}"
    printf '%s' "$value"
}

device_is_ready() {
    # $1: serial, $2: epoch deadline shared by both adb calls.
    local serial="$1" deadline="$2" devices prop
    devices="$(run_bounded "$deadline" "$ADB_BIN" devices)" || return 1
    printf '%s\n' "$devices" | awk -v s="$serial" '$1 == s && $2 == "device" { found = 1 } END { exit !found }' || return 1
    prop="$(adb_prop "$deadline" "$serial" sys.boot_completed)" || return 1
    [ "$prop" = "1" ]
}

wait_for_device() {
    # $1: serial, $2: seconds. The budget is wall-clock time, so a stalled adb
    # call consumes it instead of blocking the loop forever, and no probe is
    # started after the deadline.
    local serial="$1" timeout="${2:-$DEVICE_WAIT_TIMEOUT}"
    local deadline="$(( $(now_epoch) + timeout ))"
    while [ "$(now_epoch)" -lt "$deadline" ]; do
        if device_is_ready "$serial" "$deadline"; then
            return 0
        fi
        sleep_before_retry "$deadline" || break
    done
    return 1
}

# The runner promises an API 36 emulator: a booted API 35 (or any other)
# emulator on the selected serial would otherwise silently receive the tests.
require_emulator_api_level() {
    local serial="$1" api
    api="$(adb_prop "$(adb_deadline)" "$serial" ro.build.version.sdk)" ||
        api=""
    if [ "$api" != "36" ]; then
        die "selected emulator $serial reports API level ${api:-unknown}, but the runner requires API 36; boot PhraseMatch_API_36 (./android/scripts/sdk.sh avd) or point ANDROID_SERIAL at a booted API 36 emulator"
    fi
    log "selected emulator $serial is API level $api"
}

# emulator.sh records its launch token in its state file only for the launch it
# started itself, so the recorded token is what proves ownership.
launch_claimed_by_this_run() {
    local state="${PHRASEMATCH_EMULATOR_STATE_DIR:-$ANDROID_HOME/phrasematch-runner}/emulator-$EMULATOR_PORT.state"
    local state_token=""
    [ -f "$state" ] || return 1
    state_token="$(awk 'NR == 3' "$state")" || return 1
    [ "$state_token" = "$LAUNCH_TOKEN" ]
}

ensure_emulator_selection() {
    local serial
    if [ -n "${ANDROID_SERIAL:-}" ]; then
        serial="$ANDROID_SERIAL"
        case "$serial" in
            emulator-*) ;;
            *) die "ANDROID_SERIAL='$serial' selects a non-emulator device; automated tests must run on the selected emulator, never on a connected physical device" ;;
        esac
        if ! wait_for_device "$serial" "$DEVICE_WAIT_TIMEOUT"; then
            # A short, separately capped dump so the failure report still shows
            # what adb sees; it never extends the expired wait.
            log "dumping adb devices for ${DIAGNOSTIC_ADB_TIMEOUT}s because the boot wait already expired"
            adb_devices "$(( $(now_epoch) + DIAGNOSTIC_ADB_TIMEOUT ))" >&2 || true
            die "device $serial is not listed by adb as booted (sys.boot_completed=1); automated tests must run on the explicitly supplied emulator"
        fi
        log "using explicitly supplied test emulator $serial"
    else
        serial="emulator-$EMULATOR_PORT"
        LAUNCH_TOKEN="$(od -An -tx1 -N16 /dev/urandom | tr -d ' \n')"
        EMULATOR_PORT="$EMULATOR_PORT" bash "$SCRIPT_DIR/emulator.sh" start "$LAUNCH_TOKEN"
        if launch_claimed_by_this_run; then
            RUNNER_OWNED_EMULATOR=1
            log "this run started $serial; it will be stopped after the tests"
        else
            log "$serial was already running; it was not started by this run and will not be stopped"
        fi
    fi
    require_emulator_api_level "$serial"
    export ANDROID_SERIAL="$serial"
    export EMULATOR_PORT
}

# $1: optional epoch deadline; the failure diagnostic caps itself separately.
adb_devices() { run_bounded "${1:-$(adb_deadline)}" "$ADB_BIN" devices; }

# Counts JUnit <testcase> elements without a <skipped> child, which is what
# "executed" means: a suite header tests="N" also counts skipped cases and can
# claim a test that no testcase element supports. Any missing report directory
# or invalid XML prints 0 so require_fresh_tests fails.
count_executed_tests() {
    python3 - "$1" "$2" <<'PYXML'
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

label, raw_dir = sys.argv[1], sys.argv[2]


def executed_cases(element):
    if element.tag == "testcase":
        return 0 if element.find("skipped") is not None else 1
    if element.tag in ("testsuite", "testsuites"):
        return sum(executed_cases(child) for child in element)
    # Gradle's reports also carry <properties>, <system-out> and <system-err>
    # bookkeeping; those hold no executed case.
    return 0


directory = Path(raw_dir)
if not directory.is_dir():
    print(f"0")
    sys.exit(0)

total = 0
for report in sorted(p for p in directory.rglob("*.xml") if p.is_file()):
    try:
        root = ET.parse(report).getroot()
        total += executed_cases(root)
    except (ET.ParseError, ValueError) as error:
        print(f"{label}: invalid JUnit XML in {report}: {error}", file=sys.stderr)
        print("0")
        sys.exit(0)

if total == 0:
    print(f"{label}: no executed cases in the XML reports under {directory}", file=sys.stderr)
print(total)
PYXML
}

require_fresh_tests() {
    local label="$1" dir="$2" count
    count="$(count_executed_tests "$label" "$dir")" || die "could not read the JUnit XML reports under $dir"
    if [ "${count:-0}" -eq 0 ]; then
        die "$label executed zero tests (no executed test cases in fresh Gradle XML reports under $dir)"
    fi
    log "$label executed $count test(s)"
}

gradle_run() {
    (cd "$ANDROID_DIR" && ANDROID_HOME="$ANDROID_HOME" JAVA_HOME="$JAVA_HOME" ./gradlew --no-daemon "$@")
}

mode_build() {
    log "running :app:assembleDebug"
    gradle_run :app:assembleDebug
    if ! find "$APK_DIR" -name '*.apk' -type f | grep -q .; then
        die "assembleDebug produced no APK under $APK_DIR"
    fi
    log "debug APK produced under $APK_DIR"
}

mode_unit() {
    rm -rf "$UNIT_RESULTS_DIR"
    log "running :app:testDebugUnitTest"
    gradle_run :app:testDebugUnitTest
    require_fresh_tests "JVM unit tests" "$UNIT_RESULTS_DIR"
}

mode_ui() {
    ensure_emulator_selection
    rm -rf "$CONNECTED_RESULTS_DIR"
    log "running :app:connectedDebugAndroidTest restricted to $ANDROID_SERIAL"
    gradle_run :app:connectedDebugAndroidTest
    require_fresh_tests "instrumentation tests" "$CONNECTED_RESULTS_DIR"
}

mode_all() {
    ensure_emulator_selection
    rm -rf "$UNIT_RESULTS_DIR" "$CONNECTED_RESULTS_DIR" "$APK_DIR"
    log "running :app:assembleDebug :app:testDebugUnitTest :app:lintDebug :app:connectedDebugAndroidTest"
    gradle_run \
        :app:assembleDebug :app:testDebugUnitTest :app:lintDebug :app:connectedDebugAndroidTest
    if ! find "$APK_DIR" -name '*.apk' -type f | grep -q .; then
        die "assembleDebug produced no APK under $APK_DIR"
    fi
    require_fresh_tests "JVM unit tests" "$UNIT_RESULTS_DIR"
    require_fresh_tests "instrumentation tests" "$CONNECTED_RESULTS_DIR"
}

cd "$REPO_ROOT"
check_prerequisites
case "$MODE" in
    build) mode_build ;;
    unit) mode_unit ;;
    ui) mode_ui ;;
    all) mode_all ;;
esac
log "done ($MODE)"
