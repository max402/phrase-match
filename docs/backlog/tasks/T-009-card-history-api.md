# T-009 — Card read, history and correction API

## Goal

Make completed lookups browsable and edits safe to repeat or retry.

## Context

Read [§3–§5](../../plan/poc-plan.md#3-card-data-model).

## Exact scope

- Create `backend/src/main/kotlin/app/phrasematch/storage/CardLibrary.kt` for card-by-ID, cursor pagination, and atomic revision compare-and-set. Reuse T-005's SQL mapping with additions in `storage/` if necessary. Keep existing writer paths intact.
- Create `backend/src/main/kotlin/app/phrasematch/http/CardController.kt` and `HistoryController.kt` plus narrowly scoped response handlers. Implement the envelope and ETag contract from §4. Use shared JVM validation. Where T-008 lands later, integrate its general request guard without duplicating middleware.
- Create `backend/src/test/kotlin/app/phrasematch/storage/CardLibraryIntegrationTest.kt` and `backend/src/test/kotlin/app/phrasematch/http/CardHistoryControllerTest.kt`.

## Out of scope

Lookup SSE controllers, DB schema changes, editor UI, shared-user edits or cross-device sync.

## Acceptance criteria

- [ ] Card GET returns current persisted content and strong ETag. Valid PUT increments revision and preserves provenance and source. Distinguish invalid, missing, stale, and absent-precondition cases.
- [ ] Two writers using one original revision get one success and one stale response. The winner's card is what history entries resolve to.
- [ ] Cursor pagination is descending, exclusive and stable across a newer insertion, with `nextBefore:null` on the final page.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
(cd backend && ./gradlew test --tests '*CardLibraryIntegrationTest' --tests '*CardHistoryControllerTest')
```

## Branch name

`task/T-009-card-history-api`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-009: serve history and revisioned card corrections`.

## Architect note (from T-003 round 2)

Return the last item ID as the exclusive cursor when another page exists; keep IDs and cursors as decimal strings.

## Architect note (from T-004 review)

Use `DomainJson` at the HTTP boundary so strict wire rules apply to requests and responses.

## Architect note (from T-005 review)

Reuse the card row mapping and microsecond storage precision for edits and history.
