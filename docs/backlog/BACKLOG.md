# PoC implementation backlog

**First wave** — start T-001 with **flash** and T-002 with **qwen** now. T-001 writes only `backend/` and T-002 writes only `macos/`. Neither needs an open decision. T-003 is independently ready and can follow T-002 in qwen's queue.

Dependencies refer to tasks integrated into local `main`. Reassess blocked rows after their dependencies land. Start each task on its specified branch in a separate worktree from current local `main`. The worker runs the listed tests and commits on that branch. The coordinator handles review and local integration. Times are approximate task sizes for one sitting.

| ID | Title | Worker | Depends on | Status | Description |
|---|---|---|---|---|---|
| [T-001](tasks/T-001-backend-skeleton.md) | Backend skeleton **(first wave)** | flash | — | done | Pin wrapper and JDK, boot Spring and test health. 2–3 h. |
| [T-002](tasks/T-002-swiftpm-skeleton.md) | SwiftPM skeleton **(first wave)** | qwen | — | done | Build/test with CLT and assemble a local app bundle. 2–3 h. |
| [T-003](tasks/T-003-contract-fixtures.md) | Contract and fixtures | flash | — | done | Validate schemas, reference cards, and wire examples. 3–4 h. |
| [T-004](tasks/T-004-backend-domain.md) | JVM card types and validation | flash | T-001, T-003 | done | Implement wire/payload types, normalization and invariants. 2–4 h. |
| [T-005](tasks/T-005-card-store.md) | PostgreSQL card store | flash | T-004 | done | Migrate, seed, resolve and record history atomically. 3–4 h. |
| [T-006](tasks/T-006-fake-provider.md) | Provider port and fixture fake | qwen | T-004 | done | Emit a deterministic preview and final card on a known miss. 1–3 h. |
| [T-007](tasks/T-007-lookup-service.md) | Cache-first lookup service | flash | T-005, T-006 | done | Bound generation and keep transactions and events consistent. 3–4 h. |
| [T-008](tasks/T-008-lookup-sse.md) | Lookup HTTP and SSE | flash | T-007 | ready | Expose the streaming endpoint with typed failures and limits. 3–4 h. |
| [T-009](tasks/T-009-card-history-api.md) | Card, history and edit API | qwen | T-005 | done | Implement read endpoints, cursor pagination and revisioned saves. 3–4 h. |
| [T-010](tasks/T-010-macos-hotkey.md) | Mac hotkey and panel | flash | T-002 | done | Register a global shortcut and verify native focus and dismissal. 2–4 h. |
| [T-011](tasks/T-011-swift-api-client.md) | Swift HTTP and SSE client | flash | T-002, T-003 | done | Decode the contract, stream SSE, and expose card/history methods. 3–4 h. |
| [T-011b](tasks/T-011b-swift-timestamps.md) | Swift timestamp precision | qwen | T-011 | done | Follow-up from T-004 review: accept 0–9 fractional digits. <1 h. |
| [T-011c](tasks/T-011c-client-test-flake.md) | Fix flaky client cancellation test | qwen | T-011 | done | Follow-up: give cancellingInFlightJsonRequestIsNotReportedAsTimeout the same bounded wait (small, next free qwen slot). |
| [T-011d](tasks/T-011d-test-hardening.md) | Harden remaining macOS tests | qwen | T-011c, T-014 | ready | Review follow-ups from T-011c and T-014. <1 h. |
| [T-012](tasks/T-012-macos-lookup.md) | Mac lookup and result view | qwen | T-010, T-011 | done | Wire explicit submit, preview, complete and error states. 2–4 h. |
| [T-013](tasks/T-013-macos-history.md) | Mac lookup history | qwen | T-009, T-012 | done | Page through submissions and open their current cards. 2–3 h. |
| [T-014](tasks/T-014-macos-corrections.md) | Mac card corrections | qwen | T-013 | done | Edit card text and handle stale saves without losing the draft. 3–4 h. |
| [T-015](tasks/T-015-browser-companion.md) | Browser lookup companion | qwen | T-008, T-014 | blocked | Demonstrate web lookup against the same streaming contract. 3–4 h. |
| [T-016](tasks/T-016-poc-smoke.md) | Offline acceptance smoke | flash | T-008, T-009, T-014, T-015 | blocked | Verify the end-to-end routes, restart, and manual client workflow. 3–4 h. |
| [T-017](tasks/T-017-latency-baseline.md) | First-useful latency baseline | qwen | T-016 | blocked | Measure separate stored and fake-cold cohorts. 2–4 h. |
| [T-018](tasks/T-018-live-provider.md) | Approved live provider adapter | flash | T-017, D1 | blocked | Add only the approved adapter with local protocol tests. 3–4 h. |
| [T-019](tasks/T-019-live-evaluation.md) | Live quality and latency evaluation | flash | T-018 | blocked | Measure the approved candidate on holdouts within the agreed budget. 3–4 h. |

[D1](../plan/decisions-for-maxim.md#d1-live-model-input-privacy-and-spend) blocks only the optional real-model follow-up. T-001 through T-017 form the offline PoC. When dependencies land out of table order, start the next independent task with an available worker. Verify the Mac hotkey early while backend work continues.
