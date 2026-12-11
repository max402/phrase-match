# T-003 — Contract and reference fixtures

## Goal

Create the shared executable wire examples for the Spring, Swift and browser tasks.

## Context

Read [§3–§4](../../plan/poc-plan.md#3-card-data-model) and [§8](../../plan/poc-plan.md#8-testing-and-reference-cards).

## Exact scope

- Create `contract/card-content.schema.json` from §3 and `contract/card.schema.json` for the card envelope. Use Draft 2020-12 and explicit generated/seed provenance alternatives. Register schemas by ID or local path in tests without network resolution.
- Create `contract/fixtures/seed/tighten-screws.json`, `contract/fixtures/seed/dirty-laundry.json`, `contract/fixtures/fake/make-mountain.json`. Each file is `CardContent`. Author short examples and usage notes for both languages. Fixtures must be self-contained.
- Create `contract/fixtures/wire/lookup-request.json`, `stored.sse`, `generated.sse`, `error.sse`, `history-page.json`, and `error.json` in the same directory. Include both a complete card envelope and a real provisional variant in the SSE examples.
- Create `contract/package.json`, `package-lock.json`, `.gitignore`, and `contract/tests/contract.test.mjs`. Use Node 24, built-in test runner, and a pinned Draft 2020-12 validator such as Ajv 8.

## Out of scope

Application implementation, external test corpus imports, and retrieval ranking logic.

## Acceptance criteria

- [ ] Tests validate all curated cards and complete event envelopes. Reject bad language order, missing example, malformed warning, and invalid provenance.
- [ ] SSE fixtures have documented event names and order, blank-line frame boundaries, UTF-8 characters, and one terminal event per completed stream.
- [ ] The fixture-only test command works without a database or model API key.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
npm ci --prefix contract
npm --prefix contract test
```

## Branch name

`task/T-003-contract-fixtures`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-003: define shared schemas and reference fixtures`.
