#!/usr/bin/env bash
# PhraseMatch headless emulator control (no Android Studio).
#
#   emulator.sh start  - boot PhraseMatch_API_36 headless, wait for
#                        sys.boot_completed=1 with a bounded timeout
#   emulator.sh stop   - stop only the emulator this script started
#
# Selection: EMULATOR_PORT (default 5554) selects the emulator serial
# emulator-$PORT. State (pid + log) is tracked under
# PHRASEMATCH_EMULATOR_STATE_DIR (default $ANDROID_HOME/phrasematch-runner);
# a pre-existing emulator is never adopted and never stopped.
set -euo pipefail

AVD_NAME="${EMULATOR_AVD:-PhraseMatch_API_36}"
PORT="${EMULATOR_PORT:-5554}"
SERIAL="emulator-$PORT"
BOOT_TIMEOUT="${EMULATOR_BOOT_TIMEOUT:-600}"

log() { printf 'emulator.sh: %s\n' "$*"; }
die() { printf 'emulator.sh: error: %s\n' "$*" >&2; exit 1; }
usage() { printf 'usage: emulator.sh start | stop\n' >&2; exit 2; }

ACTION="${1:-}"

[ -n "${ANDROID_HOME:-}" ] || die "ANDROID_HOME is not set; export it first (see android/README.md)."
EMULATOR_BIN="$ANDROID_HOME/emulator/emulator"
ADB_BIN="$ANDROID_HOME/platform-tools/adb"
STATE_DIR="${PHRASEMATCH_EMULATOR_STATE_DIR:-$ANDROID_HOME/phrasematch-runner}"
PID_FILE="$STATE_DIR/$SERIAL.pid"
LOG_FILE="$STATE_DIR/$SERIAL.log"

device_present() {
    "$ADB_BIN" devices | awk -v s="$SERIAL" '$1 == s && $2 == "device" { found = 1 } END { exit !found }'
}

boot_completed() {
    local prop
    prop="$("$ADB_BIN" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
    [ "$prop" = "1" ]
}

start() {
    [ -x "$ADB_BIN" ] || die "adb not found at $ADB_BIN; run ./android/scripts/sdk.sh install first"
    [ -x "$EMULATOR_BIN" ] || die "emulator not found at $EMULATOR_BIN; run ./android/scripts/sdk.sh install first"
    local avd_home="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
    [ -f "$avd_home/$AVD_NAME.ini" ] || die "AVD $AVD_NAME not found in $avd_home; run ./android/scripts/sdk.sh avd first"

    mkdir -p "$STATE_DIR"

    if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null && device_present && boot_completed; then
        log "ALREADY-STARTED $SERIAL (pid $(cat "$PID_FILE"))"
        return 0
    fi
    if device_present && boot_completed; then
        log "PRE-EXISTING $SERIAL detected; not adopting and will not stop it"
        return 0
    fi

    # Hardware acceleration diagnostics (never fatal: software fallback works,
    # just slower).
    local accel_output="" accel_rc=0
    accel_output="$("$EMULATOR_BIN" -accel-check 2>&1)" || accel_rc=$?
    log "accel-check (exit $accel_rc): $accel_output"
    if [ "$accel_rc" -ne 0 ]; then
        log "warning: hardware acceleration unavailable; first boot can take several minutes"
    fi

    log "starting emulator -avd $AVD_NAME -port $PORT headless (log: $LOG_FILE)"
    nohup "$EMULATOR_BIN" \
        -avd "$AVD_NAME" \
        -port "$PORT" \
        -no-window \
        -no-audio \
        -no-boot-anim \
        -no-snapshot \
        -gpu software \
        >"$LOG_FILE" 2>&1 &
    local pid=$!
    printf '%s\n' "$pid" >"$PID_FILE"

    local waited=0 tick=2
    while [ "$waited" -lt "$BOOT_TIMEOUT" ]; do
        if ! kill -0 "$pid" 2>/dev/null; then
            rm -f "$PID_FILE"
            log "emulator process died during startup; last log lines:"
            tail -n 20 "$LOG_FILE" >&2 || true
            die "emulator $SERIAL failed to start"
        fi
        if boot_completed; then
            log "STARTED $SERIAL (pid $pid, boot_completed=1 after ${waited}s)"
            return 0
        fi
        sleep "$tick"
        waited=$((waited + tick))
    done

    kill "$pid" 2>/dev/null || true
    sleep 3
    kill -9 "$pid" 2>/dev/null || true
    rm -f "$PID_FILE"
    die "timed out after ${BOOT_TIMEOUT}s waiting for sys.boot_completed=1 on $SERIAL (log: $LOG_FILE)"
}

stop() {
    [ -x "$ADB_BIN" ] || die "adb not found at $ADB_BIN; run ./android/scripts/sdk.sh install first"
    if [ ! -f "$PID_FILE" ]; then
        log "no runner-owned emulator to stop for $SERIAL (pre-existing emulators and physical devices are left running)"
        return 0
    fi
    local pid
    pid="$(cat "$PID_FILE")"
    rm -f "$PID_FILE"
    if ! kill -0 "$pid" 2>/dev/null; then
        log "STOPPED $SERIAL (pid $pid was already gone)"
        return 0
    fi
    log "stopping runner-owned emulator $SERIAL (pid $pid)"
    kill "$pid" 2>/dev/null || true
    local waited=0 tick=2
    while [ "$waited" -lt 90 ]; do
        if ! kill -0 "$pid" 2>/dev/null && ! device_present; then
            log "STOPPED $SERIAL"
            return 0
        fi
        sleep "$tick"
        waited=$((waited + tick))
    done
    kill -9 "$pid" 2>/dev/null || true
    sleep 2
    log "STOPPED $SERIAL (forced)"
}

case "$ACTION" in
    start) start ;;
    stop) stop ;;
    *) usage ;;
esac
