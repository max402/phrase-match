# phrase-match
Multilingual application that matches idioms by their core meaning

## CI verification

On 2026-12-14 the four component checks (CI / Web, CI / Contract, CI / Backend,
CI / macOS) were verified with the disposable gate-probe PR #140: a baseline
run with four passing checks, a deliberately failing web test that failed only
CI / Web, and its removal in a later commit that returned all four to green
(see the runs linked on https://github.com/max402/phrase-match/pull/140). The
probe also showed the live main rule does not yet list the four checks as
required status checks; applying that rule is a separate maintainer task.
