#!/usr/bin/env bash
# Disposable automated PoC smoke (poc-plan §7–§8, GH-38).
#
# This file owns the stack; scripts/poc-smoke.py owns what runs against it.
# The sequence here is fixed:
#
#   1. check that the HTTP and DB ports this run wants are free — a port held by
#      anyone else fails the run immediately, and the listener is left exactly
#      where it was found;
#   2. build the backend and select the executable Boot JAR from backend/build/libs;
#   3. start a uniquely named Compose project, so its `phrasematch-db` volume is a
#      fresh one nobody has written to;
#   4. start the backend against that database with the matching JDBC URL and poll
#      /health with a bounded wait;
#   5. either run the default two phases — phase one, a real restart of the backend
#      process against the same volume, then phase two, which reads the card id and
#      revision phase one left in a temporary state file — or, given a
#      repository-relative scenario, run that script once with the backend URL as
#      its argv[1] in place of both phases;
#   6. audit every captured log against the exit status its run ended with, so a
#      run cannot report a pass the log does not record; and
#   7. tear down: the backend process and the Compose project *this invocation
#      started*, with its volume — never another project, never a listener it did
#      not create.
#
# Usage:  ./scripts/poc-smoke.sh [repository-relative-python-scenario]
#
# Ports default to HTTP 18081 and DB 55433 — the disposable pair, offset from the
# everyday 8080/55432 of poc-plan §7 so this harness can run next to a developer's
# own stack. PHRASEMATCH_PORT and PHRASEMATCH_DB_PORT override them;
# PHRASEMATCH_SMOKE_COMPOSE_PROJECT names the stack, defaulting to a unique name
# per invocation, which is what makes the volume fresh and the teardown precise.
#
# A setup failure, a failed scenario, or evidence that disagrees with the status
# that printed it exits nonzero. The run's logs, backend logs and state file are
# kept in a directory printed at the start and end of the run.

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
HTTP_PORT="${PHRASEMATCH_PORT:-18081}"
DB_PORT="${PHRASEMATCH_DB_PORT:-55433}"
PROJECT="${PHRASEMATCH_SMOKE_COMPOSE_PROJECT:-phrasematch-smoke-$(date +%s)-$$}"
BASE_URL="http://127.0.0.1:${HTTP_PORT}"
DB_URL="jdbc:postgresql://127.0.0.1:${DB_PORT}/phrasematch"
COMPOSE_FILE="$REPO_ROOT/compose.yaml"
SCENARIO="${1:-}"

HEALTH_TIMEOUT_SECONDS=90
STOP_TIMEOUT_SECONDS=30

# Everything the teardown may touch is initialised before the trap is armed, so a
# failure in the earliest step still runs a cleanup that references only set vars.
RUN_DIR=""
BOOT_JAR=""
BACKEND_PID=""
BACKEND_LAUNCHES=0
COMPOSE_STARTED=0
STATE_FILE=""

log() { printf 'poc-smoke: %s\n' "$*"; }
die() { printf 'poc-smoke: error: %s\n' "$*" >&2; exit 1; }

require_tools() {
  local missing=()
  for tool in docker java curl lsof python3 unzip; do
    command -v "$tool" >/dev/null 2>&1 || missing+=("$tool")
  done
  [ "${#missing[@]}" -eq 0 ] || die "this harness needs ${missing[*]}, none of which is on PATH"
  docker compose version >/dev/null 2>&1 || die "docker compose is not available"
}

port_listeners() {
  # The LISTEN sockets on one port, as "command (pid)" — empty when the port is free.
  lsof -nP -iTCP:"$1" -sTCP:LISTEN 2>/dev/null | awk 'NR > 1 {print $1 " (pid " $2 ")"}' | sort -u | paste -sd ', ' -
}

check_port() {
  local listeners
  listeners="$(port_listeners "$1" || true)"
  if [ -n "$listeners" ]; then
    die "port $1 is already served by ${listeners}; this run wants it free and leaves that listener alone"
  fi
}

