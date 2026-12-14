#!/usr/bin/env bash
# Runs the backend Gradle test suite from the backend/ directory with one
# bounded retry for the transient Maven Central HTTP 429 rate limit that a
# Gradle dependency cache miss, an evicted entry, or a brand-new dependency
# can still hit (see the failing job in issue #179).
#
# Usage (no arguments):
#   cd backend && bash ../.github/scripts/run-backend-tests.sh
#
# Behaviour:
#   - Runs ./gradlew test --console=plain, streaming combined stdout and
#     stderr while capturing it in a temporary log (removed on exit).
#   - Checks the Gradle and capture exit statuses separately; a capture
#     (tee) failure is fatal.
#   - Retries once, after a 30 second wait, only when the first invocation
#     exits nonzero and its log shows both a ':compileClasspath' resolution
#     failure and a Gradle "Could not GET"/"Could not HEAD" for
#     https://repo.maven.apache.org/maven2/ that received status 429. The
#     retry runs the identical command with the same Gradle User Home.
#   - Returns the final Gradle exit status when log capture succeeds.
set -u

retry_wait_seconds=30

log_file="$(mktemp "${TMPDIR:-/tmp}/run-backend-tests.XXXXXX")"
trap 'rm -f "$log_file"' EXIT

run_gradle_once() {
  # Streams combined output while capturing it. Returns the Gradle status;
  # exits fatally if the capture itself fails.
  local -a pipeline_statuses
  local gradle_status capture_status
  ./gradlew test --console=plain 2>&1 | tee -a "$log_file"
  # Snapshot PIPESTATUS in one statement: each subsequent command (like the
  # assignments below) would otherwise reset it.
  pipeline_statuses=("${PIPESTATUS[@]}")
  gradle_status="${pipeline_statuses[0]}"
  capture_status="${pipeline_statuses[1]}"
  if [[ "$capture_status" -ne 0 ]]; then
    printf 'run-backend-tests: output capture failed (tee exit %s)\n' \
      "$capture_status" >&2
    exit "$capture_status"
  fi
  return "$gradle_status"
}

retry_matches_429() {
  # True only when the log shows both:
  #   1. a ':compileClasspath' resolution failure, and
  #   2. a "Could not GET"/"Could not HEAD" line for
  #      https://repo.maven.apache.org/maven2/ whose failure records
  #      'Received status code 429'.
  # A 429 from any other host does not match.
  grep -Eq -- "^[[:space:]]*(>[[:space:]]+)?Could not resolve .+ for configuration ':compileClasspath'" "$1" || return 1
  awk '
    /Could not (GET|HEAD) / {
      pending = (index($0, "https://repo.maven.apache.org/maven2/") > 0)
    }
    pending && /Received status code 429/ { found = 1 }
    END { exit(found ? 0 : 1) }
  ' "$1"
}

run_gradle_once
status=$?

if [[ "$status" -ne 0 ]] && retry_matches_429 "$log_file"; then
  printf 'run-backend-tests: Gradle exited %s with a Maven Central 429 on :compileClasspath; retrying once after %ss with the same Gradle User Home\n' \
    "$status" "$retry_wait_seconds"
  sleep "$retry_wait_seconds"
  run_gradle_once
  status=$?
fi

exit "$status"
