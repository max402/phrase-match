# T-005 — PostgreSQL card store

## Goal

Persist canonical cards and completed submissions with short, atomic operations.

## Context

Read [§2–§3](../../plan/poc-plan.md#2-system-and-components), [§5](../../plan/poc-plan.md#5-lookup-persistence-and-correction), and [§7](../../plan/poc-plan.md#7-repository-layout-and-commands).

## Exact scope

- Create `compose.yaml` with PostgreSQL 18, service `db`, a healthcheck, local `phrasematch` database/user/password, and loopback port `PHRASEMATCH_DB_PORT` default 55432. Match the database image version in tests.
- Change `backend/build.gradle.kts` and `backend/src/main/resources/application.yml` for Spring JDBC, Flyway PostgreSQL support, Testcontainers and datasource configuration. Default URL is `jdbc:postgresql://127.0.0.1:55432/phrasematch`, overridable by `PHRASEMATCH_DB_URL`.
- Create `backend/src/main/resources/db/migration/V1__cards_and_history.sql` and `backend/src/main/kotlin/app/phrasematch/storage/CardStore.kt`, `JdbcCardStore.kt`, and `SeedCards.kt`. Expose canonical read, atomic resolve-stored-plus-history, and insert-or-read-winner-plus-history. Load the two seed fixtures at startup idempotently; keep stable IDs and never replace corrected rows.
- Create `backend/src/test/kotlin/app/phrasematch/storage/CardStoreIntegrationTest.kt` using real PostgreSQL in Testcontainers.

## Out of scope

History paging query, edit operation, lookup orchestration, HTTP, and pgvector.

## Acceptance criteria

- [ ] Flyway migrates a blank database. Repeated seed initialization retains the same rows, IDs, and existing edits.
- [ ] Canonical duplicates resolve to one card and each successful submission appends one history row. Force a write failure to prove the card and history transaction rolls back.
- [ ] Seed data and generated provenance round-trip; no DB transaction boundary includes model execution.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
docker compose config -q
(cd backend && ./gradlew test --tests '*CardStoreIntegrationTest')
```

## Branch name

`task/T-005-card-store`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-005: persist cards and completed lookups in PostgreSQL`.

## Architect note (from T-001 review)

Use `kotlin("plugin.spring")` at the pinned Kotlin version where Spring needs subclass proxies (configuration, `@Transactional` services).

## Architect note (from T-004 review)

Canonical lookup keys use normalization NFC → White_Space collapse → trim → lowercase(ROOT) → NFC (final NFC makes it idempotent). Settle read-side timestamp precision before reusing `CanonicalUtc.parse` elsewhere.
