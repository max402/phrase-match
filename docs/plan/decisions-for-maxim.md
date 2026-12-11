# Decisions for Maxim

The local macOS PoC can start now with SwiftPM, loopback services and the deterministic fake. These decisions govern what happens beyond that baseline.

## D1. Live model, input privacy, and spend

**Options**

- **Fake only.** Keep all demo input on the Mac. Demonstrate the workflow against known phrases and record the coverage limit.
- **Local model runtime.** Keep inference on your machine, with quality and latency dependent on the model, hardware, and load.
- **Hosted model.** Benchmark a provider that accepts structured requests. Confirm its terms for content retention, training, data region, and cost before enabling it.

**Recommendation.** Keep the fake as the default. For live evaluation, start with one approved hosted candidate if sending an explicit test phrase is acceptable. Choose a local candidate if input must stay on the Mac. Share the endpoint, model, credential source, permitted inputs, and spending ceiling with the coordinator. Start with synthetic or public test phrases and measure usefulness, first-result latency, completion, and spend before allowing personal writing.

**Blocked until decided.** T-018 and T-019, arbitrary-phrase live evaluation, and any claim about live latency, quality, or cost. The offline PoC and two first-wave tasks can proceed.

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

**Blocked until decided.** Scoping the first full web release, expanding the language corpus, and designing cross-device sharing. T-015's local browser companion can proceed once the Mac flow is integrated.

## Maxim's answers (2026-12-11)

- **D0 client direction:** confirmed — macOS PoC → web → Android app later.
- **D1 live model:** try the local models first (Mac Studio `flash-next` / Qwen3.8 Flash Next, M4 `qwen4`). The coordinator runs the example phrases through both and Maxim decides from the results whether they are good enough.
- **D2 pilot:** Maxim's Mac only.
- **D3 web slice:** agreed — web lookup in the same languages first, then decide sync from usage.
- **P1:** push `main` to GitHub.
- **P2 review rounds:** unlimited; quality over number of iterations.
- **GUI check** for T-002/T-010/T-011/T-012: OK.
