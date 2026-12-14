# phrase-match
Multilingual application that matches idioms by their core meaning

## CI verification

On 2026-12-14 the four component checks (CI / Web, CI / Contract, CI / Backend,
CI / macOS) were exercised with the disposable gate-probe PR #140: a baseline
run with four passing checks, a deliberately failing web test that failed only
CI / Web, and its removal in a later commit that returned all four to green
(see the runs linked on https://github.com/max402/phrase-match/pull/140).

Enforcement is not yet verified: the live main rule does not list the four
checks as required status checks (re-checked 2026-12-14 — no required status
checks and no rulesets), so with CI / Web failing the probe stayed mergeable
and its recovery only showed the jobs returning to green. GH-114 stays open
until the maintainer activates the four required checks with bypass disabled
and a fresh disposable probe shows GitHub blocking the failing Web check and
clearing that blocker after the test is removed. Applying the rule is a
separate maintainer task.
