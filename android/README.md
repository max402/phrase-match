# PhraseMatch for Android

Native Kotlin / Jetpack Compose application. This Gradle project is
independent of `backend/`: the only shared input is the read-only
`contract/fixtures/` directory, referenced exclusively from test source sets.

Bootstrap ticket: GH-58.1 — reproducible SDK installation plus headless
builds and tests without Android Studio.

## Toolchain (pinned)

| Component | Version |
|---|---|
| Gradle (wrapper) | 8.13 (`distributionSha256Sum` pinned in `gradle/wrapper/gradle-wrapper.properties`) |
| Android Gradle Plugin | 8.11.1 |
| Kotlin + Compose compiler plugin | 2.2.21 |
| KSP (pinned, not yet applied) | 2.2.21-2.0.4 |
| Compose BOM | 2026.06.01 (Compose 1.11.4, Material 3 1.4.0) |
| compile / target SDK | 36 |
| Build Tools | 35.0.0 |
| minSdk | 26 |
| JDK runtime | 21 (Temurin); bytecode target Java/Kotlin 17 |
| Application ID | `dev.phrasematch.android` (Debug: `dev.phrasematch.android.debug`) |

`libs.versions.toml` pins every direct dependency exactly, chosen for the
pinned AGP/SDK combination:

* AGP 8.11.1 runs on Gradle 8.13 (its supported range) and supports
  compileSdk 36.
* Compose 1.11.4 (BOM 2026.06.01) is published against Kotlin 2.1.20
  metadata and coroutines 1.11.0 against Kotlin 2.2.20, so everything is
  consumable by the Kotlin/Compose-compiler 2.2.21 plugin, and every AAR
  declares `minCompileSdk` ≤ 36.
* **Compatibility adjustment:** the initial choice, Compose BOM 2026.12.00
  (Compose 1.13.1 / Material 3 1.5.0), fails `checkDebugAarMetadata`
  because those artifacts require `compileSdk 37` and AGP 9.1 — newer than
  the pinned compile SDK 36 / AGP 8.11.1. For the same reason navigation
  went 2.10.2 → 2.9.8 and lifecycle 2.11.1 → 2.10.0 (the newest releases
  whose AAR metadata does not require API 37). activity-compose 1.13.0
  declares `minCompileSdk 36` and was kept.

## One-time setup

1. **JDK 21.** Gradle and the SDK tools must run on JDK 21 explicitly, even
   when the machine default is newer (macOS ships `java_home` resolution for
   this; the scripts call `/usr/libexec/java_home -v 21`). On this Mac:
   `brew install --cask temurin@21`. On CI, set up JDK 21 first
   (e.g. `actions/setup-java` with `java-version: 21`) and export `JAVA_HOME`.
   `./android/scripts/sdk.sh selftest` is an offline regression check for the
   JDK selection helper: it proves the helper accepts a JDK home **directory**
   (a Linux `JAVA_HOME` from `actions/setup-java` is a directory, and a
   directory is searchable, so it must not be executed as if it were a binary)
   and reports nothing for unusable candidates. It stubs `java` itself, so it
   runs on any host OS without network or a real SDK.
2. **ANDROID_HOME.** Create the SDK directory and export it:
   ```sh
   export ANDROID_HOME="$HOME/Library/Android/sdk"   # macOS default location
   # export ANDROID_HOME="$HOME/Android/Sdk"         # Linux default location
   ```
   A missing `ANDROID_HOME` makes every script in `android/scripts/` fail
   with an actionable message and a nonzero exit. An in-repo location
   (`/android-sdk/`, see `.gitignore`) also works. No `local.properties` is
   required (gitignored if you create one).
