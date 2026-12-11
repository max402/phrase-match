Environment notes from the coordinator:
- Full Xcode is being installed on this Mac and its license is not accepted yet, so plain `swift` may exit with a license error. Run Swift commands with `DEVELOPER_DIR=/Library/Developer/CommandLineTools` exported (e.g. `export DEVELOPER_DIR=/Library/Developer/CommandLineTools` first). CLT has no XCTest: use swift-testing.
- The macOS package already has a workaround for the TestingMacros plugin path in macos/Package.swift; keep it.

This branch is based on local branch integration/mac (main + the approved but not-yet-merged macOS tasks T-002/T-010). Build on its macos/ package and the contract/ fixtures. Keep the build CLT-only (no SwiftUI macros, no Xcode plugin paths).

FIX ROUND 1 for T-011b on this branch. Architect review:
VERDICT: CHANGES_REQUESTED

MUST_FIX:

1. In `macos/Sources/PhraseMatchCore/WireModels.swift:95`, use a proleptic Gregorian conversion for the final UTC instant. Foundation’s default Gregorian cutover shifts valid timestamps before October 1582. For example, `1500-03-01T00:00:00Z` resolves to an instant ten days late. Add a regression case for both wire fields using an independently calculated expected instant.

NICE_TO_HAVE:

- In `PhraseMatchClientTests.swift`, tighten the millisecond tolerance or correct the comment. The current assertion passes when `.412377` is truncated to `.412`.

NOTES_FOR_BACKLOG:

- Align `contract/card.schema.json` and the history timestamp pattern in `contract/tests/contract.test.mjs` with the plan’s 0–9 fractional-digit limit. Both currently allow longer fractions.
Do MUST_FIX 1 and the NICE_TO_HAVE (skip the backlog note; contract alignment is handled in T-004).
ALSO (scope extension by the coordinator): PanelLayoutTests.longCompletedCardOpensAtViewportTopWithinBoundedPanel now fails on integration/mac (it passed at 06:36); it likely depends on the current screen's size/visibleFrame. Make the panel layout and its test deterministic and independent of the attached display (inject or stub the screen frame), without weakening what the test checks. Commit with message 'T-011b: fix review round 1 and deterministic panel layout test'.
