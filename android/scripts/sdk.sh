#!/usr/bin/env bash
# PhraseMatch Android SDK bootstrap (headless; no Android Studio).
#
#   sdk.sh install  - ensure command-line tools, licenses and SDK packages
#   sdk.sh avd      - create the PhraseMatch_API_36 avd
#
# Requires ANDROID_HOME. Selects JDK 21 explicitly. Repeatable: an existing,
# compatible installation is preserved and reused.
#
# License acceptance is interactive locally and noninteractive when CI=true.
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
usage() { printf 'usage: sdk.sh install | avd\n' >&2; exit 2; }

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

select_jdk21() {
    local candidate="" major=""
    if [ "$(uname -s)" = "Darwin" ]; then
        candidate="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
        [ -n "$candidate" ] || die "JDK 21 not found (java_home -v 21 returned nothing). Install JDK 21 (e.g. brew install --cask temurin@21); the default JDK on this machine may be newer."
    else
        candidate="${JAVA_HOME:-}"
        if [ -n "$candidate" ]; then
            major="$("$candidate/bin/java" -version 2>&1 | sed -ne 's/.*version "\([0-9][0-9]*\).*/\1/p' | head -n 1)"
            if [ "$major" = "21" ]; then
                export JAVA_HOME="$candidate"
                return 0
            fi
        fi
        # No usable JAVA_HOME: probe the PATH java.
        if command -v java >/dev/null 2>&1; then
            major="$(java -version 2>&1 | sed -ne 's/.*version "\([0-9][0-9]*\).*/\1/p' | head -n 1)"
            if [ "$major" = "21" ]; then
                candidate="$(cd "$(dirname "$(command -v java)")/.." && pwd)"
            fi
        fi
        [ -n "$candidate" ] || die "JDK 21 not found. Set JAVA_HOME to a JDK 21 (detected major version: ${major:-none}); on CI use actions/setup-java with java-version: 21."
        export JAVA_HOME="$candidate"
    fi
    major="$("$JAVA_HOME/bin/java" -version 2>&1 | sed -ne 's/.*version "\([0-9][0-9]*\).*/\1/p' | head -n 1)"
    [ "$major" = "21" ] || die "JAVA_HOME=$JAVA_HOME reports Java major version '${major:-unknown}', but JDK 21 is required."
    export PATH="$JAVA_HOME/bin:$PATH"
    log "using JDK 21 at $JAVA_HOME"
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

ensure_cmdline_tools() {
    local latest="$ANDROID_HOME/cmdline-tools/latest"
    if [ -x "$latest/bin/sdkmanager" ]; then
        log "reusing existing command-line tools at $latest"
        return 0
    fi
    if [ -x "$ANDROID_HOME/cmdline-tools/bin/sdkmanager" ]; then
        log "relocating existing unversioned cmdline-tools to cmdline-tools/latest"
        mkdir -p "$(dirname "$latest")"
        mv "$ANDROID_HOME/cmdline-tools" "$latest" || die "cannot move cmdline-tools to $latest"
        return 0
    fi

    local key archive sha url tmp
    key="$(host_key)"
    archive="$(cmdline_archive_name "$key")"
    sha="$(cmdline_expected_sha1 "$key")"
    url="https://dl.google.com/android/repository/$archive"
    tmp="$(mktemp -d)"
    # shellcheck disable=SC2064
    trap "rm -rf '$tmp'" EXIT

    log "downloading $url"
    curl -fL --retry 3 --retry-delay 2 -o "$tmp/cmdline-tools.zip" "$url" || die "download failed: $url"

    local actual
    actual="$(sha1_of "$tmp/cmdline-tools.zip")"
    [ "$actual" = "$sha" ] || die "checksum mismatch for $archive: published SHA-1 $sha, downloaded $actual"
    log "checksum verified for $archive"

    unzip -q "$tmp/cmdline-tools.zip" -d "$tmp/extracted" || die "cannot extract $archive"
    [ -d "$tmp/extracted/cmdline-tools" ] || die "unexpected archive layout in $archive"

    mkdir -p "$ANDROID_HOME/cmdline-tools"
    if [ -e "$latest" ]; then
        log "replacing incomplete cmdline-tools installation at $latest"
        rm -rf "$latest"
    fi
    mv "$tmp/extracted/cmdline-tools" "$latest" || die "cannot install to $latest"
    chmod +x "$latest/bin/"* 2>/dev/null || true
    log "installed command-line tools build $CMDLINE_BUILD into $latest"

    trap - EXIT
    rm -rf "$tmp"
}

accept_licenses() {
    # Recent command-line tools deprecate `sdkmanager --licenses` ("no longer
    # needed"), so acceptance is recorded here: the canonical license hashes
    # are written under $ANDROID_HOME/licenses, which older toolchains honor
    # and newer ones ignore. Locally this requires an explicit yes; in CI
    # (CI=true) it is noninteractive.
    local licenses_dir="$ANDROID_HOME/licenses"
    if [ -f "$licenses_dir/android-sdk-license" ]; then
        log "SDK licenses already accepted"
        return 0
    fi
    if [ "${CI:-false}" = "true" ]; then
        log "CI mode: accepting SDK licenses noninteractively"
    else
        log "local provisioning requires explicit license acceptance"
        printf 'Accept the Terms of Service and License Agreement for the Android SDK (https://developer.android.com/studio/terms)? [y/N] '
        local reply=""
        read -r reply || reply=""
        case "$reply" in
            [yY]|[yY]es|YES|Yes) ;;
            *) die "license acceptance declined; set CI=true for explicit noninteractive acceptance" ;;
        esac
    fi
    mkdir -p "$licenses_dir"
    cat >"$licenses_dir/android-sdk-license" <<'LICENSE'