3. **SDK components:**
   ```sh
   ./android/scripts/sdk.sh install
   ```
   Downloads the pinned command-line-tools archive
   (`commandlinetools-…-17093898_latest.zip`) for the host OS/arch, verifies
   its published SHA-1 checksum, and installs it under
   `cmdline-tools/latest`. It then installs `platform-tools`,
   `platforms;android-36`, `build-tools;35.0.0`, `emulator` and
   `system-images;android-36;google_apis;arm64-v8a` (Apple Silicon) or
   `…;x86_64` (Linux x64). Re-running preserves what is already there. A
   *complete* command-line tools directory means both `bin/sdkmanager` and
   `bin/avdmanager` are executable; one that is not is never reused.
   Resolution order: a complete `cmdline-tools/latest`, else the newest
   complete **versioned** directory (`cmdline-tools/9.x/…`) reused in place,
   else the validated **unversioned** parent relocated into `latest`, else a
   fresh download. A relocation stages the distribution only (sibling
   directories under `cmdline-tools/` stay exactly where they are), and any
   failure restores the staged entries and the previous `latest` before
   exiting nonzero. Installed packages are skipped; when nothing is pending,
   the license state is reported unchanged and nothing is written.
   * Licenses are **interactive locally**: the script prints the Terms of
     Service URL with the exact package coordinates it wants and refuses to
     continue without a `y`. sdkmanager then reads this run's own stdin, so
     a later prompt can be answered in the same terminal, and **sdkmanager**
     records the accepted license hash — the runner never writes
     `$ANDROID_HOME/licenses` itself. In **CI** (`CI=true`) package
     installation answers the prompt automatically and says so in the log.
4. **AVD (emulator image):**
   ```sh
   ./android/scripts/sdk.sh avd
   ```
   Creates the `PhraseMatch_API_36` AVD (repeatable; an existing AVD is
   preserved). AVDs live in `$ANDROID_AVD_HOME` (default `~/.android/avd`),
   outside the repository.

`adb` and the emulator do not need to be on `PATH`; the scripts always use
`$ANDROID_HOME/platform-tools/adb` and `$ANDROID_HOME/emulator/emulator`.

## Headless test runner

All commands run from the **repository root**:

| Command | Gradle task(s) |
|---|---|
| `./android/scripts/test.sh build` | `:app:assembleDebug` |
| `./android/scripts/test.sh unit` | `:app:testDebugUnitTest` (no emulator needed) |
| `./android/scripts/test.sh ui` | `:app:connectedDebugAndroidTest` |
| `./android/scripts/test.sh all` | assembleDebug, testDebugUnitTest, lintDebug, connectedDebugAndroidTest |

The wrapper is always invoked with `--no-daemon`. Prerequisites (SDK home,
JDK 21, required SDK components, AVD) are validated up front and missing
pieces produce actionable nonzero exits. Task failures propagate.

**Report checking.** Before each test mode the runner deletes the previous
XML report directory; afterwards it counts *executed cases* in the fresh
Gradle XML reports. An executed case is a `<testcase>` with no `<skipped>`
child, counted at testcase level (a suite's `tests=` attribute is not
trusted). An all-skipped suite, a `tests="1"` suite that carries no
`<testcase>`, a missing report directory and malformed XML all count as zero
executed cases and exit nonzero. Gradle's own report bookkeeping
(`<properties>`, `<system-out>`, `<system-err>`) holds no test case.

**Bounded waits.** Emulator selection runs on elapsed-time deadlines, not
per-probe timeouts: every adb call is a capped subprocess that is killed at
the deadline (exit `124`), and no probe starts after the deadline, so a
wedged adb costs at most the remaining wait instead of hanging the run. A
`sys.boot_completed=1` answer counts only when adb exited 0. adb's own
stderr is kept and quoted in the failure report, so an adb that *answers
with an error* is reported as an adb failure with its reason (plus the
`adb kill-server` remedy), never as a timeout. A listing probe that fails
outright — the usual shape of an adb daemon-start race — is retried once
inside the same budget.

**Emulator API level.** The selected serial must report
`ro.build.version.sdk=36`, checked on both selection paths (the default port
and an explicit `ANDROID_SERIAL`). A booted API 35 emulator on the selected
serial fails before Gradle runs, naming the serial and the level it saw.

**Timeouts** (seconds, all overridable): `EMULATOR_BOOT_TIMEOUT` 600,
`EMULATOR_STOP_TIMEOUT` 90, `EMULATOR_LOCK_TIMEOUT` 600,
`EMULATOR_DRAIN_TIMEOUT` 30 in `emulator.sh`; `ADB_CALL_TIMEOUT` 60 (the
API-level probe), `DEVICE_WAIT_TIMEOUT` 120 (an explicitly supplied
emulator) and `DIAGNOSTIC_ADB_TIMEOUT` 10 (the separately capped
`adb devices` dump printed after an expired wait) in `test.sh`.
Runner-owned emulators are stopped on success **and** on failure (EXIT
trap).

