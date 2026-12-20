#!/usr/bin/env bash
# PhraseMatch headless emulator control (no Android Studio).
#
#   emulator.sh start [launch-token]  - boot PhraseMatch_API_36 headless on
#                                       port $EMULATOR_PORT (default 5554) and
#                                       wait for sys.boot_completed=1 until an
#                                       elapsed-time deadline
#   emulator.sh stop  [launch-token]  - stop only the launch this command can
#                                       still positively identify
#
# Selection: EMULATOR_PORT (default 5554) selects the emulator serial
# emulator-$PORT. Runner state lives under PHRASEMATCH_EMULATOR_STATE_DIR
# (default $ANDROID_HOME/phrasematch-runner):
#   <serial>.lockdir/   per-port lock, held only while a command runs
#   <serial>.state      launch token, PID and process start identity
#   <serial>.log        emulator stdout/stderr
#
# Ownership: a test run supplies its own launch token to `start` and gives the
# same token to `stop`. `stop` refuses to signal anything unless the recorded
# token matches and the recorded PID still has the recorded process start
# identity, so a reused PID or a pre-existing emulator is never touched.
# Without a token argument `stop` authorizes itself for the launch recorded in
# the state file (that is how a leftover run is cleaned up by hand). State is
# kept until termination is confirmed; startup failure and interrupts go
# through the same termination path.
set -euo pipefail

AVD_NAME="${EMULATOR_AVD:-PhraseMatch_API_36}"
PORT="${EMULATOR_PORT:-5554}"
SERIAL="emulator-$PORT"
BOOT_TIMEOUT="${EMULATOR_BOOT_TIMEOUT:-600}"
STOP_TIMEOUT="${EMULATOR_STOP_TIMEOUT:-90}"
LOCK_TIMEOUT="${EMULATOR_LOCK_TIMEOUT:-600}"
DRAIN_TIMEOUT="${EMULATOR_DRAIN_TIMEOUT:-30}"
POLL_INTERVAL=0.5

log() { printf 'emulator.sh: %s\n' "$*"; }
die() { printf 'emulator.sh: error: %s\n' "$*" >&2; exit 1; }
usage() { printf 'usage: emulator.sh start [token] | stop [token]\n' >&2; exit 2; }

ACTION="${1:-}"
CALLER_TOKEN="${2:-}"

[ -n "${ANDROID_HOME:-}" ] || die "ANDROID_HOME is not set; export it first (see android/README.md)."
EMULATOR_BIN="$ANDROID_HOME/emulator/emulator"
EMULATOR_DIR="${EMULATOR_BIN%/*}"
ADB_BIN="$ANDROID_HOME/platform-tools/adb"
STATE_DIR="${PHRASEMATCH_EMULATOR_STATE_DIR:-$ANDROID_HOME/phrasematch-runner}"
STATE_FILE="$STATE_DIR/$SERIAL.state"
LOG_FILE="$STATE_DIR/$SERIAL.log"
LOCK_DIR="$STATE_DIR/$SERIAL.lockdir"
OWNER_FILE="$LOCK_DIR/owner"

LAUNCH_TOKEN="$CALLER_TOKEN"
[ -n "$LAUNCH_TOKEN" ] || LAUNCH_TOKEN="$(od -An -tx1 -N16 /dev/urandom | tr -d ' \n')"

LAUNCHED_PID=""
LAUNCHED_START=""
CLEANUP_ARMED=0
LOCK_HELD=0

now_epoch() { date +%s; }

