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
# mode fails on a fresh Gradle XML report with zero executed tests. Runner
# owned emulators are stopped on success and on failure. A physical device is
# never selected: ANDROID_SERIAL is exported so AGP's connected-test and
# install tasks target only that emulator even when other adb devices are
# connected, and a non-emulator ANDROID_SERIAL is rejected outright.
set -euo pipefail

MODE="${1:-}"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ANDROID_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$ANDROID_DIR/.." && pwd)"

UNIT_RESULTS_DIR="$ANDROID_DIR/app/build/test-results/testDebugUnitTest"
CONNECTED_RESULTS_DIR="$ANDROID_DIR/app/build/outputs/androidTest-results/connected"
APK_DIR="$ANDROID_DIR/app/build/outputs/apk/debug"

EMULATOR_PORT="${EMULATOR_PORT:-5554}"
RUNNER_OWNED_EMULATOR=0

log() { printf 'test.sh: %s\n' "$*"; }
die() { printf 'test.sh: error: %s\n' "$*" >&2; exit 1; }
usage() { printf 'usage: test.sh build | unit | ui | all\n' >&2; exit 2; }

case "$MODE" in build | unit | ui | all) ;; *) usage ;; esac

cleanup() {
    if [ "$RUNNER_OWNED_EMULATOR" = "1" ]; then
        RUNNER_OWNED_EMULATOR=0
        log "cleaning up runner-owned emulator on port $EMULATOR_PORT"
        EMULATOR_PORT="$EMULATOR_PORT" bash "$SCRIPT_DIR/emulator.sh" stop || true
    fi
}
trap cleanup EXIT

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
    [ -x "$ANDROID_DIR/gradlew" ] || die "android/gradlew missing or not executable; the Gradle wrapper must be committed"
    require_component "$ANDROID_HOME/platforms/android-36/android.jar" "platforms;android-36"
    require_component "$ANDROID_HOME/build-tools/35.0.0/aapt2" "build-tools;35.0.0"
    if [ "$MODE" = "ui" ] || [ "$MODE" = "all" ]; then
        require_component "$ANDROID_HOME/platform-tools/adb" "platform-tools"
        if [ -z "${ANDROID_SERIAL:-}" ]; then
            require_component "$ANDROID_HOME/emulator/emulator" "emulator"
            local avd_home="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
            [ -f "$avd_home/PhraseMatch_API_36.ini" ] || die "AVD PhraseMatch_API_36 not found in $avd_home. Run ./android/scripts/sdk.sh avd"
        fi
    fi
}

adb_devices() { "$ANDROID_HOME/platform-tools/adb" devices; }

device_is_ready() {
    local serial="$1" prop
    adb_devices | awk -v s="$serial" '$1 == s && $2 == "device" { found = 1 } END { exit !found }' || return 1
    prop="$("$ANDROID_HOME/platform-tools/adb" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
    [ "$prop" = "1" ]
}

wait_for_device() {
    local serial="$1" timeout="${2:-120}" waited=0 tick=2
    while [ "$waited" -lt "$timeout" ]; do
        if device_is_ready "$serial"; then
            return 0
        fi
        sleep "$tick"
        waited=$((waited + tick))
    done
    return 1
}

ensure_emulator_selection() {
    local serial=""
    if [ -n "${ANDROID_SERIAL:-}" ]; then
        serial="$ANDROID_SERIAL"
        case "$serial" in
            emulator-*) ;;
            *) die "ANDROID_SERIAL='$serial' selects a non-emulator device; automated tests must run on the selected emulator, never on a connected physical device" ;;
        esac
        if ! wait_for_device "$serial" 120; then
            adb_devices >&2 || true
            die "device $serial is not listed by adb as booted (sys.boot_completed=1); automated tests must run on the explicitly supplied emulator"
        fi
        log "using explicitly supplied test emulator $serial"
    else
        serial="emulator-$EMULATOR_PORT"
        if device_is_ready "$serial"; then
            log "adopting pre-existing emulator $serial (it will not be stopped)"
        else
            EMULATOR_PORT="$EMULATOR_PORT" bash "$SCRIPT_DIR/emulator.sh" start
            RUNNER_OWNED_EMULATOR=1
        fi
    fi
    export ANDROID_SERIAL="$serial"
    export EMULATOR_PORT
}

count_executed_tests() {
    local dir="$1"
    [ -d "$dir" ] || { printf '0'; return 0; }
    # Split every XML tag onto its own line, pick testsuite tests="N"
    # attributes and sum them.
    find "$dir" -name '*.xml' -type f -exec cat {} + 2>/dev/null |
        tr '>' '\n' |
        sed -ne 's/.*tests="\([0-9][0-9]*\)".*/\1/p' |
        awk '{ s += $1 } END { printf "%d", s + 0 }' 2>/dev/null || printf '0'
}

require_fresh_tests() {
    local label="$1" dir="$2" count
    count="$(count_executed_tests "$dir")"
    if [ "${count:-0}" -eq 0 ]; then
        die "$label executed zero tests (no executed tests found in fresh Gradle XML reports under $dir)"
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