### Emulator control

```sh
./android/scripts/emulator.sh start [token]   # headless boot + bounded sys.boot_completed wait
./android/scripts/emulator.sh stop [token]    # stops only the launch this command can identify
```

`start` uses `-no-window -no-audio -no-boot-anim -no-snapshot -gpu software`
on port 5554 (`EMULATOR_PORT` to override) and reports
`emulator -accel-check` results as hardware-acceleration diagnostics (never
fatal: software rendering works, just slower).

**Ownership, by launch token and process identity.** Runner state lives in
`$ANDROID_HOME/phrasematch-runner` (`PHRASEMATCH_EMULATOR_STATE_DIR` to
relocate): `<serial>.lockdir/` is a per-port lock held only while a command
runs, `<serial>.state` records the launch token, the child PID and the
child's `ps -o lstart=` process start time, and `<serial>.log` holds the
emulator's output. `test.sh` generates one token per run, passes it to
`start`, and hands the same token to `stop`.

* `stop` signals only what it can positively identify: the recorded token
  must match **and** the recorded PID must still have the recorded start
  identity (a zombie, a reused PID or a replaced process is left alone). A
  token belonging to another invocation is refused, so a pre-existing
  emulator, a device already booted on the port, or a leftover launch from
  another run is never signalled.
* Without a token argument, `stop` authorizes itself for the launch recorded
  in the state file — that is how a leftover run is cleaned up by hand.
* State is kept until the process is confirmed gone, so an interrupted or
  failed start still knows what to terminate; startup failure and interrupts
  go through the same termination path, and the state file is removed only
  after the exit is confirmed.

Physical devices are never selected: `ANDROID_SERIAL` pointing at a
non-`emulator-*` serial is rejected.

### Selecting an emulator explicitly

`ANDROID_SERIAL=emulator-5554 ./android/scripts/test.sh ui` runs
instrumentation against a supplied emulator. The runner waits for it to list
as `device` with `sys.boot_completed=1` on a bounded deadline
(`DEVICE_WAIT_TIMEOUT`), applies the same `ro.build.version.sdk=36` gate, and
prints one separately capped `adb devices` dump before failing an expired
wait. The variable is exported to Gradle; AGP 8.11.1's connected-test and
install tasks restrict themselves to `ANDROID_SERIAL`, so instrumentation
stays on the selected emulator even when other adb devices are connected. A
non-`emulator-*` serial is rejected before Gradle runs, and an emulator this
run did not launch is never claimed or stopped.

## Accessibility baseline (GH-58/13)

Both activities — the launch activity and the shared-lookup activity — meet
the app's accessibility baseline:

* every interactive control exposes a localized accessible name, a role
  where the default is not enough (the Settings target rows are radio
  buttons named by their labels), and a touch target of at least
  48 × 48 dp;
* target-language sections, the card's section headings and the conflict
  review's two side headings carry `heading()` semantics, and one variant is
  announced as its target language, its one-based rank and its phrase
  ("German, variant 1, …") before its register, closeness note and example;
* progress, preliminary content, cached/offline status, errors and conflicts
  are explicit sentences — never color alone — and the meaningful ones are
  polite live regions whose content changes only with the state, so
  recomposition never re-announces them;
* the editable draft and the stored card are distinguished by their
  localized section headings, in semantics and on screen;
* every screen with fields scrolls and pads for the keyboard, text wraps
  without line limits, and everything stays reachable at a 2.0 font scale on
  a phone-sized viewport.

The automated checks live in
`app/src/androidTest/kotlin/dev/phrasematch/android/ui/AccessibilityTest.kt`
and run with the ordinary instrumentation suite:

```sh
ANDROID_SERIAL=emulator-5554 ./android/scripts/test.sh ui
```

### Measured contrast

The screens take every text color from the Material 3 baseline color scheme
(`lightColorScheme()` / `darkColorScheme()`). `AccessibilityTest` measures
the WCAG 2.1 contrast ratio of every foreground/background pair the screens
put text on, in both themes, and fails below 4.5:1 for normal text (large
text needs only 3:1, which these pairs clear with room to spare). The
ratios are computed from the Material 3 baseline scheme colors the screens
use, in the instrumentation suite:

