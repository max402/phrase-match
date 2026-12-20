#!/usr/bin/env bash
# PhraseMatch Android SDK bootstrap (headless; no Android Studio).
#
#   sdk.sh install  - ensure command-line tools, licenses and SDK packages
#   sdk.sh avd      - create the PhraseMatch_API_36 avd
#   sdk.sh selftest - offline regression check for the JDK selection helper
#
# Requires ANDROID_HOME. Selects JDK 21 explicitly (on macOS through
# /usr/libexec/java_home -v 21, which is exported as JAVA_HOME). Repeatable:
# an existing, complete command-line tools installation - versioned, unversioned
# or already normalized - is reused instead of downloaded.
#
# License acceptance is a visible confirmation locally, and package installation
# keeps the user's own terminal for any package-specific prompt. Only CI=true
# answers automatically, and only for the package install; the sdkmanager
# tooling writes the license records under $ANDROID_HOME/licenses itself.
set -euo pipefail

# Pinned command-line tools build and its published SHA-1 checksums
# (source: https://dl.google.com/android/repository/repository2-3.xml,
# remotePackage path="cmdline-tools;latest").
CMDLINE_BUILD="17093898"
CMDLINE_SHA1_LINUX="004febf4fc1c08a429c3a8bb9811ce5b48c69652"
CMDLINE_SHA1_MAC_ARM64="5b48dd166df0f8c1fd468a2420f1b763df069a9c"
CMDLINE_SHA1_MAC_X86_64="cb496b3939f2e07eb999cf766d5201641c485d2f"

SDK_PACKAGE_LIST=(
    "platform-tools"
    "platforms;android-36"
    "build-tools;35.0.0"
    "emulator"
)

AVD_NAME="PhraseMatch_API_36"

log() { printf 'sdk.sh: %s\n' "$*"; }
die() { printf 'sdk.sh: error: %s\n' "$*" >&2; exit 1; }
usage() { printf 'usage: sdk.sh install | avd | selftest\n' >&2; exit 2; }

ACTION="${1:-}"

require_android_home() {
    if [ -z "${ANDROID_HOME:-}" ]; then
        die "ANDROID_HOME is not set. Set it to your Android SDK directory, e.g. export ANDROID_HOME=\"\$HOME/Library/Android/sdk\" (macOS) or export ANDROID_HOME=\"\$HOME/Android/Sdk\" (Linux), then re-run."
    fi
    case "$ANDROID_HOME" in
        "~"*) die "ANDROID_HOME='$ANDROID_HOME' contains an unexpanded tilde; use an absolute path." ;;
    esac
    mkdir -p "$ANDROID_HOME" || die "cannot create ANDROID_HOME=$ANDROID_HOME"
    [ -d "$ANDROID_HOME" ] || die "ANDROID_HOME=$ANDROID_HOME is not a directory"
    [ -w "$ANDROID_HOME" ] || die "ANDROID_HOME=$ANDROID_HOME is not writable"
}

# Major version reported by a java binary or a JDK home (empty when unusable).
# Directories are searchable, so -x succeeds on a JDK home directory on every
# POSIX host; a directory argument therefore resolves to its bin/java
# executable and only a regular executable file is ever run.
java_major() {
    local binary="$1"
    [ -n "$binary" ] || return 0
    if [ -d "$binary" ]; then
        binary="$binary/bin/java"
    fi
    if [ ! -f "$binary" ] || [ ! -x "$binary" ]; then
        return 0
    fi
    "$binary" -version 2>&1 | sed -ne 's/.*version "\([0-9][0-9]*\).*/\1/p' | head -n 1 || true
}

select_jdk21() {
    local candidate="" major="" path_java="" path_major=""
    if [ "$(uname -s)" = "Darwin" ]; then
        candidate="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
        [ -n "$candidate" ] || die "JDK 21 not found (java_home -v 21 returned nothing). Install JDK 21 (e.g. brew install --cask temurin@21); the default JDK on this machine may be newer."
    else
        candidate="${JAVA_HOME:-}"
        major="$(java_major "$candidate")"
        if [ "$major" != "21" ] && command -v java >/dev/null 2>&1; then
            # No usable JAVA_HOME: fall back to a JDK 21 on PATH.
            path_java="$(command -v java)"
            path_major="$(java_major "$path_java")"
            if [ "$path_major" = "21" ]; then
                candidate="$(cd "$(dirname "$path_java")/.." && pwd)"
                major="$path_major"
            fi
        fi
        [ -n "$candidate" ] || die "JDK 21 not found. Set JAVA_HOME to a JDK 21 (detected major version: ${major:-none}); on CI use actions/setup-java with java-version: 21."
    fi
    # Export the selected home before checking it: on macOS JAVA_HOME is usually
    # unset or points at the newer machine default.
    export JAVA_HOME="$candidate"
    major="$(java_major "$JAVA_HOME/bin/java")"
    [ "$major" = "21" ] || die "JAVA_HOME=$JAVA_HOME reports Java major version '${major:-unknown}', but JDK 21 is required."
    export PATH="$JAVA_HOME/bin:$PATH"
    log "using JDK 21 at $JAVA_HOME"
}

