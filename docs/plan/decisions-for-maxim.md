# Decisions for Maxim

The macOS PoC uses SwiftPM, loopback services and the deterministic fake. These decisions govern what happens beyond that baseline.

## D1. Live model, input privacy, and spend

**Options**

- **Fake only.** Keep all demo input on the Mac. Demonstrate the workflow against known phrases and record the coverage limit.
- **Local model runtime.** Keep inference on your machine, with quality and latency dependent on the model, hardware, and load.
- **Hosted model.** Benchmark a provider that accepts structured requests. Confirm its terms for content retention, training, data region, and cost before enabling it.

**Recommendation after local evaluation.** Keep the fake as the PoC default. If Maxim approves model-assisted drafting, use Flash Next without reasoning to draft cards for a reviewed cache. It averaged 3.42/5; a parseable JSON object was extracted from 50/50 responses (not checked against the card schema), with 12 hallucination flags. All evaluated runs fell short for standalone generation. The proposed draft workflow would queue misses and serve a card only after fluent human review. See the [aggregate results](../../coordination/eval/summary.md); phrase-level evidence is private (in the local `eval-private` repo on Maxim's Mac).

**Pending Maxim's call.** Keep an authored-only catalog or approve Flash Next for drafts and name who reviews them. If approved, record the endpoint, permitted inputs, credential source and usage limits. Rescope T-018 and T-019 for asynchronous drafting and review before assigning them. The offline PoC and first web lookup can proceed with curated fixtures.

## D2. Pilot audience, hosting, and distribution

**Options**

- **Your Mac only.** Use the locally assembled SwiftPM app and local PostgreSQL.
- **A few named testers with local installs.** Each tester runs an independent workspace. Decide how to package and trust the app and who provides setup support.
- **Private hosted pilot.** Evaluate the July OCI path for HTTPS, an authenticated service, per-user history and corrections, and a repeatable signed or notarized Mac distribution channel.

**Recommendation.** Accept the PoC on your Mac first. Ask named writers to validate the workflow after the local exit gates. Commit to hosted OCI and distribution work once a shared pilot justifies the operational and identity work.

**Blocked until decided.** Deploying a shared service, remote tester onboarding, and a Mac distribution commitment. If global registration or packaging fails with Command Line Tools, use the measured failure to decide between a revised SwiftPM approach, installing full Xcode, or changing the interaction requirement. Xcode is unnecessary for the planned first wave.

## D3. First web product slice and language breadth

**Options**

- **Web lookup first with the PoC language pair.** Polish Russian → German and English, then choose account and sync requirements based on usage.
- **Web writer workspace.** Carry history and corrections into the browser in the first web product slice, which brings identity and cross-device storage design forward.
- **Add languages first.** Prove the same workflow with additional source/target combinations and fund native-speaker review and a larger fixture set.

**Recommendation.** Keep macOS as the first PoC client and the local browser companion as the contract proof. Follow it with web lookup in the same languages, then decide on multi-device history, corrections, and additional languages based on pilot feedback.

**Confirmed scope.** The first web slice is lookup in the same languages. History, corrections, cross-device sync and additional languages can be reconsidered from usage. T-015 stays in the PoC and reuses the fixture-tested web modules.

## Maxim's answers (2026-12-11)

- **D0 client direction:** confirmed — macOS PoC → web → Android app later.
- **D1 live model:** try the local models first (Mac Studio `flash-next` / Qwen3.8 Flash Next, M4 `qwen4`). The coordinator runs the example phrases through both and Maxim decides from the results whether they are good enough.
- **D2 pilot:** Maxim's Mac only.
- **D3 web slice:** agreed — web lookup in the same languages first, then decide sync from usage.
- **P1:** push `main` to GitHub.
- **P2 review rounds:** unlimited; quality over number of iterations.
- **GUI check** for T-002/T-010/T-011/T-012: OK.

## D4. Web framework

**Options.** Native HTML, CSS and JavaScript modules with the T-015 Node proxy, or a framework such as React with Vite.

**Recommendation.** Choose native modules for the one-page lookup and reuse T-015. Revisit when several views need shared client state.

**Decision gate.** T-022. T-020 and T-021 can start against fixtures in either case.

## D5. Web hosting

**Options.** Keep the first web slice on Maxim's Mac, or run a private HTTPS pilot on OCI for named testers.

**Recommendation.** Start on the Mac with a separate web database. Choose a private pilot after local acceptance if remote access is needed.

**Decision gate.** T-025 requires a hosted target and a named pilot audience.

## D6. Web authentication

**Options.** Loopback access for Maxim locally, an existing managed sign-in service with a named tester allowlist for a hosted pilot, or product accounts with their own user data.

**Recommendation.** Use loopback access on the Mac. If hosting is approved, put the entire pilot behind managed sign-in and keep history and editing routes private. Revisit product accounts when sync is in scope.

**Decision gate.** T-025 requires a confirmed access method for the approved hosted pilot.