| Pair | Light | Dark |
|---|---|---|
| Default text (onBackground/onSurface) on background | 16.23:1 | 14.35:1 |
| Field labels (onSurfaceVariant) on surface | 8.88:1 | 10.91:1 |
| primary on background (variant ranks) | 6.12:1 | 10.91:1 |
| secondary on background (section headings, times) | 6.13:1 | 10.91:1 |
| tertiary on background (preliminary label) | 6.15:1 | 10.94:1 |
| error on background (failures, warnings) | 6.21:1 | 10.89:1 |
| onPrimary on primary (button labels) | 6.44:1 | 7.71:1 |
| onSecondaryContainer on secondaryContainer (selected chip) | 13.24:1 | 7.19:1 |
| onError on error | 6.54:1 | 7.66:1 |

### Manual TalkBack checks

Reproducible on any API 36 emulator or device with TalkBack enabled
(Settings → Accessibility → TalkBack, or hold both volume keys):

1. **Lookup.** Open the app. Swiping right announces each control by name —
   "Search a phrase" for the field, "Look up" for the button. Type a
   curated phrase and submit: "Looking up…" is announced once, not on every
   re-render. When the card arrives, swiping announces the source phrase,
   "Meaning", the usage notes, then each target section by its language
   heading; every variant is announced as its language, rank and phrase
   ("German, variant 1, in fremder schmutziger Wäsche wühlen") before its
   register, closeness note and example; warnings, usage notes and origin
   are all reachable.
2. **History.** Open History. The two scope chips are announced as selectable
   chips reporting which is selected. Each row is announced as a button
   carrying its phrase and time; tapping opens the card. With the network
   off, the offline sentence is announced beside the rows.
3. **Editor.** Open a card's editor. Every field is announced with its label
   ("Phrase", "Register", "Why it fits", "Example", …) grouped under its
   target-language heading. Edit a field and press Back: the dialog is
   announced by its heading "Discard unsaved changes?"; "Keep editing"
   returns to the form with the draft intact, "Discard" leaves.
4. **Settings.** Open Settings. The three target choices are announced as
   radio buttons named "Both", "German" and "English", reporting the
   selection; Save, Clear backend and Back are named buttons.
5. **Sharing.** From another app, share a plain text selection to
   PhraseMatch: the compact screen announces the same field and button names
   as lookup, plus "Done".
6. **Scale and keyboard.** Set the display size / font scale to its maximum
   (2.0): every field and action stays reachable by scrolling on every
   screen, with no clipped or overlapping text. Focus the lookup field with
   the keyboard open: the field and its "Look up" button stay visible above
   the keyboard.

## Real-backend acceptance scenario

`scripts/android-backend-acceptance.py` is a scenario of the disposable PoC harness
(`scripts/poc-smoke.sh`): the harness owns the stack — its own Compose database, the
Boot JAR, the backend process, its own listener checks and its own teardown — and the
scenario supplies the device half. It routes the emulator's loopback to the backend the
harness started, runs the one instrumentation case that needs a real backend
(`BackendAcceptanceTest.healthStoredAndGeneratedAgainstBackend`), reads the fresh
Gradle XML for exactly that class and method, and removes the route it created.

```sh
ANDROID_SERIAL=emulator-5554 ./scripts/poc-smoke.sh scripts/android-backend-acceptance.py
```

**Prerequisites.** Everything the harness needs (Docker, a JDK for the Boot JAR,
`curl`, `lsof`, `python3`, `unzip`, both disposable ports free — HTTP 18081 and DB
55433 by default), plus:

* a booted **API 36** emulator whose serial is named explicitly in `ANDROID_SERIAL`.
  The scenario starts no emulator and stops none; it accepts only an
  `emulator-<digits>` serial, and a physical-device serial or a missing one is refused
  before anything is sent to adb. `./android/scripts/emulator.sh start <token>` boots
  one and `stop <token>` puts that same launch down;
* `adb` at `$ANDROID_HOME/platform-tools/adb` (bare `adb` from `PATH` only when
  `ANDROID_HOME` is unset). Every adb call is scoped to the selected serial with `-s`;
* a JDK 21 in the environment Gradle inherits: the scenario calls
  `android/gradlew :app:connectedDebugAndroidTest` itself, so it carries the same JDK
  requirement as the driver above.

