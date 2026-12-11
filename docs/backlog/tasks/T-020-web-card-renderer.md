# T-020 — Browser card renderer

## Goal

Render useful provisional and complete PhraseMatch cards in a browser.

## Context

Depends on T-003 and can start now. T-015 and T-022 reuse this module. [Wire fixtures](../../../contract/fixtures/wire/) · [Card contract](../../plan/poc-plan.md#3-card-data-model)

## Exact scope

- Add `web/card.mjs` with `renderPreview(container, preview)` and `renderCard(container, card)`. Replace the container contents on each call. Use native DOM elements, text nodes, semantic headings and ordered lists. Mark source and target text with the appropriate language.
- Show provisional meaning and one variant with its example. On completion, show source, meaning, German and English in contract order, variant rank, register, closeness, examples, usage notes, warnings and origin. Omit empty note and warning sections.
- Add `web/card.test.mjs` with a minimal DOM test double and fixture-driven cases. Keep the module independent of networking and any application framework.

## Out of scope

The page shell, request state, styling, clipboard actions, history and corrections.

## Acceptance criteria

- [ ] Rendering the preview from `generated.sse` displays the provisional label, meaning and variant example. Rendering its complete card replaces all provisional content.
- [ ] Both reference cards display ranked alternatives and their language-specific details, including the dirty-laundry warning. Fixture text containing markup is displayed literally.

## How to test

Run from the worktree root with Node 24.

```bash
node --test web/card.test.mjs
```

## Branch name

`task/T-020-web-card-renderer`

## Definition of done

- [ ] The listed tests and acceptance checks pass against checked-in fixtures.
- [ ] Commit the task on its branch with message `T-020: render provisional and complete cards in the browser`.
