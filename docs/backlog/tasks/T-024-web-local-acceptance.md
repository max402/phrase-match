# T-024 — Local web acceptance

## Goal

Verify the first web slice on Maxim's Mac after the offline macOS PoC passes.

## Context

Depends on T-016, T-017, T-022 and T-023. Use a disposable web database and the reviewed-only profile.

## Exact scope

- Write `docs/plan/web-acceptance.md` with exact launch, test and cleanup commands for the loopback proxy, isolated PostgreSQL and reviewed-only backend. Record the browser, viewport widths and observed outcomes.
- Run a real-browser pass for both reference cards, example selection, keyboard submission, copying, an unreviewed phrase and connection loss followed by manual resubmission. Verify the browser port exposes only the intended static files and lookup route. Confirm the isolated database has no lookup history from this pass.
- Run the web suite and the targeted reviewed-only backend tests. Link to T-016's separate fake-miss preview evidence.

## Out of scope

Hosting, remote testers, model evaluation and automation of the manual browser pass.

## Acceptance criteria

- [ ] Both reference cards render with their expected leading variants and warnings. An unreviewed phrase shows a coverage message and leaves the input usable.
- [ ] The web pass succeeds against a separate database with no credentials for a model and no writes to the macOS PoC database.
- [ ] Results identify the two-card coverage limit and distinguish real local acceptance from mock or fake-provider results.

## How to test

```bash
npm ci --prefix contract
node --test web/*.test.mjs
(cd backend && ./gradlew test --tests '*LookupServiceTest' --tests '*LookupControllerTest' --tests '*LookupModeConfigTest')
```

Follow the recorded commands and checklist in `docs/plan/web-acceptance.md` on Maxim's Mac.

## Branch name

`feat/T-024`

## Definition of done

- [ ] The test results, cleanup steps and observed browser checks are recorded.
- [ ] Commit the task on its branch with message `T-024: verify the local web lookup slice`.
