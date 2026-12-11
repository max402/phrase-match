# T-015 — Browser lookup companion

## Goal

Prove the lookup contract works in a browser after the main Mac flow is ready.

## Context

Read [§1–§2](../../plan/poc-plan.md#1-goal-and-exit-criteria) and [§4](../../plan/poc-plan.md#4-api-and-event-contract).

## Exact scope

- Create `web/index.html`, `styles.css`, `app.mjs`, `sse.mjs`, and `server.mjs`. Build a minimal native form and two result sections. Render provider and fixture content as text and use an accessible status update.
- Use a dependency-free loopback Node server on port 4173. Whitelist the static file routes and forward exactly `POST /api/v1/lookups` to the configured loopback backend. Check Host and browser Origin; use a fixed upstream URL, allowlist forwarded headers, and stream response bytes without buffering. Propagate cancellation.
- Add `web/sse.test.mjs` and `web/server.test.mjs` using Node's built-in runner and a mock upstream. Use shared wire fixtures for stream parsing.

## Out of scope

Hosting, web history and editing, user accounts, CORS wildcard access, and bundlers.

## Acceptance criteria

- [ ] A user can explicitly submit and see the useful preview before completion. Local browser smoke shows both targets, meaning, examples, notes, warnings, origin and failure state.
- [ ] The browser aborts a superseded request and the proxy terminates its upstream stream on disconnect. The tests reject unexpected routes, Host or Origin.
- [ ] The mock upstream tests prove the first frame arrives while the upstream remains open.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
node --test web/*.test.mjs
node web/server.mjs
```

With the real backend and browser server running, open `http://127.0.0.1:4173` and submit both reference phrases. Check visible variants and the dirty-laundry warning. Submit an unknown phrase to exercise the typed error.

## Branch name

`task/T-015-browser-companion`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-015: exercise semantic lookup SSE in a browser`.
