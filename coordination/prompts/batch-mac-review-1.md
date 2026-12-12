# batch-mac — fix architect review of PR 23

## Goal
Address every finding in the architect review of PR 23 (branch feat/batch-mac) below, with the regression tests it asks for.

## Exact scope
macos/ only.

## How to test
```bash
export DEVELOPER_DIR=/Library/Developer/CommandLineTools
swift test --package-path macos
```

## Definition of done
All tests pass; commit `batch-mac: address architect review of PR 23`.

## Architect review
### Architect review (codex, gpt-6.2-sol)

VERDICT: changes requested

1. **The first save can change list structure.** `save(draft:)` checks list counts only when a conflict or reload has populated `persistedForReview`. A caller can append a valid variant on the first save, and the backend will accept the full replacement. Compare the submitted counts against the persisted card used for `submitRevision` on every save. Add a regression that adds one valid variant before the first save and asserts zero PUTs. [CardEditViewModel.swift:308](https://github.com/max402/phrase-match/blob/8cf9981eca0680e6a2397874d213dc130af938bd/macos/Sources/PhraseMatchCore/CardEditViewModel.swift#L308)

2. **Long validation reports hide errors the writer needs to fix.** The 120-point cap clips the report outside the form’s scroll viewport. Keep a short summary by Save and put the full report in the scrollable form, or give the report its own scroll area. Extend the layout regression to verify that the final error is reachable. [CardEditorView.swift:332](https://github.com/max402/phrase-match/blob/8cf9981eca0680e6a2397874d213dc130af938bd/macos/Sources/PhraseMatchApp/CardEditorView.swift#L332)

3. **The save path misses the backend’s 32 KiB request limit.** A draft can satisfy every field limit and still encode to more than 32 KiB. Check the byte count of the exact JSON body before sending the PUT, surface a validation message, and preserve the draft. Test an oversized draft made of multibyte text whose individual fields are within their limits. [PhraseMatchClient.swift:315](https://github.com/max402/phrase-match/blob/8cf9981eca0680e6a2397874d213dc130af938bd/macos/Sources/PhraseMatchCore/PhraseMatchClient.swift#L315) · [CardController.kt:229](https://github.com/max402/phrase-match/blob/8cf9981eca0680e6a2397874d213dc130af938bd/backend/src/main/kotlin/app/phrasematch/http/CardController.kt#L229)

4. **The immutable-source check accepts canonically equivalent rewrites.** Swift string equality treats precomposed `ё` and `е` plus a combining diaeresis as equal. The backend requires the stored spelling verbatim and rejects that rewrite. Compare the source phrase’s UTF-8 bytes and the language separately. Add a regression that asserts zero PUTs for the decomposed spelling. [CardEditViewModel.swift:600](https://github.com/max402/phrase-match/blob/8cf9981eca0680e6a2397874d213dc130af938bd/macos/Sources/PhraseMatchCore/CardEditViewModel.swift#L600)

5. **The Save-button test can pass while submitting the original text.** The fake returns the scripted corrected card regardless of the request body. After dispatching Save, assert that `saveCalls` contains exactly one call with card B’s ID, revision 1, and the full edited content. Keep the existing assertion that History shows revision 2. [CardEditorAppTests.swift:557](https://github.com/max402/phrase-match/blob/8cf9981eca0680e6a2397874d213dc130af938bd/macos/Tests/PhraseMatchAppTests/CardEditorAppTests.swift#L557)

I reviewed PR head `8cf9981` against its GitHub base using the backlog tickets and prior architect review notes. The base already contains the T-013 history browser. `git diff --check` passed. The prebuilt Swift test runner produced no completion summary, so the reported 107 core and 17 app passes remain unverified in this review.

---
<sub>codex exec via the architect script · run 20261211-221451-codex-49025</sub>