stop_backend() {
  # Asks the process this script started to exit, then ends it if it would not.
  # Nothing else on the machine is ever sent a signal here.
  local pid="$1" waited=0
  kill -TERM "$pid" 2>/dev/null || return 0
  while kill -0 "$pid" 2>/dev/null && [ "$waited" -lt "$((STOP_TIMEOUT_SECONDS * 2))" ]; do
    sleep 0.5
    waited=$((waited + 1))
  done
  if kill -0 "$pid" 2>/dev/null; then
    log "backend pid $pid ignored SIGTERM after ${STOP_TIMEOUT_SECONDS}s; sending SIGKILL"
    kill -9 "$pid" 2>/dev/null || true
    sleep 0.5
  fi
  wait "$pid" 2>/dev/null || true
}

cleanup() {
  if [ -n "$BACKEND_PID" ]; then
    stop_backend "$BACKEND_PID" || true
    if kill -0 "$BACKEND_PID" 2>/dev/null; then
      log "cleanup: backend pid $BACKEND_PID is still running"
    else
      log "cleanup: backend pid $BACKEND_PID started by this invocation is stopped"
    fi
    BACKEND_PID=""
  fi
  if [ "$COMPOSE_STARTED" = 1 ]; then
    log "cleanup: removing Compose project $PROJECT and its volumes"
    docker compose -p "$PROJECT" -f "$COMPOSE_FILE" down -v --remove-orphans 2>&1 |
      sed 's/^/poc-smoke: cleanup: /' || true
    local leftover
    leftover="$(docker volume ls -q --filter "name=${PROJECT}_" 2>/dev/null | paste -sd ', ' - || true)"
    if [ -n "$leftover" ]; then
      log "cleanup: volumes still present for project $PROJECT: $leftover"
    else
      log "cleanup: no volume remains for project $PROJECT"
    fi
    COMPOSE_STARTED=0
  fi
}
trap cleanup EXIT

