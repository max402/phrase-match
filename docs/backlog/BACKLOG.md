# PhraseMatch implementation backlog

Maxim confirmed macOS PoC → web lookup → Android.

Dependencies count as met only when merged to GitHub `main`; "in review (PR n)" rows are not yet merged. New work branches from `origin/main` unless it is explicitly stacked on an open PR branch (`BASE=`). Reassess blocked rows after their dependencies land. Each task runs from `tickets/<ID>.md` on branch `feat/<ID>` in its own worktree (`coordination/bin/run-worker.sh`). The worker runs the listed tests and commits; the coordinator opens a PR, runs `architect review <PR>`, and Maxim merges. Times are approximate task sizes for one sitting.

## macOS PoC

> Branches: new work uses `feat/<ID>` with ticket `tickets/<ID>.md` and `-t <ID>`. Tasks finished before 2026-12-11 kept `task/<ID>-<slug>`; T-008 moves to a clean `feat/T-008` rebuild stacked on PR 24; its legacy `task/T-008-lookup-sse` branch carries private eval data and is never pushed (see the [T-008 branch section and pre-push history check](tasks/T-008-lookup-sse.md#branch-name)).

| ID | Title | Worker | Depends on | Status | Description |
|---|---|---|---|---|---|
| [T-001](tasks/T-001-backend-skeleton.md) | Backend skeleton **(first wave)** | flash | — | done | Pin wrapper and JDK, boot Spring and test health. 2–3 h. |
| [T-002](tasks/T-002-swiftpm-skeleton.md) | SwiftPM skeleton **(first wave)** | qwen | — | done | Build/test with CLT and assemble a local app bundle. 2–3 h. |
| [T-003](tasks/T-003-contract-fixtures.md) | Contract and fixtures | flash | — | done | Validate schemas, reference cards, and wire examples. 3–4 h. |
| [T-003b](tasks/T-003b-shared-wire-schemas.md) | Shared wire schema module | qwen | T-003, T-021 | in review (PR 24) | Follow-up from T-021 review. 1–2 h. |
| [T-004](tasks/T-004-backend-domain.md) | JVM card types and validation | flash | T-001, T-003 | done | Implement wire/payload types, normalization and invariants. 2–4 h. |
| [T-005](tasks/T-005-card-store.md) | PostgreSQL card store | flash | T-004 | done | Migrate, seed, resolve and record history atomically. 3–4 h. |
| [T-006](tasks/T-006-fake-provider.md) | Provider port and fixture fake | qwen | T-004 | done | Emit a deterministic preview and final card on a known miss. 1–3 h. |
| [T-007](tasks/T-007-lookup-service.md) | Cache-first lookup service | flash | T-005, T-006 | in review (PR 24) | Bound generation and keep transactions and events consistent. 3–4 h. |
| [T-008](tasks/T-008-lookup-sse.md) | Lookup HTTP and SSE | flash | T-007 | in progress | Expose the streaming endpoint with typed failures and limits. 3–4 h. |
| [T-009](tasks/T-009-card-history-api.md) | Card, history and edit API | qwen | T-005 | done | Implement read endpoints, cursor pagination and revisioned saves. 3–4 h. |
| [T-010](tasks/T-010-macos-hotkey.md) | Mac hotkey and panel | flash | T-002 | done | Register a global shortcut and verify native focus and dismissal. 2–4 h. |
| [T-011](tasks/T-011-swift-api-client.md) | Swift HTTP and SSE client | flash | T-002, T-003 | done | Decode the contract, stream SSE, and expose card/history methods. 3–4 h. |
| [T-011b](tasks/T-011b-swift-timestamps.md) | Swift timestamp precision | qwen | T-011 | done | Follow-up from T-004 review: accept 0–9 fractional digits. <1 h. |
| [T-011c](tasks/T-011c-client-test-flake.md) | Fix flaky client cancellation test | qwen | T-011 | in review (PR 23) | Follow-up: give cancellingInFlightJsonRequestIsNotReportedAsTimeout the same bounded wait (small, next free qwen slot). |
| [T-011d](tasks/T-011d-test-hardening.md) | Harden remaining macOS tests | qwen | T-011c, T-014 | in review (PR 23) | Review follow-ups from T-011c and T-014. <1 h. |
| [T-012](tasks/T-012-macos-lookup.md) | Mac lookup and result view | qwen | T-010, T-011 | done | Wire explicit submit, preview, complete and error states. 2–4 h. |
| [T-013](tasks/T-013-macos-history.md) | Mac lookup history | qwen | T-009, T-012 | done | Page through submissions and open their current cards. 2–3 h. |
| [T-014](tasks/T-014-macos-corrections.md) | Mac card corrections | qwen | T-013 | in review (PR 23) | Edit card text and handle stale saves without losing the draft. 3–4 h. |
| [T-015](tasks/T-015-browser-companion.md) | Browser lookup companion | qwen | T-008, T-014, T-020, T-021 | blocked | Wire the reusable browser modules to the loopback proxy and verify against the real backend. 3–4 h. |
| [T-016](tasks/T-016-poc-smoke.md) | Offline acceptance smoke | flash | T-008, T-009, T-014, T-015 | blocked | Verify the end-to-end routes, restart, and manual client workflow. 3–4 h. |
| [T-017](tasks/T-017-latency-baseline.md) | First-useful latency baseline | qwen | T-016 | blocked | Measure separate stored and fake-cold cohorts. 2–4 h. |
| [T-018](tasks/T-018-live-provider.md) | Approved live provider adapter | flash | T-017, D1 | blocked | Add only the approved adapter with local protocol tests. 3–4 h. |
| [T-019](tasks/T-019-live-evaluation.md) | Live quality and latency evaluation | flash | T-018 | blocked | Measure the approved candidate on holdouts within the agreed budget. 3–4 h. |

T-016 and T-017 close the offline PoC. T-018 and T-019 are optional and still await [D1](../plan/decisions-for-maxim.md#d1-live-model-input-privacy-and-spend). If Maxim approves draft-only use, rescope them before assigning any live-model work.

## Web lookup

The first web slice is Russian → German and English on Maxim's Mac. T-015 stays in the PoC as the browser contract check. Its renderer and transport are built once in T-020 and T-021, then reused in the web app. History, corrections, sync and Android are deferred. The fake provider stays available for offline PoC tests.

| ID | Title | Worker | Depends on | Status | Description |
|---|---|---|---|---|---|
| [T-020](tasks/T-020-web-card-renderer.md) | Browser card renderer | qwen | T-003 | in review (PR 24) | Render provisional and complete cards from checked-in fixtures. 2–3 h. |
| [T-021](tasks/T-021-web-lookup-client.md) | Browser lookup client | qwen | T-003 | in review (PR 24) | Consume semantic SSE over fetch with fixture-driven tests. 3–4 h. |
| [T-022](tasks/T-022-web-lookup-page.md) | Web lookup page | qwen | T-015, [D4](../plan/decisions-for-maxim.md#d4-web-framework) | blocked | Make the lookup page responsive and add examples and copying for writers. 2–4 h. |
| [T-023](tasks/T-023-web-reviewed-lookup.md) | Reviewed-card lookup mode | flash | T-008 | blocked | Serve the authored reference cards in an isolated web profile with generation and history writes disabled. 2–4 h. |
| [T-024](tasks/T-024-web-local-acceptance.md) | Local web acceptance | qwen | T-016, T-017, T-022, T-023 | blocked | Verify the lookup-only web slice against an isolated real backend after macOS acceptance. 2–3 h. |
| [T-025](tasks/T-025-web-hosted-pilot-plan.md) | Hosted web pilot plan | flash | T-024, [D5](../plan/decisions-for-maxim.md#d5-web-hosting), [D6](../plan/decisions-for-maxim.md#d6-web-authentication) | blocked | Specify one approved hosting and access path for a named pilot. 2–3 h. |

T-025 applies if Maxim chooses a hosted pilot. The local web acceptance gate has no hosting, authentication or model decision dependency.
