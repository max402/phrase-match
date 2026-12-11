# T-003b — Shared wire schema module

## Goal
Make the SSE event and error envelope schemas a single source of truth that the contract tests and the web generator both import, instead of the web generator parsing declarations out of the contract test file.

## Exact scope
- Move the wire event schemas (accepted, preview, complete, lookup_error) and the HTTP error envelope from `contract/tests/contract.test.mjs` into `contract/wire.schema.json` (or a data-only `contract/wire-schemas.mjs`).
- Update `contract/tests/contract.test.mjs` to import them. In the fixture checker, look up event names with own-property checks only (`Object.hasOwn`), and add a test with `constructor`, `toString` and `__proto__` event names.
- Update `web/generate-schemas.mjs` to read the new module, regenerate `web/schemas.gen.mjs`, and keep the test that the generated copy matches its sources.

## Out of scope
Schema content changes, backend, macOS.

## How to test
```bash
npm ci --prefix contract
npm --prefix contract test
node --test web/*.test.mjs
```
Both suites pass with no change in accepted/rejected fixtures.

## Branch name
`task/T-003b-shared-wire-schemas`

## Definition of done
Both suites pass; commit `T-003b: share wire schemas between contract tests and web client`.