check_scenario_argument() {
  case "$SCENARIO" in
    "") return 0 ;;
    /*) die "the scenario must be repository-relative, got $SCENARIO" ;;
  esac
  [ -f "$REPO_ROOT/$SCENARIO" ] || die "scenario $SCENARIO not found in this repository"
}

build_backend_jar() {
  log "building the backend Boot JAR (backend/gradlew bootJar)"
  (cd "$REPO_ROOT/backend" && ./gradlew bootJar --console=plain) || die "the backend build failed"
  local jar
  while IFS= read -r jar; do
    [ -f "$jar" ] || continue
    case "$jar" in *.original) continue ;; esac
    # The repackaged JAR is the one whose manifest launches through Spring Boot's
    # loader; the plain library jar and the .original copy are not executable.
    if unzip -p "$jar" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' |
      grep -q '^Main-Class: org.springframework.boot.loader'; then
      BOOT_JAR="$jar"
      break
    fi
  done < <(ls -t "$REPO_ROOT/backend/build/libs/"*.jar 2>/dev/null)
  [ -n "$BOOT_JAR" ] || die "bootJar left no executable Boot JAR under backend/build/libs"
  log "launching from $BOOT_JAR"
}

start_compose() {
  # A name this invocation picked means a volume namespace nothing else owns; the
  # down -v first is what makes even a reused PHRASEMATCH_SMOKE_COMPOSE_PROJECT
  # start from a fresh volume.
  docker compose -p "$PROJECT" -f "$COMPOSE_FILE" down -v --remove-orphans >/dev/null 2>&1 || true
  COMPOSE_STARTED=1
  log "starting disposable PostgreSQL: project $PROJECT, host port $DB_PORT"
  PHRASEMATCH_DB_PORT="$DB_PORT" docker compose -p "$PROJECT" -f "$COMPOSE_FILE" up -d --wait db 2>&1 |
    sed 's/^/poc-smoke: compose: /' || die "compose up --wait db failed for project $PROJECT"
}

poll_health() {
  local waited=0
  while [ "$waited" -lt "$((HEALTH_TIMEOUT_SECONDS * 2))" ]; do
    if curl -fsS --max-time 2 "$BASE_URL/health" >/dev/null 2>&1; then
      log "GET /health answered 200 after $((waited / 2))s"
      return 0
    fi
    if [ -n "$BACKEND_PID" ] && ! kill -0 "$BACKEND_PID" 2>/dev/null; then
      break
    fi
    sleep 0.5
    waited=$((waited + 1))
  done
  local logf="$RUN_DIR/backend-${BACKEND_LAUNCHES}.log"
  [ -f "$logf" ] && tail -n 20 "$logf" | sed 's/^/poc-smoke: backend log: /' >&2
  die "the backend never answered GET $BASE_URL/health within ${HEALTH_TIMEOUT_SECONDS}s (log: $logf)"
}

start_backend() {
  BACKEND_LAUNCHES=$((BACKEND_LAUNCHES + 1))
  local logf="$RUN_DIR/backend-${BACKEND_LAUNCHES}.log"
  log "backend launch $BACKEND_LAUNCHES: $HTTP_PORT -> $DB_URL (log $logf)"
  PHRASEMATCH_PORT="$HTTP_PORT" PHRASEMATCH_DB_URL="$DB_URL" \
    java -jar "$BOOT_JAR" >"$logf" 2>&1 &
  BACKEND_PID=$!
  poll_health
}

restart_backend() {
  # The restart phase two exists to verify: a different process, the same volume.
  local previous="$BACKEND_PID"
  stop_backend "$previous"
  BACKEND_PID=""
  local waited=0
  while [ -n "$(port_listeners "$HTTP_PORT" || true)" ] && [ "$waited" -lt 40 ]; do
    sleep 0.25
    waited=$((waited + 1))
  done
  [ -z "$(port_listeners "$HTTP_PORT" || true)" ] ||
    die "port $HTTP_PORT is still served after the backend stopped; refusing to start a second backend beside it"
  start_backend
}

run_logged() {
  # Runs one command with its output captured, replays the capture, and audits the
  # capture against the status. A nonzero exit is only trusted when the evidence
  # line records a failed check, and a zero exit only when every check passed.
  local logf="$1"
  shift
  local status=0 audit_status=0
  "$@" >"$logf" 2>&1 || status=$?
  cat "$logf"
  python3 "$REPO_ROOT/scripts/poc-smoke.py" --check-evidence "$logf" --scenario-status "$status" || audit_status=$?
  if [ "$audit_status" -ne 0 ]; then
    die "the run exited $status but its captured evidence does not agree with that claim (log: $logf)"
  fi
  if [ "$status" -ne 0 ]; then
    log "the run exited $status with a recorded failure (log: $logf)"
    exit "$status"
  fi
}

run_default_phases() {
  STATE_FILE="$RUN_DIR/state.json"
  log "phase one against $BASE_URL"
  run_logged "$RUN_DIR/phase-one.log" \
    python3 "$REPO_ROOT/scripts/poc-smoke.py" --phase one --base-url "$BASE_URL" --state "$STATE_FILE"

  log "restarting the backend process against the same database volume"
  restart_backend

  log "phase two against $BASE_URL, reading $STATE_FILE"
  run_logged "$RUN_DIR/phase-two.log" \
    python3 "$REPO_ROOT/scripts/poc-smoke.py" --phase two --base-url "$BASE_URL" --state "$STATE_FILE"
}

run_scenario() {
  # The scenario replaces both default phases and gets the backend URL as argv[1],
  # the same contract scripts/poc-smoke.py documents for its scenario mode.
  log "running scenario $SCENARIO once against $BASE_URL"
  case "$SCENARIO" in
    *.sh) run_logged "$RUN_DIR/scenario.log" bash "$REPO_ROOT/$SCENARIO" "$BASE_URL" ;;
    *) run_logged "$RUN_DIR/scenario.log" python3 "$REPO_ROOT/$SCENARIO" "$BASE_URL" ;;
  esac
}

main() {
  [ "$#" -le 1 ] || die "usage: ./scripts/poc-smoke.sh [repository-relative-python-scenario]"
  require_tools
  check_scenario_argument
  check_port "$HTTP_PORT"
  check_port "$DB_PORT"

  RUN_DIR="$(mktemp -d "${TMPDIR:-/tmp}/poc-smoke.XXXXXX")"
  log "run directory (logs, state file and evidence are kept here): $RUN_DIR"

  build_backend_jar
  start_compose
  start_backend

  if [ -n "$SCENARIO" ]; then
    run_scenario
  else
    run_default_phases
  fi

  log "smoke passed; evidence kept in $RUN_DIR"
}

main "$@"