**Parameters.** Exactly one argument — the disposable backend's base URL, which
`poc-smoke.sh` passes as `argv[1]`. It must be plain `http` to the IPv4 loopback
(`127.0.0.1`, or `localhost`) with an explicit decimal port in 1…65535, because the
same URL is the host port the mapping forwards to and the URL the app is pointed at:
it travels unchanged as the `phraseMatchBackendUrl` instrumentation argument, where
`BackendEndpoint.parse` applies its local-only-`http` rule to it. `http://[::1]:…` is
refused even though the app's own parser accepts it: `adb reverse` listens on the
emulator's IPv4 loopback, so an IPv6 spelling would reach nothing behind the mapping.
The device is chosen only by `ANDROID_SERIAL` from the environment, never from the
command line.

**The route, and who owns it.** The scenario runs
`adb -s <serial> reverse --no-rebind tcp:<port> tcp:<port>`, so the emulator's
`127.0.0.1:<port>` becomes the host's `127.0.0.1:<port>` and the device reaches the
disposable backend at exactly the URL the harness printed. `--no-rebind` is what makes
a port another run already mapped an event rather than an overwrite: the mapping is
recorded as owned only after adb created it, it is removed in a `finally`, and a run
that lost the race removes nothing — the pre-existing mapping stays and the run fails
its setup. A removal adb will not confirm is a failed `android-reverse-cleanup` check,
never an exception that skips the evidence line.

**What the case proves, and how it is skipped.** The case reads
`phraseMatchBackendUrl` from the instrumentation arguments, opens a `TestAppContainer`
on it — its own database name, online — and then drives only the production session and
client: `GET /health` on the endpoint must answer 200 with `{"status":"ok"}`; the
curated seed phrase must arrive `stored` with no preview frame; the phrase the packaged
fake provider can generate must arrive `generated` on the fresh database and, looked up
again, `stored` under the same card UUID, with the leading variant of each target
matching the curated fixtures both times. With no `phraseMatchBackendUrl` argument the
case skips itself: an ordinary `connectedDebugAndroidTest` run has no backend behind the
emulator's loopback, and it must neither contact one nor fail. The skip lands in the
Gradle XML as a `<skipped>` case, which no report here counts as an executed test.

**Evidence.** The scenario prints exactly one
`poc-smoke-evidence: {"checks":[…]}` line — the shape `poc-smoke.sh --check-evidence`
audits and `.github/scripts/report-smoke.py` reads — with two checks:
`android-backend-acceptance` (the Gradle exit *and* the fresh XML: this class and
method, exactly once, with no `skipped`, `failure` or `error` child) and
`android-reverse-cleanup`. Either one failing makes the scenario exit nonzero. Its own
unit tests use a fake adb, a fake Gradle wrapper and temporary XML:

```sh
python3 -m unittest discover -s scripts/tests -p test_android_backend_acceptance.py -v
```

## Continuous integration

The `CI / Android` job (`.github/workflows/ci.yml`) runs this project's
suites on every change that selects it: anything under `android/`, the
backend-acceptance scenario and its tests under `scripts/`, and the shared
paths that select every component (`.github/`, `contract/`). The selection
lives in `.github/scripts/ci_scope.py`; its unit tests and the
job-selection/gate tests run in the always-on `CI / Workflows` job.

**Hosted toolchain.** `ubuntu-24.04`, 40-minute job timeout, Temurin JDK 21
via `actions/setup-java`, and `gradle/actions/setup-gradle@v4` with a
read-only Gradle cache (CI / Backend owns the shared cache). Before any
emulator work the job asserts its hardware-acceleration prerequisite: it
fails with a specific diagnostic when `/dev/kvm` is missing or not usable,
or when `emulator -accel-check` fails — the driver's own accel-check
diagnostic is non-fatal locally, but on the hosted runner a software-only
boot would not finish inside the job's timeout.

**SDK and AVD prerequisites.** The job exports
`ANDROID_HOME=/usr/local/lib/android/sdk` (the SDK the runners ship) and runs
`./android/scripts/sdk.sh install` and `./android/scripts/sdk.sh avd`. Both
are idempotent and reuse what is installed; `install` adds the pinned
components the project needs (`platforms;android-36`, `build-tools;35.0.0`,
`emulator`, `system-images;android-36;google_apis;x86_64`) and, with
`CI=true`, answers the sdkmanager license prompts automatically. `avd`
creates the `PhraseMatch_API_36` AVD from the x86_64 Google APIs image in a
job-private `ANDROID_AVD_HOME` (`$RUNNER_TEMP/phrasematch-avd`), exported
before the call and persisted for every later Android step, so `sdk.sh`, the
test driver and the emulator all read the registration from one directory
instead of relying on each tool's `$HOME/.android/avd` default.