# Run "$@" with stdout captured, bounded by the epoch deadline in $1. Prints
# whatever the command wrote and returns its exit status, or 124 when the
# deadline expired (the command is killed in that case). A stalled adb call
# therefore costs at most the remaining wait instead of blocking forever.
run_bounded() {
    local deadline="$1"
    shift
    local out rc=0 pid status
    [ "$(now_epoch)" -lt "$deadline" ] || return 124
    out="$(mktemp "${TMPDIR:-/tmp}/phrasematch-adb.XXXXXX")" || return 1
    # adb's own complaints are the actionable part of a failed probe, so keep
    # the last probe's stderr instead of dropping it. stdin is redirected from
    # /dev/null rather than closed: an adb client with no fd 0 decides the adb
    # daemon is not running and then cannot start its own, because the live
    # daemon already holds port 5037.
    : >"${PROBE_ERROR_FILE:-/dev/null}"
    "$@" </dev/null >"$out" 2>>"${PROBE_ERROR_FILE:-/dev/null}" &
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

# Sleep at most 2 s, never past the epoch deadline in $1. Returns 1 once the
# deadline has passed so a wait loop cannot exceed its budget.
sleep_before_retry() {
    local remaining=$(( $1 - $(now_epoch) ))
    [ "$remaining" -gt 0 ] || return 1
    if [ "$remaining" -gt 2 ]; then
        remaining=2
    fi
    sleep "$remaining"
}

# The stderr of the probe that just ran, flattened to one line for reporting.
probe_error() {
    local text=""
    if [ -n "${PROBE_ERROR_FILE:-}" ] && [ -s "$PROBE_ERROR_FILE" ]; then
        text="$(tr '\n' ' ' <"$PROBE_ERROR_FILE")"
    fi
    printf '%s' "${text:-no error output from adb}"
}

# adb lists the serial at all (booting emulators appear as offline first).
device_present() {
    local devices
    devices="$(run_bounded "$1" "$ADB_BIN" devices)" || return 1
    printf '%s\n' "$devices" | awk -v s="$SERIAL" '$1 == s { found = 1 } END { exit !found }'
}

# sys.boot_completed=1 is accepted only when adb exited 0 within the deadline.
boot_completed() {
    local value
    value="$(run_bounded "$1" "$ADB_BIN" -s "$SERIAL" shell getprop sys.boot_completed)" || return 1
    value="${value//[[:space:]]/}"
    [ "$value" = "1" ]
}

process_start_time() { ps -o lstart= -p "$1" 2>/dev/null | tr -d '[:space:]'; }

# Process identity: PID + the start time recorded at launch.
# 0 = the launched process, 1 = gone or replaced, 2 = cannot verify.
process_matches() {
    local pid="$1" start="$2" current cmd
    case "$pid" in
        '' | pending | *[!0-9]*) return 2 ;;
    esac
    [ -n "$start" ] || return 2
    kill -0 "$pid" 2>/dev/null || return 1
    # A zombie keeps its PID and start time but is already gone.
    case "$(ps -o stat= -p "$pid" 2>/dev/null | tr -d '[:space:]')" in
        *Z*) return 1 ;;
    esac
    current="$(process_start_time "$pid")"
    if [ -z "$current" ]; then
        if kill -0 "$pid" 2>/dev/null; then return 2; fi
        return 1
    fi
    [ "$current" = "$start" ] || return 1
    cmd="$(ps -ww -o args= -p "$pid" 2>/dev/null)"
    case "$cmd" in
        *defunct*) return 1 ;;
    esac
    # The SDK launcher execs qemu in the same process; both binaries live under
    # $ANDROID_HOME/emulator and the launch command line carries -port.
    case "$cmd" in
        *"$EMULATOR_DIR/"* | *" -port $PORT"*) return 0 ;;
    esac
    if [ -n "$cmd" ]; then return 2; fi
    return 1
}

read_state() {
    state_pid="" state_start="" state_token=""
    {
        IFS= read -r state_pid &&
            IFS= read -r state_start &&
            IFS= read -r state_token
    } <"$STATE_FILE"
}

# $1: pid (or "pending"), $2: process start identity, $3: launch token.
write_state() {
    printf '%s\n%s\n%s\n' "$1" "$2" "$3" >"$STATE_FILE.tmp" &&
        mv -f "$STATE_FILE.tmp" "$STATE_FILE"
}

state_token_matches() {
    read_state || return 1
    [ "$state_token" = "$1" ]
}

