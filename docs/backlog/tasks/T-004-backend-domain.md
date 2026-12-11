# T-004 — JVM card types and validation

## Goal

Give storage, provider, and HTTP tasks one set of Kotlin types and validation behavior.

## Context

Read [§3–§5](../../plan/poc-plan.md#3-card-data-model).

## Exact scope

- Create `backend/src/main/kotlin/app/phrasematch/domain/` with `CardContent`, `Card`, provenance, `LookupRequest`, `LookupKey`, request/history DTOs and shared API error types matching §3–§4. Define the preview DTO here or alongside these types.
- Add normalization and validators in `domain/` for request fields, Draft 2020-12 `CardContent`, and cross-field invariants. Pin a JSON Schema validator if needed. Prevent remote schema resolution.
- Change `backend/build.gradle.kts` to package `contract/card-content.schema.json` and `contract/fixtures/` under classpath `contract/`. Add `backend/src/test/kotlin/app/phrasematch/domain/CardValidationTest.kt`.

## Out of scope

SQL, provider execution, controllers, and changes to the shared contract fixtures.

## Acceptance criteria

- [ ] JVM validation accepts every authored fixture and rejects structural and semantic mismatches, including reversed targets and duplicate normalized variants.
- [ ] Normalization handles Unicode combining characters, case and NBSP and preserves punctuation and е/ё.
- [ ] Validate source equality for model content and verbatim source equality on edits. Keep JSON Unicode length semantics in tests.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
(cd backend && ./gradlew test --tests '*CardValidationTest')
```

## Branch name

`task/T-004-backend-domain`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-004: implement JVM lookup types and validation`.

## Architect note (from T-003 review)

Test normalized source equality for provider results and verbatim source equality for edits; use Unicode code-point length for JSON limits.

## Architect note (from T-003 round 2)

Match Unicode `White_Space` normalization and separately reject control characters in single-line fields. Emit uppercase UTC `Z` timestamps.
