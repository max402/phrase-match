# T-001 — Backend skeleton

## Goal

Create the JVM entry point and the build and test commands for later tasks.

## Context

Read [§2 and §7](../../plan/poc-plan.md#2-system-and-components).

## Exact scope

- Create `backend/settings.gradle.kts`, `backend/build.gradle.kts`, `backend/.gitignore`, `backend/gradlew`, `backend/gradlew.bat`, and `backend/gradle/wrapper/` with a pinned distribution checksum. Use the Gradle wrapper or a temporary downloaded distribution to generate it.
- Create `backend/src/main/kotlin/app/phrasematch/PhraseMatchApplication.kt`, `http/HealthController.kt` under that package, and `backend/src/main/resources/application.yml`. Default binding is `127.0.0.1:8080`, with port from `PHRASEMATCH_PORT` when present.
- Create `backend/src/test/kotlin/app/phrasematch/http/HealthControllerTest.kt`. Use an MVC slice or standalone test so the liveness test remains independent of database setup.

## Out of scope

PostgreSQL, provider, SSE, root-file edits, and CI.

## Acceptance criteria

- [ ] Running the wrapper from `backend/` selects the pinned Gradle distribution and uses JDK 21.
- [ ] `GET /health` responds with HTTP 200 and `{"status":"ok"}`.
- [ ] The application builds a runnable Boot jar and passes its HTTP health test.

## How to test

Run from the worktree root on Maxim's Mac.

```bash
(cd backend && ./gradlew --version)
(cd backend && ./gradlew test bootJar)
```

## Branch name

`task/T-001-backend-skeleton`

## Definition of done

- [ ] The listed tests and acceptance checks pass.
- [ ] Commit the task on its branch with message `T-001: scaffold the Spring Boot backend`.
