# Decisions for Maxim

The local macOS PoC can start now with SwiftPM, loopback services and the deterministic fake. These decisions govern what happens beyond that baseline.

## D1. Live model, input privacy, and spend

**Options**

- **Fake only.** Keep all demo input on the Mac. Demonstrate the workflow against known phrases and record the coverage limit.
- **Local model runtime.** Keep inference on your machine, with quality and latency dependent on the model, hardware, and load.
- **Hosted model.** Benchmark a provider that accepts structured requests. Confirm its terms for content retention, training, data region, and cost before enabling it.

**Decision (2026-12-13).** Approved: Flash Next with reasoning on Maxim's Mac Studio LAN runtime. The coordinator confirmed on 2026-12-13 that Maxim approved this model and that Maxim reviews every draft himself. A reasoning trial produced 46 cards from 49 phrases with a 42-second median time to final draft; both figures are trial results on the evaluated phrase set, not service targets. The offline PoC keeps its deterministic fixture flow, and the live model serves only the review-only draft policy below.

**Approved draft policy.**

- **Entry point.** Only an explicit owner draft request reaches the model: the planned local `draft` command and private review queue in #90, with the adapter in #40. Normal lookup misses keep using the fixture provider, and a draft becomes servable by lookups only after Maxim's review and a separate catalog step.
- **Payload.** One owner-submitted `LookupRequest` and nothing else: exactly the explicitly submitted `phrase`, its `sourceLanguage`, and its `targetLanguages`, plus the separately configured external system prompt. Synthetic example: `{"phrase":"  Делать из мухи слона  ","sourceLanguage":"ru","targetLanguages":["de","en"]}` sent as one non-streaming request to `http://<mac-studio-lan-host>:<port>/v1/chat/completions`. No history, clipboard content, or other apps' text is included.
- **Credential.** A required bearer key is read from `PHRASEMATCH_DRAFT_API_KEY` and sent as `Authorization: Bearer <PHRASEMATCH_DRAFT_API_KEY>`; a request without it fails before any network call. The endpoint, model, prompt file, and prompt version are configured separately, and the private prompt text and the LAN endpoint itself stay out of this repository.
- **Attempts and concurrency.** One attempt per explicit request or re-request. One active owner draft at a time; a second request while one is active is refused rather than queued. A model failure is a terminal outcome for that attempt, and a later explicit re-request is a new attempt.
- **Spend and limits.** No aggregate usage cap. Per attempt: a cap of 16,000 completion tokens total, including reasoning and answer tokens, a ten-minute deadline, and body limits of 64 KiB for the request and 1 MiB for the response.

## D2. Pilot audience, hosting, and distribution

**Options**

- **Your Mac only.** Use the locally assembled SwiftPM app and local PostgreSQL.
- **A few named testers with local installs.** Each tester runs an independent workspace. Decide how to package and trust the app and who provides setup support.
- **Private hosted pilot.** Evaluate the July OCI path for HTTPS, an authenticated service, per-user history and corrections, and a repeatable signed or notarized Mac distribution channel.

**Recommendation.** Accept the PoC on your Mac first. Ask named writers to validate the workflow after the local exit gates. Commit to hosted OCI and distribution work once a shared pilot justifies the operational and identity work.

**Hosting and deployment plan (#195).** The hosting and deployment specification for the first remote web release — the current local topology, the proposed Oracle Cloud hosted topology, the deployment lifecycle, remote access, account authentication, and the five release criteria — is documented in [hosting-deployment.md](hosting-deployment.md). The pilot decision above is unchanged: web access stays local on your Mac until all five release conditions in that plan hold.

**Blocked until decided.** Deploying a shared service, remote tester onboarding, and a Mac distribution commitment. If global registration or packaging fails with Command Line Tools, use the measured failure to decide between a revised SwiftPM approach, installing full Xcode, or changing the interaction requirement. Xcode is unnecessary for the planned first wave.

## D3. First web product slice and language breadth

**Options**

- **Web lookup first with the PoC language pair.** Polish Russian → German and English, then choose account and sync requirements based on usage.
- **Web writer workspace.** Carry history and corrections into the browser in the first web product slice, which brings identity and cross-device storage design forward.
- **Add languages first.** Prove the same workflow with additional source/target combinations and fund native-speaker review and a larger fixture set.

**Recommendation.** Keep macOS as the first PoC client and the local browser companion as the contract proof. Follow it with web lookup in the same languages, then decide on multi-device history, corrections, and additional languages based on pilot feedback.

**Blocked until decided.** Scoping the first full web release, expanding the language corpus, and designing cross-device sharing. T-015's local browser companion can proceed once the Mac flow is integrated.

## Maxim's answers (2026-12-11)

- **D0 client direction:** confirmed — macOS PoC → web → Android app later.
- **D1 live model:** try the local models first (Mac Studio `flash-next` / Qwen3.8 Flash Next, M4 `qwen4`). The coordinator runs the example phrases through both and Maxim decides from the results whether they are good enough. *(History — superseded by the 2026-12-13 D1 decision above.)*
- **D2 pilot:** Maxim's Mac only.
- **D3 web slice:** agreed — web lookup in the same languages first, then decide sync from usage.
- **P1:** push `main` to GitHub.
- **P2 review rounds:** unlimited; quality over number of iterations.
- **GUI check** for T-002/T-010/T-011/T-012: OK.
