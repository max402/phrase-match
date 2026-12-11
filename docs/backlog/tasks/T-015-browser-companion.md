# T-015 — Browser lookup companion

## Goal

Prove the lookup contract works in a browser against the real PoC backend.

## Context

Read [§1–§2](../../plan/poc-plan.md#1-goal-and-exit-criteria) and [§4](../../plan/poc-plan.md#4-api-and-event-contract).

Depends on T-008, T-014, T-020 and T-021. This is the PoC browser integration check. T-022 builds on this page.

## Exact scope

- Create `web/index.html`, `styles.css`, `app.mjs`, and `server.mjs`. Wire a minimal native form and accessible status update to T-021's lookup client and T-020's renderer. Keep an active request identity and ignore events and errors from superseded requests. Replace the preview with the complete card and clear it on error.
- Use a dependency-free loopback Node server on port 4173. Whitelist the static file routes and forward exactly `POST /api/v1/lookups` to the configured loopback backend. Check Host and browser Origin; use a fixed upstream URL, allowlist forwarded headers, and stream response bytes without buffering. Propagate cancellation.
- Add `web/server.test.mjs` using Node's built-in runner and a mock upstream. Reuse T-020 and T-021's renderer and stream suites.

## Out of scope

Hosting, web history and editing, user accounts, CORS wildcard access, and bundlers.

## Acceptance criteria

- [ ] A user can explicitly submit and see the useful preview before completion. Local browser smoke shows both targets, meaning, examples, notes, warnings, origin and failure state.
- [ ] The browser aborts a superseded request, late events cannot repaint the page, and the proxy terminates its upstream stream on disconnect. The tests reject unexpected routes, Host or Origin.
- [ ] The mock upstream tests prove the first frame arrives while the upstream remains open.
- [ ] Supersession: with a controlled upstream that holds request A open, starting request B makes the proxy close A's upstream connection, and A's late events never repaint B's result (automated in `web/server.test.mjs`, repeated in the browser smoke).
- [ ] Redirects: when the controlled upstream answers `307` or `308`, native browser fetch shows a useful error message (not a blank state for the `opaqueredirect`, status 0 response), and no second POST reaches the redirect target.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
npm ci --prefix contract
node --test web/*.test.mjs
node web/server.mjs
```

With the fake-provider backend and browser server running, open `http://127.0.0.1:4173` and submit both reference phrases. Check visible variants and the dirty-laundry warning. Submit `делать из мухи слона` against a fresh disposable database to see a provisional result followed by the complete card. Submit an unknown phrase to exercise the typed error.

Then point the browser server at the controlled upstream from `web/server.test.mjs` (run it standalone with `node web/server.test.mjs --serve-mock`, which the task adds) to repeat the two checks in a real browser: submit A, then B while A is held open, and confirm only B renders and A's upstream closed; then switch the mock to `307`/`308` and confirm the error text and that the redirect target logged no POST.

## Branch name

`feat/T-015`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-015: exercise semantic lookup SSE in a browser`.

## Architect note (from T-020 review)

Set the page language to English and verify the language changes for Russian source text and German examples during the browser smoke check.

Keep the result container in an English page context so headings, labels and explanations inherit `en` (T-020 note).

## Architect note (from T-021 review)

Keep the single-POST policy at the upstream proxy and verify that aborting a superseded lookup closes the upstream stream.

Verify single-POST redirect behavior with native browser fetch: a manual redirect appears as `opaqueredirect` with status 0, so the UI needs meaningful fallback text (T-021 note).

## Notes (from T-021 review)

Allowlist `web/contract-validate.mjs` and `web/schemas.gen.mjs` in the proxy. Verify incremental preview and cancellation through native browser fetch. Fresh checkouts need `npm ci --prefix contract` before the full web suite.