# Regression check for the JDK selection helper. A valid JDK 21 JAVA_HOME
# directory is what actions/setup-java supplies on Linux CI, so java_major must
# accept the directory itself (not treat it as an executable) and must return
# an empty result, never a nonzero exit, for unusable candidates. Runs offline
# with stub java executables, so it exercises the same code on any host OS.
selftest_java_major() {
    local tmp major
    tmp="$(mktemp -d "${TMPDIR:-/tmp}/phrasematch-sdk-selftest.XXXXXX")" || die "cannot create a temp directory"
    # shellcheck disable=SC2064
    trap "rm -rf '$tmp'" EXIT

    mkdir -p "$tmp/jdk21/bin" "$tmp/jdk17/bin" "$tmp/notajdk"
    cat > "$tmp/jdk21/bin/java" <<'EOF'
#!/bin/sh
echo 'openjdk version "21.0.5"' >&2
EOF
    cat > "$tmp/jdk17/bin/java" <<'EOF'
#!/bin/sh
echo 'openjdk version "17.0.12"' >&2
EOF
    chmod +x "$tmp/jdk21/bin/java" "$tmp/jdk17/bin/java"
    : > "$tmp/notajdk/README"
    chmod 644 "$tmp/notajdk/README"

    # A directory must resolve to bin/java and report its major version.
    major="$(java_major "$tmp/jdk21")" || die "selftest: JDK home directory candidate failed instead of reporting a version"
    [ "$major" = "21" ] || die "selftest: JDK home directory candidate reported '${major:-none}', expected 21"
    # The same home addressed through its bin/java path keeps working.
    major="$(java_major "$tmp/jdk21/bin/java")" || die "selftest: bin/java candidate failed"
    [ "$major" = "21" ] || die "selftest: bin/java candidate reported '${major:-none}', expected 21"
    # A wrong-version home reports its own major instead of failing.
    major="$(java_major "$tmp/jdk17")" || die "selftest: wrong-version JDK home candidate failed"
    [ "$major" = "17" ] || die "selftest: wrong-version JDK home candidate reported '${major:-none}', expected 17"
    # Unusable candidates yield an empty result and status 0 under errexit.
    major="$(java_major "")" || die "selftest: empty candidate failed instead of reporting nothing"
    [ -z "$major" ] || die "selftest: empty candidate reported '$major'"
    major="$(java_major "$tmp/notajdk")" || die "selftest: directory without bin/java failed instead of reporting nothing"
    [ -z "$major" ] || die "selftest: directory without bin/java reported '$major'"
    major="$(java_major "$tmp/notajdk/README")" || die "selftest: non-executable file candidate failed instead of reporting nothing"
    [ -z "$major" ] || die "selftest: non-executable file candidate reported '$major'"

    trap - EXIT
    rm -rf "$tmp"
    log "selftest: java_major passed (directory, bin/java, wrong-version, empty, missing and non-executable candidates)"
}

detect_abi() {
    ABI=""
    case "$(uname -s)" in
        Darwin)
            if [ "$(uname -m)" = "arm64" ] || [ "$(sysctl -n hw.optional.arm64 2>/dev/null || echo 0)" = "1" ]; then
                ABI="arm64-v8a"
            else
                ABI="x86_64"
            fi
            ;;
        Linux)
            case "$(uname -m)" in
                x86_64) ABI="x86_64" ;;
                aarch64|arm64) ABI="arm64-v8a" ;;
                *) die "unsupported Linux architecture $(uname -m); expected x86_64 (or aarch64)" ;;
            esac
            ;;
        *) die "unsupported operating system $(uname -s); expected Darwin or Linux" ;;
    esac
    log "selected emulator ABI: $ABI"
}

cmdline_archive_name() {
    # $1: host key (linux | mac_arm64 | mac_x86_64)
    printf 'commandlinetools-%s-%s_latest.zip' "$1" "$CMDLINE_BUILD"
}