# TERM, then KILL, but only at a process that still matches the recorded
# identity; the state file survives until the process is confirmed gone.
terminate_launched() {
    local pid="$1" start="$2" status deadline
    if [ -z "$pid" ]; then
        # Nothing was spawned; drop only this invocation's own pending claim.
        if [ -f "$STATE_FILE" ] && state_token_matches "$LAUNCH_TOKEN"; then
            rm -f "$STATE_FILE"
        fi
        return 0
    fi
    if process_matches "$pid" "$start"; then
        log "sending TERM to pid $pid"
        kill -TERM "$pid" 2>/dev/null || true
    fi
    deadline=$(( $(now_epoch) + STOP_TIMEOUT ))
    while process_matches "$pid" "$start"; do
        sleep_before_retry "$deadline" || break
    done
    if process_matches "$pid" "$start"; then
        log "sending KILL to pid $pid (pid $pid still has the recorded start identity)"
        kill -KILL "$pid" 2>/dev/null || true
    fi
    deadline=$(( $(now_epoch) + STOP_TIMEOUT ))
    while :; do
        status=0
        process_matches "$pid" "$start" || status=$?
        if [ "$status" -eq 1 ]; then
            rm -f "$STATE_FILE" "$STATE_FILE.tmp"
            log "launch state removed after confirming pid $pid exited"
            return 0
        fi
        if [ "$status" -eq 2 ] || ! sleep_before_retry "$deadline"; then
            log "warning: cannot confirm that pid $pid exited; keeping $STATE_FILE"
            return 1
        fi
    done
}

on_exit() {
    local status=$?
    if [ "$CLEANUP_ARMED" = 1 ] && [ "$status" -ne 0 ]; then
        log "startup failure or interrupt (exit $status): terminating the launch this invocation recorded"
        terminate_launched "$LAUNCHED_PID" "$LAUNCHED_START" || true
    fi
    if [ -n "${PROBE_ERROR_FILE:-}" ]; then
        rm -f "$PROBE_ERROR_FILE"
    fi
    release_lock
}

release_lock() {
    [ "$LOCK_HELD" = 1 ] || return 0
    LOCK_HELD=0
    if [ -f "$OWNER_FILE" ] && [ "$(cat "$OWNER_FILE" 2>/dev/null)" = "$LAUNCH_TOKEN $$" ]; then
        rm -rf "$LOCK_DIR"
    fi
}

# One command per port at a time, so a concurrent run cannot overwrite the
# launch record between spawn and handoff. The lock is a directory, so nothing
# is inherited by the emulator; a record naming a dead PID is stale.
acquire_lock() {
    local deadline=$(( $(now_epoch) + LOCK_TIMEOUT )) owner_pid
    while ! mkdir "$LOCK_DIR" 2>/dev/null; do
        owner_pid=""
        if [ -f "$OWNER_FILE" ]; then
            owner_pid="$(cut -s -d ' ' -f 2 "$OWNER_FILE" 2>/dev/null | tr -d '[:space:]')"
            case "$owner_pid" in
                '' | *[!0-9]*) owner_pid='' ;;
            esac
        fi
        if [ -n "$owner_pid" ] && ! kill -0 "$owner_pid" 2>/dev/null; then
            log "removing a stale lock left by dead pid $owner_pid"
            rm -rf "$LOCK_DIR"
            continue
        fi
        if [ "$(now_epoch)" -ge "$deadline" ]; then
            die "another emulator.sh command still holds the lock for $SERIAL after ${LOCK_TIMEOUT}s (owner: $(cat "$OWNER_FILE" 2>/dev/null || echo unknown))"
        fi
        sleep "$POLL_INTERVAL"
    done
    printf '%s %s\n' "$LAUNCH_TOKEN" "$$" >"$OWNER_FILE" || die "cannot write lock owner $OWNER_FILE"
    LOCK_HELD=1
}