24333f8a63b6825ea9c5514f83c2829b004d1fee
d56f5187479451eabf01fb78af6dfcb131a6481e
LICENSE
    [ -f "$licenses_dir/android-sdk-license" ] || die "license file was not written"
    log "SDK licenses accepted"

    # Best effort for toolchains that still process licenses themselves.
    if ! yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses >/dev/null 2>&1; then
        log "sdkmanager --licenses not required on this toolchain; license file recorded instead"
    fi
}

# sdkmanager --list_installed reports local packages as slash-separated
# directory paths ("platforms/android-36"); install coordinates use
# semicolons ("platforms;android-36"). Normalise so the comparison works.
installed_components() {
    "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --list_installed 2>/dev/null |
        tr -d '\r' | awk 'NR>1 && NF {gsub("/", ";", $1); print $1}'
}

install_packages() {
    local sdkmanager="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
    local packages=("${SDK_PACKAGE_LIST[@]}" "system-images;android-36;google_apis;$ABI")

    local installed missing=()
    installed="$(installed_components)"
    local pkg
    for pkg in "${packages[@]}"; do
        if printf '%s\n' "$installed" | grep -Fxq "$pkg"; then
            log "already installed: $pkg"
        else
            missing+=("$pkg")
        fi
    done

    if [ "${#missing[@]}" -gt 0 ]; then
        log "installing: ${missing[*]}"
        "${sdkmanager}" "${missing[@]}" || die "sdkmanager install failed"
    else
        log "all required SDK packages are already installed"
    fi

    # Fail fast on any component the build and test scripts rely on.
    local checks=(
        "$ANDROID_HOME/platform-tools/adb|platform-tools (adb) missing - rerun sdk.sh install"
        "$ANDROID_HOME/platforms/android-36/android.jar|platforms;android-36 missing - rerun sdk.sh install"
        "$ANDROID_HOME/build-tools/35.0.0/aapt2|build-tools;35.0.0 missing - rerun sdk.sh install"
        "$ANDROID_HOME/emulator/emulator|emulator missing - rerun sdk.sh install"
        "$ANDROID_HOME/system-images/android-36/google_apis/$ABI|system image for $ABI missing - rerun sdk.sh install"
    )
    local entry
    for entry in "${checks[@]}"; do
        local path="${entry%%|*}"
        local message="${entry##*|}"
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
    local avdmanager="$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager"
    [ -x "$avdmanager" ] || die "avdmanager not found; run ./android/scripts/sdk.sh install first"
    local package="system-images;android-36;google_apis;$ABI"
    log "creating AVD $AVD_NAME from $package"
    mkdir -p "$avd_home"
    # "no" declines the optional custom hardware profile prompt.
    if ! echo no | "$avdmanager" create avd --name "$AVD_NAME" --package "$package" --device generic; then
        log "generic device id rejected; retrying with the default device definition"
        echo no | "$avdmanager" create avd --name "$AVD_NAME" --package "$package" ||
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
            accept_licenses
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
        *) usage ;;
    esac
}

main