cmdline_expected_sha1() {
    case "$1" in
        linux) printf '%s' "$CMDLINE_SHA1_LINUX" ;;
        mac_arm64) printf '%s' "$CMDLINE_SHA1_MAC_ARM64" ;;
        mac_x86_64) printf '%s' "$CMDLINE_SHA1_MAC_X86_64" ;;
        *) die "unsupported host key $1" ;;
    esac
}

host_key() {
    case "$(uname -s)" in
        Darwin)
            if [ "$(uname -m)" = "arm64" ] || [ "$(sysctl -n hw.optional.arm64 2>/dev/null || echo 0)" = "1" ]; then
                printf 'mac_arm64'
            else
                printf 'mac_x86_64'
            fi
            ;;
        Linux) printf 'linux' ;;
        *) die "unsupported operating system $(uname -s)" ;;
    esac
}

sha1_of() {
    if command -v shasum >/dev/null 2>&1; then
        shasum -a 1 "$1" | cut -d ' ' -f 1
    else
        sha1sum "$1" | cut -d ' ' -f 1
    fi
}

CMDLINE_HOME=""
SDKMANAGER=""
AVDMANAGER=""

# Complete means both tools the build and the AVD setup need are executable;
# sdkmanager alone is not enough (avdmanager comes with the same release).
cmdline_tools_are_complete() {
    local dir="$1"
    [ -x "$dir/bin/sdkmanager" ] && [ -x "$dir/bin/avdmanager" ]
}

# Downloads the pinned archive and installs it as $ANDROID_HOME/cmdline-tools/latest.
download_cmdline_tools() {
    local parent="$ANDROID_HOME/cmdline-tools"
    local latest="$parent/latest"
    local key archive sha url tmp actual
    key="$(host_key)"
    archive="$(cmdline_archive_name "$key")"
    sha="$(cmdline_expected_sha1 "$key")"
    url="https://dl.google.com/android/repository/$archive"
    tmp="$(mktemp -d "${TMPDIR:-/tmp}/phrasematch-cmdline-tools.XXXXXX")"
    # shellcheck disable=SC2064
    trap "rm -rf '$tmp'" EXIT

    log "downloading $url"
    curl -fL --retry 3 --retry-delay 2 -o "$tmp/cmdline-tools.zip" "$url" || die "download failed: $url"

    actual="$(sha1_of "$tmp/cmdline-tools.zip")"
    [ "$actual" = "$sha" ] || die "checksum mismatch for $archive: published SHA-1 $sha, downloaded $actual"
    log "checksum verified for $archive"

    unzip -q "$tmp/cmdline-tools.zip" -d "$tmp/extracted" || die "cannot extract $archive"
    [ -d "$tmp/extracted/cmdline-tools" ] || die "unexpected archive layout in $archive"

    mkdir -p "$parent"
    if [ -e "$latest" ]; then
        log "replacing incomplete cmdline-tools installation at $latest"
        rm -rf "$latest"
    fi
    mv "$tmp/extracted/cmdline-tools" "$latest" || die "cannot install to $latest"
    chmod +x "$latest/bin/"* 2>/dev/null || true
    cmdline_tools_are_complete "$latest" || die "command-line tools at $latest lack an executable sdkmanager or avdmanager"
    log "installed command-line tools build $CMDLINE_BUILD into $latest"

    trap - EXIT
    rm -rf "$tmp"
    CMDLINE_HOME="$latest"
}

# The unversioned layout puts bin/, lib/ and source.properties directly in
# cmdline-tools/. Stage only that distribution - never a sibling version
# directory, and never the parent directory (which contains latest/) - so a
# failed move can restore the tree exactly as it was.
relocate_unversioned_cmdline_tools() {
    local parent="$ANDROID_HOME/cmdline-tools"
    local latest="$parent/latest"
    local stage entry moved entry_path
    local -a moved=()

    log "relocating the validated unversioned cmdline-tools to $latest"
    stage="$(mktemp -d "$ANDROID_HOME/.cmdline-tools-relocate.XXXXXX")" ||
        die "cannot create a staging directory inside $ANDROID_HOME"
    mkdir "$stage/distribution" || die "cannot create $stage/distribution"

    for entry_path in "$parent"/*; do
        [ -e "$entry_path" ] || continue
        entry="${entry_path##*/}"
        [ "$entry" = latest ] && continue
        # A sibling version directory (cmdline-tools/<version>/bin/sdkmanager)
        # belongs to another release and stays where it is.
        if [ -e "$entry_path/bin/sdkmanager" ]; then
            log "leaving sibling directory $parent/$entry in place"
            continue
        fi
        if ! mv "$entry_path" "$stage/distribution/$entry"; then
            log "could not move $entry_path; restoring the entries already staged"
            relocate_failed "$parent" "$latest" "$stage" ${moved[@]+"${moved[@]}"}
            die "cannot relocate the unversioned cmdline-tools to $latest"
        fi
        moved+=("$entry")
    done

    if [ -e "$latest" ] || [ -L "$latest" ]; then
        if ! mv "$latest" "$stage/previous-latest"; then
            log "could not move the existing $latest; restoring the staged entries"
            relocate_failed "$parent" "$latest" "$stage" ${moved[@]+"${moved[@]}"}
            die "cannot relocate the unversioned cmdline-tools to $latest"
        fi
    fi

    if mv "$stage/distribution" "$latest"; then
        rm -rf "$stage"
        log "relocated the unversioned cmdline-tools to $latest"
        CMDLINE_HOME="$latest"
        return 0
    fi

    log "could not publish $latest; restoring the staged entries"
    relocate_failed "$parent" "$latest" "$stage" ${moved[@]+"${moved[@]}"}
    die "cannot relocate the unversioned cmdline-tools to $latest"
}