start() {
    [ -x "$ADB_BIN" ] || die "adb not found at $ADB_BIN; run ./android/scripts/sdk.sh install first"
    local deadline=$(( $(now_epoch) + BOOT_TIMEOUT ))
    local devices state_pid="" state_start="" state_token="" status=0 existing=""

    # The superseded PID-file layout wrote <serial>.lock; nothing reads it now,
    # so clear one a run of that version left behind.
    rm -f "$STATE_DIR/$SERIAL.lock"

    # A listing probe that fails outright (rather than stalling) is normally a
    # daemon-start race: retry once inside the same deadline, then give up with
    # adb's own reason. A stalled probe is killed at the deadline and retried by
    # the caller's wait loop, never here.
    local probe_rc=0 retried=0
    while :; do
        probe_rc=0
        devices="$(run_bounded "$deadline" "$ADB_BIN" devices)" || probe_rc=$?
        [ "$probe_rc" -eq 0 ] && break
        if [ "$probe_rc" -eq 124 ]; then
            die "adb devices ran past the ${BOOT_TIMEOUT}s startup budget; no boot wait started for $SERIAL"
        fi
        if [ "$retried" = 1 ] || ! sleep_before_retry "$deadline"; then
            die "adb devices failed (exit $probe_rc) with $(( deadline - $(now_epoch) ))s of the ${BOOT_TIMEOUT}s startup budget left; no boot wait started for $SERIAL: $(probe_error) (a wedged adb server is cleared by \"$ADB_BIN\" kill-server)"
        fi
        retried=1
        log "adb devices failed (exit $probe_rc); retrying once inside the ${BOOT_TIMEOUT}s startup budget: $(probe_error)"
    done
    if printf '%s\n' "$devices" | awk -v s="$SERIAL" '$1 == s { found = 1 } END { exit !found }'; then
        existing=1
        log "$SERIAL is already listed by adb; it was not started by this invocation"
    fi
    if [ -f "$STATE_FILE" ]; then
        read_state || die "cannot read launch identity from $STATE_FILE"
        process_matches "$state_pid" "$state_start" || status=$?
        case "$status" in
            0)
                existing=1
                log "runner state records a live launch of $SERIAL (pid $state_pid) from another invocation"
                ;;
            1)
                log "removing stale runner state for pid $state_pid"
                rm -f "$STATE_FILE"
                ;;
            2) die "cannot verify the launch recorded in $STATE_FILE (pid $state_pid); stop it, or remove that file and re-run" ;;
        esac
    fi

    if [ -n "$existing" ]; then
        while [ "$(now_epoch)" -lt "$deadline" ]; do
            if boot_completed "$deadline"; then
                log "PRE-EXISTING $SERIAL is booted (sys.boot_completed=1); this invocation did not start it and will not stop it"
                return 0
            fi
            sleep_before_retry "$deadline" || break
        done
        die "timed out after ${BOOT_TIMEOUT}s waiting for sys.boot_completed=1 on the existing $SERIAL"
    fi

    [ -x "$EMULATOR_BIN" ] || die "emulator not found at $EMULATOR_BIN; run ./android/scripts/sdk.sh install first"
    local avd_home="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
    [ -f "$avd_home/$AVD_NAME.ini" ] || die "AVD $AVD_NAME not found in $avd_home; run ./android/scripts/sdk.sh avd first"

    # Hardware acceleration diagnostics (never fatal: software fallback works,
    # just slower).
    local accel_output="" accel_rc=0
    accel_output="$(run_bounded "$deadline" bash -c 'exec "$@" 2>&1' _ "$EMULATOR_BIN" -accel-check)" ||
        accel_rc=$?
    log "accel-check (exit $accel_rc): $accel_output"
    if [ "$accel_rc" -ne 0 ]; then
        log "warning: hardware acceleration unavailable; first boot can take several minutes"
    fi

    [ "$(now_epoch)" -lt "$deadline" ] || die "startup deadline expired before launching $SERIAL"
    : >"$LOG_FILE" || die "cannot write emulator log $LOG_FILE"

    # Claim the port before the spawn: the record carries this invocation's
    # launch token, so a concurrent run sees the claim and cleanup can identify
    # the child even if it dies before the PID is known.
    log "recording launch token $LAUNCH_TOKEN for $SERIAL before the spawn"
    write_state pending "" "$LAUNCH_TOKEN" || die "cannot record launch token $LAUNCH_TOKEN in $STATE_FILE"
    # Cleanup is armed before the spawn and stays armed across the handoff, so
    # a failed start or an interrupt terminates the child it launched.
    CLEANUP_ARMED=1
    log "starting emulator -avd $AVD_NAME -port $PORT headless (log: $LOG_FILE)"
    nohup "$EMULATOR_BIN" \
        -avd "$AVD_NAME" \
        -port "$PORT" \
        -no-window \
        -no-audio \
        -no-boot-anim \
        -no-snapshot \
        -gpu software \
        </dev/null >"$LOG_FILE" 2>&1 &
    LAUNCHED_PID=$!
    LAUNCHED_START="$(process_start_time "$LAUNCHED_PID")"
    [ -n "$LAUNCHED_START" ] || die "cannot record the process start identity of pid $LAUNCHED_PID; see $LOG_FILE"
    write_state "$LAUNCHED_PID" "$LAUNCHED_START" "$LAUNCH_TOKEN" ||
        die "cannot record launch identity for pid $LAUNCHED_PID in $STATE_FILE"

    local began
    began="$(now_epoch)"
    while [ "$(now_epoch)" -lt "$deadline" ]; do
        if ! kill -0 "$LAUNCHED_PID" 2>/dev/null; then
            log "emulator process died during startup; last log lines:"
            tail -n 20 "$LOG_FILE" >&2 || true
            die "emulator $SERIAL failed to start"
        fi
        if boot_completed "$deadline"; then
            log "STARTED $SERIAL (pid $LAUNCHED_PID, boot_completed=1 after $(( $(now_epoch) - began ))s, token $LAUNCH_TOKEN)"
            return 0
        fi
        sleep_before_retry "$deadline" || break
    done

    die "timed out after ${BOOT_TIMEOUT}s waiting for sys.boot_completed=1 on $SERIAL (log: $LOG_FILE)"
}

