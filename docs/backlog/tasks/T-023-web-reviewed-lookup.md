# T-023 — Reviewed-card lookup mode

## Goal

Give the first web slice a lookup mode that serves the authored reference cards.

## Context

Depends on T-008. The initial corpus is the two authored seed fixtures. Maxim's decision on model-assisted drafting is pending. [Lookup contract](../../plan/poc-plan.md#4-api-and-event-contract) · [Web phase plan](../../plan/poc-plan.md#11-web-phase)

## Exact scope

- Add an opt-in backend setting `PHRASEMATCH_LOOKUP_MODE=reviewed-only`. After request validation and `accepted`, use the existing canonical read to serve revision 1 seed cards via `complete` with `servedFrom: "stored"`. Treat missing, generated or edited cards as a non-retryable `unsupported_phrase` with the message “No reviewed card is available for this phrase.”
- In this mode, skip provider admission, previews, model calls and history writes. Keep the default PoC mode and wire shapes. Document the web setup with a separate local database and the lookup-only T-015 proxy.
- An unset `PHRASEMATCH_LOOKUP_MODE` selects the PoC default (`poc`). Any other value than `poc` or `reviewed-only` fails startup with a clear message; never fall back to the PoC path.
- Add review-mode coverage to `LookupServiceTest` and `LookupControllerTest`. Verify a typed storage failure remains retryable.
- Add a configuration-level test (`LookupModeConfigTest`) that starts the application context with `PHRASEMATCH_LOOKUP_MODE=reviewed-only` and checks that a miss calls neither the provider nor the history writer, and that an unknown value such as `reviewed_only` fails startup.

## Out of scope

Review queues, promotion of drafts, new seed content, migrations, live adapters, authentication, and changes to the card/history API.

## Acceptance criteria

- [ ] An authored seed hit returns `accepted` then `complete`. A generated fixture, corrected seed or unknown phrase returns `accepted` then `lookup_error`.
- [ ] The reviewed-only cases invoke neither the provider nor a history write. The default PoC tests still cover preview, generation and repeat hits.

## How to test

```bash
(cd backend && ./gradlew test --tests '*LookupServiceTest' --tests '*LookupControllerTest' --tests '*LookupModeConfigTest')
```

## Branch name

`feat/T-023`

## Definition of done

- [ ] The listed tests and acceptance checks pass in both lookup modes.
- [ ] Commit the task on its branch with message `T-023: add the reviewed-card-only web lookup mode`.
