#!/bin/bash
# Regression: make-ticket.sh rewrites relative links so they resolve from tickets/.
set -eu
MT="$(cd "$(dirname "$0")" && pwd)/make-ticket.sh"
TMP="$(mktemp -d)"; T="$(cd "$TMP" && pwd -P)"; [ -n "$T" ] && [ "$T" != / ]; trap 'rm -rf "$T"' EXIT
mkdir -p "$T/docs/backlog/tasks" "$T/docs/plan" "$T/contract/fixtures"
touch "$T/docs/plan/poc-plan.md" "$T/contract/fixtures/a.json"
printf '[plan](../../plan/poc-plan.md#4-api) [fixture](../../../contract/fixtures/a.json) [web](https://example.com) [anchor](#goal)\n' > "$T/docs/backlog/tasks/T-1.md"
PM_MAIN="$T" "$MT" T-1 docs/backlog/tasks/T-1.md >/dev/null
fail=0
for want in '[plan](../docs/plan/poc-plan.md#4-api)' '[fixture](../contract/fixtures/a.json)'; do
  grep -qF "$want" "$T/tickets/T-1.md" && echo "ok: rewritten link $want" || { echo "FAIL: missing rewritten link $want"; fail=1; }
done
for target in $(grep -o '](\.\.[^)#]*' "$T/tickets/T-1.md" | cut -c3-); do
  [ -e "$T/tickets/$target" ] && echo "ok: $target resolves from tickets/" || { echo "FAIL: $target does not resolve"; fail=1; }
done
grep -qF '](https://example.com)' "$T/tickets/T-1.md" && grep -qF '](#goal)' "$T/tickets/T-1.md" && echo "ok: absolute and anchor links unchanged" || { echo "FAIL: absolute/anchor links changed"; fail=1; }
exit $fail