# Puts back everything relocate_unversioned_cmdline_tools staged, plus a
# previous latest if it had been moved aside. Sibling version directories were
# never touched.
relocate_failed() {
    local parent="$1" latest="$2" stage="$3" entry
    shift 3
    for entry in "$@"; do
        mv "$stage/distribution/$entry" "$parent/$entry" ||
            log "could not restore $parent/$entry; it is still in $stage/distribution"
    done
    if [ -e "$stage/previous-latest" ] || [ -L "$stage/previous-latest" ]; then
        mv "$stage/previous-latest" "$latest" ||
            log "could not restore $latest; it is still in $stage/previous-latest"
    fi
    rmdir "$stage/distribution" "$stage" 2>/dev/null || true
}

ensure_cmdline_tools() {
    local parent="$ANDROID_HOME/cmdline-tools"
    local latest="$parent/latest"
    local dir

    # Normalized layout first, then the standard versioned releases (newest
    # complete release is usable as is, so no download is needed), then the
    # unversioned layout, and finally the pinned download.
    if cmdline_tools_are_complete "$latest"; then
        log "reusing existing command-line tools at $latest"
        CMDLINE_HOME="$latest"
    else
        while IFS= read -r dir; do
            dir="${dir%/}"
            cmdline_tools_are_complete "$dir" || continue
            log "reusing existing versioned command-line tools at $dir"
            CMDLINE_HOME="$dir"
            break
        done < <(find "$parent" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -Vr)
        if [ -z "$CMDLINE_HOME" ] && cmdline_tools_are_complete "$parent"; then
            relocate_unversioned_cmdline_tools
        fi
        if [ -z "$CMDLINE_HOME" ]; then
            download_cmdline_tools
        fi
    fi

    SDKMANAGER="$CMDLINE_HOME/bin/sdkmanager"
    AVDMANAGER="$CMDLINE_HOME/bin/avdmanager"
    [ -x "$SDKMANAGER" ] || die "sdkmanager missing from $CMDLINE_HOME; run ./android/scripts/sdk.sh install"
    [ -x "$AVDMANAGER" ] || die "avdmanager missing from $CMDLINE_HOME; run ./android/scripts/sdk.sh install"
    log "command-line tools: $CMDLINE_HOME"
}

# sdkmanager --list_installed reports local packages as slash-separated
# directory paths ("platforms/android-36"); install coordinates use
# semicolons ("platforms;android-36"). Normalise so the comparison works.
installed_components() {
    "$SDKMANAGER" --list_installed 2>/dev/null |
        tr -d '\r' | awk 'NR>1 && NF {gsub("/", ";", $1); print $1}'
}

PENDING_PACKAGES=()

plan_packages() {
    local packages=("${SDK_PACKAGE_LIST[@]}" "system-images;android-36;google_apis;$ABI")
    local installed pkg
    installed="$(installed_components)"
    PENDING_PACKAGES=()
    for pkg in "${packages[@]}"; do
        if printf '%s\n' "$installed" | grep -Fxq "$pkg"; then
            log "already installed: $pkg"
        else
            PENDING_PACKAGES+=("$pkg")
        fi
    done
}

