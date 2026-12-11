# T-022 — Web lookup page

## Goal

Make the browser lookup practical for writers at laptop and narrow viewport widths.

## Context

Depends on T-015 and Maxim's framework choice. This scope assumes native browser modules. If Maxim chooses a framework, update the page-shell scope before assignment and keep the T-021 transport. [D4](../../plan/decisions-for-maxim.md#d4-web-framework)

## Exact scope

- Extend T-015's page and styles in `web/`. Keep a clearly labelled Russian phrase field, explicit submit, and both German and English result sections. Make long phrases, variant text and examples readable without horizontal page scrolling.
- Offer the two seed phrases as examples that fill the input for explicit submission. Add a Copy action for each completed variant and give accessible success or failure feedback. Reuse T-020's renderer and T-021's client.
- Keep keyboard focus usable through submission, resubmission and copying. Keep the query in the field on error. Display a missing reviewed card as a coverage limit, and offer an explicit retry for retryable failures.

## Out of scope

History, editing, accounts, sync, language expansion, hosting and backend changes.

## Acceptance criteria

- [ ] Enter submits from the field, choosing an example only fills it, and both targets and their warnings remain reachable at 360 px and desktop widths.
- [ ] Copy takes only the selected variant's phrase and announces the outcome. The provisional card has no Copy action.
- [ ] Errors leave a usable form. Superseded lookups cannot repaint it.
- [ ] A fixture-driven UI test (no backend) shows the reviewed-only coverage message for an `unsupported_phrase` lookup error from the reviewed-only mode, and a separate fixture test shows the PoC fake-provider preview. The real reviewed-only backend check belongs to T-024.

## How to test

```bash
npm ci --prefix contract
node --test web/*.test.mjs
node web/server.mjs
```

With the local backend running, use the page with keyboard only and at 360 px and desktop widths. Submit both examples, copy a variant into a text field, and check an interrupted request. Use the PoC fixture backend for a visible preview. The reviewed-only miss is covered by the fixture UI test above (T-022 can land before T-023); T-024 checks it against the real reviewed-only backend.

## Branch name

`feat/T-022`

## Definition of done

- [ ] The listed tests and browser checks pass.
- [ ] Commit the task on its branch with message `T-022: make the web lookup usable for writers`.

Keep the result container in an English page context so headings, labels and explanations inherit `en` (T-020 note).