stop() {
    if [ ! -f "$STATE_FILE" ]; then
        log "no runner-owned launch recorded for $SERIAL; pre-existing emulators and physical devices are left running"
        return 0
    fi
    local state_pid="" state_start="" state_token=""
    read_state || die "cannot read launch identity from $STATE_FILE"
    if [ -n "$CALLER_TOKEN" ] && [ "$CALLER_TOKEN" != "$state_token" ]; then
        log "the launch recorded for $SERIAL belongs to another invocation; leaving pid $state_pid running"
        return 0
    fi
    if [ "$state_pid" = pending ]; then
        log "a launch of $SERIAL is still starting (token $state_token); leaving it alone"
        return 0
    fi
    log "stopping runner-owned emulator $SERIAL (pid $state_pid)"
    terminate_launched "$state_pid" "$state_start" ||
        die "could not confirm termination of pid $state_pid; $STATE_FILE is kept"
    # Let adb drop the device entry so the next run does not read a stale port.
    local deadline=$(( $(now_epoch) + DRAIN_TIMEOUT ))
    while [ "$(now_epoch)" -lt "$deadline" ]; do
        if ! device_present "$deadline"; then
            log "$SERIAL is no longer listed by adb"
            return 0
        fi
        sleep_before_retry "$deadline" || break
    done
    log "warning: $SERIAL is still listed by adb; it normally disappears within a few seconds"
}

case "$ACTION" in
    start | stop) ;;
    *) usage ;;
esac

mkdir -p "$STATE_DIR" || die "cannot create $STATE_DIR"
# Probe stderr lands here so a failed adb call can be reported with adb's own
# reason rather than as an unexplained timeout.
PROBE_ERROR_FILE="$(mktemp "${TMPDIR:-/tmp}/phrasematch-adb-stderr.XXXXXX")" || PROBE_ERROR_FILE=""
trap on_exit EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
acquire_lock
"$ACTION"
release_lock
