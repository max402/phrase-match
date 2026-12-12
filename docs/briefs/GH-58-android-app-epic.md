# Epic: Android app

Goal: an Android phone app for PhraseMatch that covers the MVP scope below against the existing backend contract, consistent with the iOS app's shared-code decision. It replaces the July plan in #4.

## Context (as of 2026-12-12)

- The product direction confirmed by the owner on 2026-12-11 is: macOS PoC, then web, then mobile. The owner now wants the mobile clients planned as two epics, one for iOS and one for Android, so the work can start as soon as the PoC contract is stable.
- What exists on `main`: the Spring Boot/Kotlin backend (`backend/`) with cache-first lookup over HTTP and semantic SSE; the shared wire contract (`contract/card.schema.json`, `contract/card-content.schema.json`, fixtures and contract tests); the macOS SwiftPM client (`macos/`: lookup, streamed preview, history, card editing with revision conflicts); the browser companion (`web/`). Read `docs/plan/poc-plan.md` and `docs/plan/decisions-for-maxim.md` first.
- Lookup today: Russian source phrase in, one card out with ranked German and English variants, examples, usage notes and origin. Cards are stored and reused; edits are revisioned (stale save keeps the server revision and the user's draft).
- Card generation uses the owner's local model (Mac Studio "Flash Next" with reasoning, concise Russian card format). Generation can take tens of seconds, so streaming progress and a stored-hit fast path matter on mobile.
- Hosting: the pilot is "Maxim's Mac only" (decision D2). There is no hosted backend yet. A phone needs to reach a backend somehow (LAN address of the Mac, a tunnel, or a hosted pilot). This is an owner decision; plan the client so the base URL is configurable and do not plan hosting work inside these epics.
- An older July epic, issue #4 "Develop Android MVP1 app", assumed Kotlin Multiplatform + Compose with Google Sign-In, community features and moderation. That scope predates the current direction. Use it as input, not as the plan.
- Toolchain on the owner's Mac: full Xcode at /Applications/Xcode.app with iOS 27.2 simulator runtimes; JDK 21; no Android SDK installed yet. Tests must run headless on this Mac and in GitHub Actions (see #55).

## What the epic must decide in the design

1. Shared code strategy across iOS and Android: Kotlin Multiplatform (shared networking/SSE/cache/state, native or Compose UI) versus native per platform (SwiftUI reusing the macOS Swift client code; Kotlin/Compose on Android). Weigh reuse of the existing macOS Swift code and the Kotlin backend, test tooling on this Mac, and the literal-minded coding workers (qwen, flash) who implement the tickets. Make one recommendation that both epics follow, and say what the other epic must reuse.
2. Minimum OS versions, project layout (new top-level folder), build and test commands that work headless.
3. Offline behaviour: previously retrieved cards and history readable offline; novel lookups need the network.
4. How the app gets text in: typing, paste, and the platform share sheet / text-selection action ("look up this idiom" from another app), as the mobile analogue of the macOS hotkey.

## MVP scope for each mobile app

- Lookup screen: type or paste a Russian phrase, see streamed progress and the provisional card, then the completed card (meaning, ranked de/en variants, examples, register, usage notes, origin).
- Clear states for invalid input, no network, backend unreachable, generation failure (retryable), and timeouts.
- History list of completed lookups; open an earlier card.
- Edit and save a card with revision-conflict handling identical in behaviour to macOS.
- Local cache of retrieved cards and history for offline reading.
- Settings: backend base URL (for the LAN/tunnel pilot), target languages shown.
- Share-sheet / text-selection entry point.
- Accessibility baseline (dynamic type, screen reader labels, contrast) and localisation-ready strings (UI in English and Russian).
- Unit tests for the client logic against the contract fixtures; one UI smoke test on the simulator/emulator; CI job.

## Out of scope

- Store publishing, signing for distribution, TestFlight/Play testing tracks, store listings.
- Accounts, sign-in, community features, moderation, payments.
- Backend hosting and new backend features (raise them as dependencies if the client truly needs one).

Android extra: the SDK is not installed on the owner's Mac yet; the first ticket must make the build and tests run headless (Gradle wrapper, SDK via command-line tools in CI) and document the one-time local setup for the owner.
