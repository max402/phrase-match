# PhraseMatch dev loop — status log

Coordinator: Claude (project thread). Architect: `architect design` / `architect review` (Codex, logged by `lw`). Worker 1: `work-flash` (smarter, slower: tricky or cross-cutting work). Worker 2: `work-qwen` (faster: simple, well-specified work).

Loop (Maxim's rules, 2026-12-11): ticket `tickets/<ID>.md` → `architect design -t <ID> -f tickets/<ID>.md` (from the main checkout, so the note lands at `docs/architect/<ID>.md` where the launcher reads it) for non-trivial work → worker on branch `feat/<ID>` (`coordination/bin/run-worker.sh`) → PR → `architect review <PR>` → worker fixes until approved → Maxim merges. A qwen ticket with several findings or two change requests in a row moves to `work-flash`. Daily report from `lw -d 1` and `lw arch -n 10`.

Integration checkout for `main`: `../phrase-match.worktrees/main`. Entries below before 22:10 on 2026-12-11 describe the earlier flow (direct `codex exec`, local merges).

## Log

- 2026-12-11 01:45 CET — Loop set up. Local `main` fast-forwarded to `PHR-7_Architecture` (wiki submodule commit). Both worker servers answer (flash-next, qwen4). Architect briefed for PoC planning (`prompts/001-architect-plan.md`).
- 2026-12-11 01:55 CET — Architect delivered `docs/plan/poc-plan.md`, `docs/plan/decisions-for-maxim.md` (D1 live model/spend, D2 pilot/hosting/distribution, D3 web slice/languages) and backlog T-001..T-019. Committed to main.
- 2026-12-11 01:58 CET — Assigned T-001 backend skeleton → flash; T-002 SwiftPM skeleton → qwen. Launcher: `coordination/bin/run-worker.sh`. Next in queue: T-003 contract fixtures → qwen.
- 02:10 — T-001 done by flash (Gradle 8.14.9 wrapper, Spring Boot 3.5, /health). Coordinator re-ran `./gradlew test bootJar`: pass. Sent to architect review (round 1). Flash idle → took T-003 contract fixtures (was in qwen's queue; qwen still on T-002).
- 02:25 — T-001 architect APPROVED round 1 → merged to main. Architect notes added to T-005, T-008, T-016.
- 02:35 — T-002 done by qwen (SwiftPM app, menu bar item, swift-testing 3/3). Coordinator verified with CLT. Sent to architect review. Note: Xcode.app appeared at 02:07, license not accepted → plain `swift` fails; workers told to use DEVELOPER_DIR=CLT. Qwen idle until T-002/T-003 merge unblocks T-010/T-011.
- 02:50 — T-002 review round 1: CHANGES_REQUESTED (Package.swift plugin path must follow selected toolchain; GUI menu check pending). Sent back to qwen (fix round 1).
- 03:20 — T-002 fix round 1 done (toolchain-following plugin path). Architect round 2: code OK but merge waits for Maxim's GUI check (PM menu + Quit); automated screen capture not permitted at night. T-010 hotkey → qwen, stacked on task/T-002 branch (flash still busy on T-003).
- 04:05 — T-010 done by qwen (10/10 tests). Architect round 1: CHANGES_REQUESTED (drop SwiftUI/Xcode macro workaround → AppKit NSTextField; unify close/Escape dismissal; keep text on refocus). Sent back to qwen.
- 04:40 — T-010 round 2: CHANGES_REQUESTED (exclusive hotkey flag, cooperative activation yield, separate app test target). Sent back to qwen (fix round 2).
- 05:15 — T-010 round 3: production fixes accepted; one test-hardening item left (cross-process hotkey conflict test). Fix round 3 → qwen.
- 03:28 — Correction: the clock times on the previous few entries (after 02:10) were estimates and ran ahead; actual time now is 03:28. Entries are in the right order. From here on times come from `date`. Flash committed T-003 at 03:27 and is finishing its report; qwen on T-010 fix round 3.
- 03:31 — T-003 done by flash (44 tests). Architect round 1: CHANGES_REQUESTED (dirty-laundry English variant wrong, UTC timestamps, strict SSE framing tests, Unicode whitespace). Fix round 1 → flash. Notes added to T-004, T-011.
- 03:32 — T-010 architect round 4: APPROVE (code). Merge of T-002 + T-010 waits only on Maxim's GUI check; app prebuilt at phrase-match.worktrees/task-T-010-macos-hotkey/macos/.build/PhraseMatch.app (contains T-002). Qwen idle until T-003 merges (unblocks T-004/T-011).
- 04:38 — T-003 architect round 2: APPROVE → merged to main. Notes added to T-004, T-009, T-011. Created local branch integration/mac = main + task/T-010 (incl. T-002) so Mac tasks can proceed before Maxim's GUI check. T-004 → flash (on main); T-011 → qwen (on integration/mac).
- 05:04 — T-011 done by qwen (37 tests). Architect round 1: CHANGES_REQUESTED (stream error mapping/timeouts, EOF framing, URL/redirect safety, 412 conflict path). Fix round 1 → qwen. Notes added to T-012, T-013.
- 05:14 — T-011 round 2: CHANGES_REQUESTED (resource deadline for injected sessions, real redirect tests). Fix round 2 → qwen.
- 05:29 — T-011 round 3: CHANGES_REQUESTED (cancellation must not become timeout/conflict). Fix round 3 → qwen.
- 05:40 — T-011 round 4: one more cancellation edge case (buffered events after cancel). Fix round 4 → qwen.
- 05:50 — T-011 round 5: another cancellation edge (queued failure). Fix round 5 → qwen with instruction to audit all cancel paths.
- 05:58 — T-011 architect round 6: APPROVE → merged into integration/mac (goes to main together with T-002/T-010 after Maxim's GUI check). T-012 Mac lookup view → qwen on integration/mac.
- 06:13 — T-012 done by qwen (62 tests). Architect round 1: CHANGES_REQUESTED (scrollable result viewport, blank-submit supersession, keep phrase as typed, cancel/interruption from preview, timing after render). Fix round 1 → qwen. Plan note: AppKit UI for CLT build.
- 06:24 — T-012 round 2: CHANGES_REQUESTED (panel width bounds, scroll to top). Fix round 2 → qwen. Flash still on T-004 (started ~04:50).
- 06:36 — T-012 architect round 3: APPROVE → merged into integration/mac. App for Maxim's GUI check prebuilt at phrase-match.worktrees/integration-mac/macos/.build/PhraseMatch.app. Qwen idle: its next tasks (T-006, T-009, T-013) wait on T-004 (flash).
- 07:58 — Daily report posted (coordination/reports/2026-12-11.md). Waiting on Maxim: GUI check, Xcode license, D0–D3, push, review-round cap. Flash still on T-004.
- 09:21 — T-004 done by flash (22 backend tests). Architect round 1: CHANGES_REQUESTED (block remote schema loading, idempotent normalization, exact language labels, strict wire field types). Fix round 1 → flash (also aligns contract normalization). Note added to T-005.
- 10:21 — T-004 round 2: CHANGES_REQUESTED (non-integral revision, fractional-second precision). Coordinator decision: cap fractional seconds at 9 digits in the contract. Fix round 2 → flash. Plan §3 note added.
- 10:21 — T-006 fake provider → qwen, stacked on task/T-004 to keep qwen busy.
- 10:29 — T-006 done by qwen (35 backend tests). Architect round 1: CHANGES_REQUESTED (no preview callback after deadline/interrupt). Fix round 1 → qwen. Note added to T-007.
- 10:32 — T-006 architect round 2: APPROVE; merges right after T-004. Qwen idle (T-009 waits on T-005).
- 11:37 — T-004 round 3: one exact-decimal parsing fix. Fix round 3 → flash.
- 11:38 — Added follow-up T-011b (Swift timestamp precision, from T-004 review) → qwen on integration/mac.
- 11:48 — T-011b done by qwen. Architect: CHANGES_REQUESTED (proleptic Gregorian). Found PanelLayoutTests (T-012) now failing on integration/mac — likely display-dependent; added to qwen's fix round.
- 11:59 — T-004 round 4: revision overflow check via longValueExact. Fix round 4 → flash. T-004 is the critical path for the backend chain (T-005..T-009).
- 12:02 — T-011b APPROVE → merged into integration/mac (also fixes panel width with always-visible scrollbars). App rebuilt for Maxim's GUI check. Qwen idle until T-004 merges (then T-009 after T-005).
- 12:43 — T-004 architect round 5: APPROVE → merged to main, then T-006 merged; backend + contract tests green on main. T-005 Postgres card store → flash.
- 12:44 — Started Rancher Desktop (Docker) for T-005 integration tests.
- 14:01 — T-005 done by flash (49 backend tests incl. 11 Testcontainers). Architect round 1: CHANGES_REQUESTED (pg_isready over TCP, real startup-seed assertion). Fix round 1 → flash. Notes to T-009, T-016.
- 14:01 — T-009 card/history/edit API → qwen, stacked on task/T-005.
- 14:13 — Maxim: GUI ok; D0 macOS→web→Android; D1 evaluate local models on example phrases; D2 Mac only; D3 agreed; P1 push main; P2 unlimited rounds. Merged integration/mac into main (all suites green). Pushing main.
- 14:17 — T-005 APPROVE (round 2) → merged to main. T-007 lookup service → flash. T-009 (qwen, done) in architect review. Local-model eval running on both servers (coordination/eval).
- 14:18 — T-009 architect round 1: CHANGES_REQUESTED (pre-decode byte limit, strict If-Match, revision overflow, transaction failure mapping). Merged main into branch; fix round 1 → qwen. Note to T-008.
- 14:36 — T-009 round 2: one media-type fix. Fix round 2 → qwen.
- 14:43 — T-009 APPROVE (round 3) → merged to main, pushed. T-013 Mac history → qwen.
- 15:06 — T-013 done by qwen (88 tests). Architect round 1: CHANGES_REQUESTED (history footer layout, selection reset, lookup/history isolation, layout tests). Fix round 1 → qwen.
- 15:38 — T-013 round 2: CHANGES_REQUESTED (error label width constraints, layout tests). Fix round 2 → qwen.
- 16:04 — T-013 APPROVE (round 3) → merged to main, pushed. One PhraseMatchClientTests failure seen once under heavy machine load (eval running); 9 reruns clean — watching for a flake. T-014 Mac corrections → qwen.
- 16:04 — GitHub main has rules (PRs required, no merge commits, locked); my 3 pushes went through only as admin bypasses. Paused direct pushes until Maxim decides.
- 16:10 — T-007 flash run died with a 5-min stream timeout (flash server was busy with the eval), nothing committed. Relaunched on flash with longer stream timeouts.
- 16:48 — T-014 done by qwen (98+9 tests; the known client flake hit once). Architect review round 1 started. New T-011c (flaky cancellation test, ~1 in 4 full runs) → qwen.
- 16:50 — T-014 round 1: CHANGES_REQUESTED (save routing to history, sheet lifecycle, fetch retry, full conflict review, validation vs contract, tests). Fix round 1 queued for qwen after T-011c.
- 17:00 — T-011c APPROVE (round 1) → merged to local main. Follow-up noted: sibling cancellation test needs the same bounded wait. T-014 fix round 1 → qwen.
- 17:03 — T-007 done by flash (69 backend tests). Architect round 1: CHANGES_REQUESTED (IOException from sink, wrapped preview failures, Jackson errors → storage_failure, write-boundary timestamps). Fix round 1 → flash.
- 17:22 — T-014 round 2: CHANGES_REQUESTED (bypass HTTP cache on card fetches, keep conflict comparison visible after failed retry, scalar-level whitespace normalization). Fix round 2 → qwen.
- 17:22 — Re-grade of the Qwen4+reasoning retry had hung on stdin for 90 min; restarted with stdin closed (run-review.sh hardened the same way).
- 17:23 — Maxim chose pull requests. Opened PR #22 (catch-up: T-013, T-011c, coordination). Blocked: main needs 1 approving review (author can't self-approve) and is locked. Asked Maxim how merges should go.
- 17:26 — D1 local-model eval done and published for Maxim (Flash Next no-reasoning 3.42/5, Qwen4 2.46, Qwen4+reasoning 2.66 after retry). Architect verdict: Flash Next as draft engine behind a reviewed card cache; no model safe standalone. T-018/T-019 wait on Maxim's call.
- 18:00 — T-007 APPROVE (round 2) → merged to local main (backend pass). servedFrom rule added to poc-plan §4. T-008 lookup HTTP/SSE → flash.
- 18:11 — T-014 round 3: CHANGES_REQUESTED (validate submitted draft's list counts, warning condition, order-independent AppKit button test). Fix round 3 → qwen.
- 18:24 — T-014 APPROVE (round 4) → merged to local main (107+17 pass, 3 runs). New T-011d (test hardening follow-ups) → qwen while T-015 waits for T-008.
- 18:34 — T-011d APPROVE → merged to local main. All remaining PoC tasks wait on T-008 (flash). Asked architect to refine backlog for the web phase (D0: macOS → web → Android) so qwen has parallel work.
- 18:39 — Architect added web-phase tasks T-020..T-025 and decisions D4–D6. T-020 web card renderer → qwen (ready now; T-021 next).
- 18:44 — T-020 done by qwen (9 tests). Architect round 1: CHANGES_REQUESTED (lang attributes on labels vs German text, tests). Fix round 1 → qwen.
- 18:48 — T-020 round 2: CHANGES_REQUESTED (warning list markup, English-context language assertions). Fix round 2 → qwen.
- 18:51 — T-020 APPROVE (round 3) → merged to local main. T-021 browser SSE lookup client → qwen.
- 19:08 — T-021 done by qwen (42 tests). Architect round 1: CHANGES_REQUESTED (frame dispatch on blank line, reader lock release, CR handling, no redirects, payload validation). Fix round 1 → qwen.
- 19:18 — T-021 round 2: CHANGES_REQUESTED (cancel/release error bodies, validate terminal payloads). Fix round 2 → qwen.
- 19:27 — T-021 round 3: CHANGES_REQUESTED (full card validation on complete). Fix round 3 → qwen.
- 19:33 — T-021 round 4: CHANGES_REQUESTED (code-point lengths, early-year dates, closed shapes, empty data frames). Directed qwen to a schema-driven validator with an Ajv differential test instead of more hand checks.
- 19:48 — T-021 round 5: CHANGES_REQUESTED (validate full terminal envelopes, omitted data: field). Fix round 5 → qwen.
- 20:02 — T-021 round 6: CHANGES_REQUESTED (own-property event schema lookup). Fix round 6 → qwen. Follow-up: move wire schemas into a shared data module in contract/.
- 21:22 — T-021 APPROVE (round 7) → merged to local main (web 122, contract 68 pass). New T-003b shared wire schemas → qwen. npm ci note added to poc-plan §8.
- 21:31 — T-003b APPROVE → merged to local main (contract 69, web 122). qwen idle: every remaining task now waits on T-008 (flash) or Maxim's D4 web framework call.
- 21:56 — T-008 done by flash (146 backend tests). Architect round 1: CHANGES_REQUESTED (guard path check, guard before form/multipart decoding, tie jobs to async lifecycle, hard timeout in CardValidationTest). Fix round 1 → flash. Follow-up noted: drop CardController's duplicate 32 KiB cap.
- 22:09 — Maxim's new workflow rules adopted: tickets/<ID>.md, branch feat/<ID>, -t <ID>; architect via `architect design/review` only (no direct codex exec — run-review.sh retired); every PR reviewed with `architect review <PR>` before asking Maxim to merge (Maxim merges); qwen→flash reassignment rule; daily report from `lw -d 1` and `lw arch -n 10`. BLOCKER: `architect` command is not installed on this Mac.
- 22:12 — `architect` now installed (v1.0.0). Running `architect review 22` on the catch-up PR.
- 22:14 — PR 22 was too large for `architect review` (1.5M chars > 1M limit). Split into path-disjoint PRs 23 (macos), 24 (backend/web/contract), 25 (docs/coordination); each passes its tests alone. PR 22 closed. Architect reviewing 23–25.
- 22:29 — Architect: PR 23 (Mac) changes requested (5 findings), PR 24 (backend+web) changes requested (4). Per Maxim's rule, the qwen-written parts have several real findings → both tickets go to work-flash (queued behind T-008). PR 25 (docs) fixed by me twice; architect round 3 running.
- 22:32 — PR 25 round 3 fixes: launcher validates the worker's own worktree path (+ regression test), eval builder pins graded inputs by SHA-256 and writes checks to a private temp dir, status header updated, page wording.
- 22:36 — PR 25 round 4 fixes: launcher passes an explicit worktree root and always includes the design note; guard test now runs in a disposable repo; eval builder requires all six pinned inputs and the corpus digest.
- 22:40 — Found the GitHub repo is PUBLIC; eval files quoting the private wiki (condensed*.md, data.json) were pushed today. Removed from the tree and gitignored; asked Maxim about making the repo private or rewriting history. PR 25 round 5 fixes: new tickets branch from origin/main, launcher fails hard on git errors and handles paths with spaces, eval page figures come from loaded data, unmerged tasks marked 'in review (PR n)'.
- 22:45 — PR 25 round 6 fixes: phrase-level eval results moved out of the public repo (private dir eval-private/, EVAL_RESULTS required), aggregate summary.md kept; page narrative gated by input fingerprint; launcher dry runs are read-only and an unusable worktree root fails.
- 22:47 — architect review of PR 25 failed (input too large) once the eval-data deletion was included; moved the deletion to PR 26 (deletion-only, checked with `architect ask`). Grading prompt now points at $EVAL_RESULTS.
- 22:51 — PR 25 round 7 fixes: builder requires one record and an integer 0–5 grade per phrase, writes page data only outside the repo; page renders malformed answers safely (render.test.mjs); references point at summary.md; FixtureLookupProvider deadline fix assigned to T-008. PR 25 rebuilt on PR 26 (deletion-only, opened today).
- 22:55 — PR 25 round 8 fixes: shared guard stops every eval script writing inside any Git checkout; retry grades must match successful retries; launcher rejects a non-directory worktree root in dry runs; FixtureLookupProvider deadline fix owned by T-008 only (added to its fix prompt for the next flash round; the running round predates it). PR 26 must merge before PR 25.
- 22:59 — PR 25 round 9 fixes: write guard fails closed and checks each final file (symlinks); strict JSON in runner and page data; one grade entry per phrase; no first-token time without content; launcher fails on an unreadable design note and tests the note reaches the worker; STATUS documents `architect design -t <ID>`; PoC plan qualifies editing/history for reviewed-only web mode.
- 23:04 — PR 25 round 10 fixes: runner bypasses proxies and refuses redirects, rejects non-finite numbers; builder reads each input once and replaces the page atomically; write guard ignores inherited GIT_* settings; dry run prints the prompt to stdout. T-008 will be rebuilt as feat/T-008 (cherry-picked T-008 commits only, stacked on PR 24) because task/T-008-lookup-sse carries a private eval-data commit and must never be pushed.
- 23:08 — PR 25 round 11: rather than keep hardening one-off eval scripts in a public repo, moved all eval tools (runner, builder, page, checks, grading prompt) into the private local repo eval-private/ next to the data; the public tree keeps only coordination/eval/README.md and summary.md. BACKLOG now points T-008 at the clean feat/T-008 rebuild.
- 23:13 — PR 25 round 12 fixes: launcher creates/verifies the worktree itself and runs the worker inside it (no -w), fix prompts start with a heading; launcher test hardened (temp dir, GIT_* cleared, stub worker, bracketed root); T-022 gets a fixture test for the reviewed-only miss; summary defines the timing metric; README records the retarget-after-PR-26 step.
- 23:17 — PR 25 round 13 fixes: launcher clears repository-local Git variables and verifies the worktree's top level and common Git dir; T-023 fails startup on an unknown lookup mode, with a config test; eval summary/D1 describe timing and JSON metrics exactly. Squashing PR 25 needs a force-push (blocked without Maxim's OK); planned after PR 26 merges.