# Locally the confirmation is visible and nothing is auto-answered afterwards,
# so a package-specific sdkmanager prompt stays on the user's terminal. In CI
# there is no terminal to answer, so the automatic answers are given to the
# package install itself and sdkmanager writes the license records. Nothing is
# asked when everything is already installed, which keeps repeat runs quiet.
confirm_licenses() {
    [ "${#PENDING_PACKAGES[@]}" -gt 0 ] || {
        log "no packages to install; license state unchanged"
        return 0
    }
    if [ "${CI:-false}" = "true" ]; then
        log "CI mode: package installation answers license prompts automatically"
        return 0
    fi
    log "local provisioning requires explicit license acceptance"
    printf 'Accept the Android SDK Terms of Service (https://developer.android.com/studio/terms) in order to install: %s [y/N] ' "${PENDING_PACKAGES[*]}"
    local reply=""
    read -r reply || reply=""
    printf '\n' # the prompt has no newline of its own; close it before logging
    case "$reply" in
        [yY] | [yY]es | YES | Yes) ;;
        *) die "license acceptance declined; re-run with CI=true for explicit noninteractive acceptance" ;;
    esac
}

install_packages() {
    if [ "${#PENDING_PACKAGES[@]}" -eq 0 ]; then
        log "all required SDK packages are already installed"
    else
        log "installing: ${PENDING_PACKAGES[*]}"
        if [ "${CI:-false}" = "true" ]; then
            # Only CI auto-answers. `yes` also keeps a prompt that appears late
            # (for example the system-image license) from blocking on a closed
            # stdin; because `yes` dies of SIGPIPE after the final answer, only
            # sdkmanager's own status must count.
            set +o pipefail
            yes | "$SDKMANAGER" "${PENDING_PACKAGES[@]}"
            local rc=$?
            set -o pipefail
            [ "$rc" -eq 0 ] || die "sdkmanager install failed (exit $rc)"
        else
            # Inherited stdin: local prompts stay interactive.
            "$SDKMANAGER" "${PENDING_PACKAGES[@]}" ||
                die "sdkmanager install failed (a prompt was refused or reached end of input; run this in a terminal or set CI=true)"
        fi
    fi

    # Fail fast on any component the build and test scripts rely on.
    local checks=(
        "$ANDROID_HOME/platform-tools/adb|platform-tools (adb) missing - rerun sdk.sh install"
        "$ANDROID_HOME/platforms/android-36/android.jar|platforms;android-36 missing - rerun sdk.sh install"
        "$ANDROID_HOME/build-tools/35.0.0/aapt2|build-tools;35.0.0 missing - rerun sdk.sh install"
        "$ANDROID_HOME/emulator/emulator|emulator missing - rerun sdk.sh install"
        "$ANDROID_HOME/system-images/android-36/google_apis/$ABI|system image for $ABI missing - rerun sdk.sh install"
    )
    local entry path message
    for entry in "${checks[@]}"; do
        path="${entry%%|*}"
        message="${entry##*|}"
        [ -e "$path" ] || die "$message"
    done
    log "required SDK components present"
}

create_avd() {
    local avd_home="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
    if [ -f "$avd_home/$AVD_NAME.ini" ]; then
        log "AVD $AVD_NAME already exists at $avd_home; preserving it"
        return 0
    fi
    if [ ! -d "$ANDROID_HOME/system-images/android-36/google_apis/$ABI" ]; then
        die "system image system-images;android-36;google_apis;$ABI is not installed; run ./android/scripts/sdk.sh install first"
    fi
    local package="system-images;android-36;google_apis;$ABI"
    log "creating AVD $AVD_NAME from $package"
    mkdir -p "$avd_home"
    # "no" declines the optional custom hardware profile prompt.
    if ! echo no | "$AVDMANAGER" create avd --name "$AVD_NAME" --package "$package" --device generic; then
        log "generic device id rejected; retrying with the default device definition"
        echo no | "$AVDMANAGER" create avd --name "$AVD_NAME" --package "$package" ||
            die "avdmanager could not create AVD $AVD_NAME"
    fi
    [ -f "$avd_home/$AVD_NAME.ini" ] || die "avdmanager reported success but $avd_home/$AVD_NAME.ini is missing"
    log "AVD $AVD_NAME created"
}

main() {
    case "$ACTION" in
        install)
            require_android_home
            select_jdk21
            detect_abi
            ensure_cmdline_tools
            plan_packages
            confirm_licenses
            install_packages
            log "SDK install complete. Next: ./android/scripts/sdk.sh avd"
            ;;
        avd)
            require_android_home
            select_jdk21
            detect_abi
            ensure_cmdline_tools
            create_avd
            log "AVD setup complete. Next: ./android/scripts/emulator.sh start"
            ;;
        selftest)
            selftest_java_major
            ;;
        *) usage ;;
    esac
}

main
