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
   `…;x86_64` (Linux x64). Re-running preserves an existing compatible
   installation: an already present command-line tools directory (including
   one relocated from the unversioned layout) is reused, and installed
   packages are skipped.
   * Licenses are **interactive locally**: the script asks for explicit
     acceptance and refuses to continue otherwise. In **CI** (`CI=true`) the
     same acceptance happens noninteractively.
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
pieces produce actionable nonzero exits. Task failures propagate. After
each test mode the runner deletes the previous XML report directory before
the run and afterwards requires at least one executed test in the fresh
Gradle XML reports, so an emulator boot timeout or a silent zero-test run
exits nonzero. Runner-owned emulators are stopped on success **and** on
failure (EXIT trap).

### Emulator control

```sh
./android/scripts/emulator.sh start   # headless boot + bounded sys.boot_completed wait
./android/scripts/emulator.sh stop    # stops only the emulator the runner started
```

`start` uses `-no-window -no-audio -no-boot-anim -no-snapshot -gpu software`
on port 5554 (`EMULATOR_PORT` to override) and reports
`emulator -accel-check` results as hardware-acceleration diagnostics. It
tracks the child PID under `$ANDROID_HOME/phrasematch-runner/`. A
pre-existing emulator (or any device already booted on that port) is adopted
for testing but never stopped; `stop` never touches it. Physical devices are
never selected: `ANDROID_SERIAL` pointing at a non-`emulator-*` serial is
rejected.

### Selecting an emulator explicitly

`ANDROID_SERIAL=emulator-5554 ./android/scripts/test.sh ui` runs
instrumentation against a supplied emulator (it must already be booted). The
variable is exported to Gradle; AGP 8.11.1's connected-test and install
tasks restrict themselves to `ANDROID_SERIAL`, so instrumentation stays on
the selected emulator even when other adb devices are connected. A
non-`emulator-*` serial is rejected before Gradle runs.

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

## Verified run on Maxim's Apple Silicon Mac (2026-12-13)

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

## Troubleshooting

* `sdk.sh: ANDROID_HOME is not set` — export it (see step 2 above).
* `incompatible JDK … Gradle must run on JDK 21` — install/select JDK 21.
* `missing SDK component …` — run `./android/scripts/sdk.sh install`.
* `AVD PhraseMatch_API_36 not found` — run `./android/scripts/sdk.sh avd`.
* Boot timeout — check the emulator log printed as
  `$ANDROID_HOME/phrasematch-runner/emulator-<port>.log`; on machines without
  hardware acceleration (no Hypervisor.framework/KVM) the first boot is
  slow: the accel-check diagnostic in `emulator.sh start` says so. Raise
  `EMULATOR_BOOT_TIMEOUT` (seconds) if needed.
* A leftover runner-owned emulator from a killed run is stopped by
  `./android/scripts/emulator.sh stop`.