**Full-suite mode.** The job runs `bash android/scripts/test.sh all` —
assembleDebug, JVM unit tests, lintDebug and connectedDebugAndroidTest —
with `ANDROID_SERIAL` initially unset, so the driver starts and stops its
own emulator on the default port. The workflow adds no blanket emulator
kill: the driver's launch-token ownership check and EXIT trap stop only the
emulator that this run started, and a device owned by another run is left
alone. Test discovery has no per-method allowlist — every case in the
existing `BootstrapTest` and `BootstrapUiTest` classes runs, and cases added
later are picked up automatically. The one exception is the acceptance
case described above: with no `phraseMatchBackendUrl` argument it skips
itself, so the ordinary suite never needs a backend and never counts it as
executed.

**Real-backend scenario mode.** After the ordinary suite and its reporter,
the job owns a second emulator lifetime for the acceptance scenario. It
generates a launch token, writes that token and `ANDROID_SERIAL=emulator-5554`
to `GITHUB_ENV`, boots the device with `emulator.sh start <token>`, and runs
`./scripts/poc-smoke.sh scripts/android-backend-acceptance.py`: the harness
needs its own database and backend process, `ANDROID_SERIAL` is how the
scenario chooses its device, and AGP restricts the connected test and its
install tasks to that same variable. The scenario then owns only its adb
reverse mapping. A step guarded by `if: always()` stops exactly that launch:
an empty token means the start step never ran, and the step stops nothing in
that case rather than signalling a device this job did not start. The
scenario clears and rewrites the connected-report directory, which is why it
runs *after* `report-android-tests.py`; its own evidence line is reported by
`report-smoke.py`, and its captured log joins the failure artifact. The
scenario's fake-subprocess fixtures run earlier in the same job, in verbose
mode, from `scripts/tests`.

**Report locations and the results reporter.** The driver refreshes two
fresh XML report directories before each run:

* JVM unit tests: `android/app/build/test-results/testDebugUnitTest`
* instrumentation: `android/app/build/outputs/androidTest-results/connected`

Lint writes `android/app/build/reports/lint-results-debug.xml` and
`.html`. After the suite (even when it failed) the job runs
`python3 .github/scripts/report-android-tests.py`, which reads the two
result directories separately with `xml.etree.ElementTree`, prints the class,
method and outcome of every `<testcase>`, and fails on a missing, malformed,
empty, skipped-only or failed/errored report — execution is counted from
`<testcase>` elements, never from a suite header's `tests=` count. The
reporter's own fixtures
(`.github/scripts/test_report_android_tests.py`) run in the same job in
verbose mode, so their outcomes are named in the job log. On failure the job
uploads the available JVM, instrumentation and lint reports plus the
selected emulator's diagnostic log
(`$ANDROID_HOME/phrasematch-runner/emulator-5554.log`) as the
`android-failure-reports` artifact.

**Emulator coverage versus physical devices.** CI covers the headless
emulator only. The physical-device setup described above (a real device
trusted over adb, selected with `ANDROID_SERIAL=<serial>` — which this
project's runner rejects because automated tests must run on an
`emulator-*` serial) is a local practice, not something the hosted job
exercises; on-device behavior still needs a manual pass on real hardware.

## Google sign-in client id

`-PpmGoogleServerClientId=<oauth client id>` (for example
`-PpmGoogleServerClientId=1234567890-abc123.apps.googleusercontent.com`) is
the Google OAuth client the Settings account section's sign-in carries as its
audience; the backend's `PHRASEMATCH_GOOGLE_CLIENT_IDS` lists the same ids.
The value is baked into `BuildConfig.PM_GOOGLE_SERVER_CLIENT_ID` at build
time: changing it takes effect on the next build and app start, never at
runtime.

The property defaults to empty and no client id or secret is committed. With
it empty the account section keeps its sign-in button on screen, disabled,
with a "not configured" note.

## Contract fixtures

`app/build.gradle.kts` wires `contract/fixtures/` (the repository's shared
wire fixtures) directly into:

* JVM unit test **resources** — readable via the test classpath as
  `wire/…`, `seed/…`, `fake/…` (verified by `BootstrapTest`);
* instrumentation test **assets** — readable via the instrumentation context
  as `wire/…`, `seed/…`, `fake/…` (verified by `BootstrapUiTest`).

The fixtures directory itself is the source root, so its subpaths are
preserved verbatim (a future `mobile/` directory needs no wiring change). It
is never added to the application source sets, so fixtures do not ship in
the APK.

## Local properties and ignored files

`android/local.properties`, `android/.gradle/`, `android/**/build/`,
generated Kotlin/IDE metadata, `*.apk`/`*.aab`, keystores/JKS signing
material and in-repo SDK/AVD homes are gitignored. The wrapper JAR,
`gradlew`, `gradlew.bat` and the wrapper properties (with the distribution
SHA-256) **are** committed.

## Verified run on Maxim's Apple Silicon Mac (2026-12-13, the runner as merged)

Host: Darwin 27.2.0, Apple Silicon (`arm64`, emulator ABI `arm64-v8a`),
JDK 21.0.11 LTS (Temurin, resolved via `/usr/libexec/java_home -v 21`), no
Android Studio. SDK at `~/Library/Android/sdk`; emulator
37.3.10.0 (build 16970787) with Hypervisor.framework acceleration
(`emulator -accel-check` exits 0: `Hypervisor.Framework OS X Version 27.2`).

Every command below was executed on that machine; all listed runs exited 0.

| Step | Command | Result |
|---|---|---|
| SDK install (fresh) | `./android/scripts/sdk.sh install` | cmdline-tools 17093898 (`mac_arm64`, SHA-1 verified) installed to `cmdline-tools/latest`; platform-tools 37.0.3, platforms;android-36, build-tools;35.0.0, emulator 37.3.10, `system-images;android-36;google_apis;arm64-v8a` installed |
| SDK install repeat | same command again | reused command-line tools, licenses already accepted, **all five packages reported "already installed"** |
| AVD | `./android/scripts/sdk.sh avd` | `PhraseMatch_API_36` created in `~/.android/avd` |
| AVD repeat | same command again | "AVD PhraseMatch_API_36 already exists … preserving it" |
| JDK selection selftest | `./android/scripts/sdk.sh selftest` | passed: a JDK home **directory** candidate reports 21 (the Linux CI `JAVA_HOME` shape), wrong-version and unusable candidates report their major version or nothing without failing. The Linux `JAVA_HOME`-directory selection path was additionally exercised on this host by stubbing `uname -s` to `Linux` with `JAVA_HOME` set to the Temurin 21 home — "using JDK 21 at …" logged and provisioning continued |
| Build | `./android/scripts/test.sh build` | BUILD SUCCESSFUL in 5 s (warm cache); debug APK under `app/build/outputs/apk/debug` |
| Unit | `./android/scripts/test.sh unit` | BUILD SUCCESSFUL in 49 s; **3 JVM unit tests executed** (fresh XML check) |
| UI | `./android/scripts/test.sh ui` | headless emulator-5554 booted in 40 s; BUILD SUCCESSFUL in 1 m 4 s; **2 instrumentation tests executed** on `PhraseMatch_API_36(AVD) - 16`; runner-owned emulator stopped afterwards |
| All | `./android/scripts/test.sh all` | BUILD SUCCESSFUL in 52 s (warm build cache, boot 20 s): assembleDebug, 3 unit tests, lintDebug (HTML report), 2 instrumentation tests; emulator stopped afterwards |
| Cleanup | `adb devices` after the runs | empty — no leftover emulators or state (only the run log remains under `$ANDROID_HOME/phrasematch-runner/`) |

Actionable-failure checks (each exits nonzero): missing `ANDROID_HOME` on
every script entry point (rc 1), missing mode/subcommand argument (rc 2),
empty SDK directory (rc 1, names the missing component), `JAVA_HOME` that
is not JDK 21 (rc 1), `ANDROID_SERIAL=R58A123456` (physical-device serial)
in ui mode (rc 1, rejected before Gradle runs).

## Verified run on Maxim's Apple Silicon Mac (2026-12-20, review-repair round)

Same host, JDK 21.0.11 LTS (Temurin), emulator 37.3.10.0 (build 16970787) with
Hypervisor.framework acceleration. Everything below ran on that machine against
the real SDK, the real emulator and the committed Gradle wrapper.

| Step | Command | Result |
|---|---|---|
| SDK repeat | `./android/scripts/sdk.sh install` | reused `cmdline-tools/latest`; all five packages "already installed"; **"no packages to install; license state unchanged"** — no prompt, no license file written |
| AVD repeat | `./android/scripts/sdk.sh avd` | "AVD PhraseMatch_API_36 already exists at `~/.android/avd`; preserving it" |
| Unit | `./android/scripts/test.sh unit` | BUILD SUCCESSFUL in 6 s (warm cache); **JVM unit tests executed 3 test(s)** |
| Unit, release variant | `./android/gradlew --no-daemon :app:testReleaseUnitTest` | 3 executed cases, 0 failures — `applicationIdMatchesBuildType` expects the `.debug` suffix only in Debug |
| All | `./android/scripts/test.sh all` | launch token recorded before the spawn; `STARTED emulator-5554 (pid 17810, boot_completed=1 after 21 s, token 4492e7…)`; "this run started emulator-5554; it will be stopped after the tests"; "selected emulator emulator-5554 is API level 36"; BUILD SUCCESSFUL in 22 s — assembleDebug, 3 unit tests, lintDebug (`app/build/reports/lint-results-debug.html`), **2 instrumentation tests**; teardown "stopping runner-owned emulator emulator-5554 (pid 17810)" → "sending TERM to pid 17810" → "launch state removed after confirming pid 17810 exited" → "emulator-5554 is no longer listed by adb" |
| Runner state afterwards | `ls ~/Library/Android/sdk/phrasematch-runner` | `emulator-5554.log` only: no `.state`, no `.lockdir`; `adb devices` empty |

One failure path seen on this machine shaped the reporting: a wedged adb daemon
made the first listing probe fail outright. The runner retried it once inside
the same budget and then reported, after two seconds rather than after the
whole boot budget,

```text
adb devices failed (exit 1) with 416s of the 420s startup budget left; no boot
wait started for emulator-5554: … could not install *smartsocket* listener:
Address already in use … (a wedged adb server is cleared by
"…/platform-tools/adb" kill-server)
```

`adb kill-server` cleared the daemon and the run above then succeeded. An adb
client whose stdin is *closed* (instead of redirected from `/dev/null`) reads a
live adb daemon as absent and then cannot start one, which is why the probes
redirect stdin rather than closing it.

## Troubleshooting

* `sdk.sh: ANDROID_HOME is not set` — export it (see step 2 above).
* `incompatible JDK … Gradle must run on JDK 21` — install/select JDK 21.
* `missing SDK component …` — run `./android/scripts/sdk.sh install`.
* `AVD PhraseMatch_API_36 not found` — run `./android/scripts/sdk.sh avd`.
* Boot timeout (`timed out after Ns waiting for sys.boot_completed=1`) —
  check the emulator log printed as
  `$ANDROID_HOME/phrasematch-runner/emulator-<port>.log`; on machines without
  hardware acceleration (no Hypervisor.framework/KVM) the first boot is
  slow: the accel-check diagnostic in `emulator.sh start` says so. Raise
  `EMULATOR_BOOT_TIMEOUT` (seconds) if needed.
* `adb devices failed (exit N) … no boot wait started for <serial>: <adb's
  own message>` — adb answered with an error rather than hanging, and the
  report quotes it. A wedged adb daemon ("ADB server didn't ACK", "Address
  already in use", "cannot connect to daemon") is cleared with
  `"$ANDROID_HOME/platform-tools/adb" kill-server` and re-running.
* `adb devices ran past the Ns startup budget` — adb stalled and was killed
  at the deadline; no boot wait was started.
* `selected emulator emulator-<port> reports API level 35` — the booted
  image is not the pinned one: run `./android/scripts/sdk.sh avd`, or point
  `ANDROID_SERIAL` at a booted API 36 emulator.
* `the launch recorded for <serial> belongs to another invocation; leaving
  pid N running` — another run owns that emulator; it is deliberately left
  alone. A leftover runner-owned emulator from a killed run is stopped by
  `./android/scripts/emulator.sh stop` (no token: it authorizes itself for
  the recorded launch).
* `could not confirm termination of pid N; …state is kept` — the recorded
  process could not be verified as gone: hand-stop it and remove that state
  file.
