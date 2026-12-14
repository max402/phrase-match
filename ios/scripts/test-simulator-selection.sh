#!/usr/bin/env bash
# Headless regression for the simulator selection in ios/scripts/test.sh.
#
# Runs the real test.sh against a copy of itself placed in a scratch tree, with
# xcrun and xcodebuild stubbed on PATH: fixture simctl JSON drives the parser
# (pretty, compact and key-reordered serializations of the same devices, patch
# and two-digit minor versions, unavailable devices, iPads and non-iOS runtimes)
# and the xcodebuild stub records every argument, so a rejected override can be
# proven never to have reached xcodebuild and each mode's fresh result bundle can
# be checked. Needs no simulator and no Xcode: only bash and python3.
#
# Usage: ./ios/scripts/test-simulator-selection.sh   (prints ok/FAIL lines)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TEST_SH="$SCRIPT_DIR/test.sh"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/bin" "$WORK/ios/scripts" "$WORK/fixtures"
cp "$TEST_SH" "$WORK/ios/scripts/test.sh"

failures=0
pass() { printf 'ok - %s\n' "$1"; }
fail() {
    printf 'FAIL - %s\n' "$1" >&2
    printf '       stdout:\n' >&2
    sed 's/^/       /' "$WORK/out" >&2
    printf '       stderr:\n' >&2
    sed 's/^/       /' "$WORK/err" >&2
    failures=$((failures + 1))
}

# The xcodebuild stub records one "xcodebuild" line per invocation followed by
# one line per argument, so checks can match a single argument exactly.
cat > "$WORK/bin/xcodebuild" <<EOF
#!/usr/bin/env bash
printf 'xcodebuild\n' >> '$WORK/xcodebuild.args'
printf '%s\n' "\$@" >> '$WORK/xcodebuild.args'
exit 0
EOF

# The xcrun stub answers the two calls test.sh makes: --find for the full-Xcode
# check and simctl for the device list, served from the fixture named by
# SIMCTL_FIXTURE.
cat > "$WORK/bin/xcrun" <<EOF
#!/usr/bin/env bash
case "\$1" in
    --find) printf '%s\n' '$WORK/bin/xcodebuild' ;;
    simctl) cat "\$SIMCTL_FIXTURE" ;;
    *) printf 'stub xcrun: unsupported call: %s\n' "\$*" >&2; exit 1 ;;
esac
EOF
chmod +x "$WORK/bin/xcodebuild" "$WORK/bin/xcrun"
export PATH="$WORK/bin:$PATH"

# Fixture devices, serialized four ways: pretty, compact, keys sorted so each
# device carries "udid" last, and compact plus reordered combined. All four must
# select the same device. UDIDs are chosen so every plausible parser bug selects
# something else: ignoring the patch component would pick UDID-4A (26.10 ties
# 26.10.1 and UDID-4A sorts first), reading version parts as strings would pick
# UDID-3A ("2" beats "10"), and trusting only the newest key order could hide the
# winner. Only UDID-5A (iPhone Air on iOS 26.10.1) is correct.
python3 - "$WORK/fixtures" <<'PY'
import json
import sys

out_dir = sys.argv[1]
RUNTIME = "com.apple.CoreSimulator.SimRuntime.%s"

def device(name, udid, available=True):
    # Insertion order deliberately differs from sorted order: "udid" comes
    # first here and last in the reordered fixture.
    return {
        "udid": udid,
        "availabilityDetail": "none available" if available else "unavailable (unsupported runtime)",
        "state": "Shutdown",
        "deviceTypeIdentifier": "com.apple.CoreSimulator.SimDeviceType." + name.replace(" ", "-").replace(".", "-"),
        "isDeleted": False,
        "name": name,
        "path": "/Users/dev/Library/Developer/CoreSimulator/Devices/%s/data" % udid,
        "isAvailable": available,
    }

def bundle(devices):
    return {"devtoolsDirectory": "/Applications/Xcode.app/Contents/Developer/usr/bin", "devices": devices}

def reordered(devices):
    return {
        runtime: [{key: dev[key] for key in sorted(dev)} for dev in devs]
        for runtime, devs in devices.items()
    }

devices = {
    RUNTIME % "iOS-16-7": [device("iPhone 15", "UDID-1A")],
    RUNTIME % "iOS-26-2": [device("iPhone 16", "UDID-2A"), device("iPhone 16 Plus", "UDID-2B")],
    RUNTIME % "iOS-26-2-1": [
        device("iPhone 17", "UDID-3A"),
        device("iPhone 17", "UDID-3C"),
        device("iPhone 17 Max", "UDID-3D", available=False),
        device("iPad Pro 13-inch", "UDID-3B"),
    ],
    RUNTIME % "iOS-26-10": [
        device("iPhone Air", "UDID-4A"),
        device("iPhone Air", "UDID-4Z"),
        device("iPad Pro 11-inch", "UDID-4B"),
    ],
    RUNTIME % "iOS-26-10-1": [device("iPhone Air", "UDID-5A")],
    RUNTIME % "watchOS-11-1": [device("Apple Watch Series 11", "UDID-W1")],
    RUNTIME % "tvOS-26-2": [device("Apple TV 4K", "UDID-T1")],
}
for name, data in (
    ("pretty.json", bundle(devices)),
    ("reordered.json", bundle(reordered(devices))),
):
    open("%s/%s" % (out_dir, name), "w").write(json.dumps(data, indent=2))
for name, data in (
    ("compact.json", bundle(devices)),
    ("compact_reordered.json", bundle(reordered(devices))),
):
    open("%s/%s" % (out_dir, name), "w").write(json.dumps(data, separators=(",", ":")))

tabbed = device("iPhone QA\tRegression", "UDID-5A")
tabbed["deviceTypeIdentifier"] = "com.apple.CoreSimulator.SimDeviceType.iPhone-Air"
open("%s/tabbed.json" % out_dir, "w").write(json.dumps(bundle({
    RUNTIME % "iOS-26-10-1": [tabbed],
})))

# No eligible device: one iPhone too old for the deployment target, the newest
# runtime's iPhones marked unavailable, and only non-iOS devices left.
nothing = {
    "devices": {
        RUNTIME % "iOS-16-7": [device("iPhone 15", "UDID-1A")],
        RUNTIME % "iOS-26-10-1": [device("iPhone Air", "UDID-5A", available=False)],
        RUNTIME % "watchOS-11-1": [device("Apple Watch Series 11", "UDID-W1")],
    }
}
open("%s/none.json" % out_dir, "w").write(json.dumps(nothing, indent=2))
PY

# run_mode FIXTURE MODE [OVERRIDE]: invokes the copied test.sh, capturing exit
# status, stdout and stderr, and resets the xcodebuild call log and the override
# for each run. Sets RC, OUT and ERR.
RC=0
OUT=""
ERR=""
run_mode() {
    local fixture="$1" mode="$2" override="${3-}"
    export SIMCTL_FIXTURE="$WORK/fixtures/$fixture"
    if [ -n "$override" ]; then
        export SIMULATOR_UDID="$override"
    else
        unset SIMULATOR_UDID
    fi
    : > "$WORK/xcodebuild.args"
    set +e
    bash "$WORK/ios/scripts/test.sh" "$mode" > "$WORK/out" 2> "$WORK/err"
    RC=$?
    set -e
    OUT="$(cat "$WORK/out")"
    ERR="$(cat "$WORK/err")"
}

# args_have / args_lack: exact one-argument matches in the stub's log.
args_have() { grep -qxF -- "$1" "$WORK/xcodebuild.args"; }
args_lack() { ! grep -qxF -- "$1" "$WORK/xcodebuild.args"; }

check() {
    local name="$1"
    if eval "$2"; then
        pass "$name"
    else
        fail "$name"
    fi
}

# 1. All four serializations of the same device list select the same device, and
#    it is the iPhone on iOS 26.10.1 - the patch- and version-numeric choice.
for fixture in pretty.json compact.json reordered.json compact_reordered.json; do
    run_mode "$fixture" build
    check "selection: $fixture picks iPhone Air (UDID-5A)" \
        "[ \"$RC\" -eq 0 ] && printf '%s\n' \"\$OUT\" | grep -qxF -- 'Using simulator: iPhone Air (UDID-5A)'"
done

# 2. A valid override selects that exact device.
run_mode pretty.json build UDID-2A
check "override: an eligible UDID selects it" \
    "[ \"\$RC\" -eq 0 ] && args_have 'platform=iOS Simulator,id=UDID-2A'"

run_mode tabbed.json build
check "tabbed name: automatic selection uses the real UDID" \
    "[ \"\$RC\" -eq 0 ] && args_have 'platform=iOS Simulator,id=UDID-5A'"
run_mode tabbed.json build UDID-5A
check "tabbed name: the real UDID is accepted as an override" \
    "[ \"\$RC\" -eq 0 ] && args_have 'platform=iOS Simulator,id=UDID-5A'"
run_mode tabbed.json build Regression
check "tabbed name: the display name suffix is rejected before xcodebuild" \
    "[ \"\$RC\" -ne 0 ] && args_lack xcodebuild && printf '%s\n' \"\$ERR\" | grep -qF -- 'UDID-5A'"

# 3. Overrides that are not an exact eligible UDID fail before xcodebuild, with
#    the rejected destination and the usable UDIDs named.
check_exact_reject() {
    local label="$1" override="$2"
    run_mode pretty.json build "$override"
    [ "$RC" -ne 0 ] || { fail "$label: exit 0"; return; }
    if args_lack xcodebuild &&
        printf '%s\n' "$ERR" | grep -qF -- "SIMULATOR_UDID=$override is not an available iPhone" &&
        printf '%s\n' "$ERR" | grep -qF -- "destination platform=iOS Simulator,id=$override would be rejected" &&
        printf '%s\n' "$ERR" | grep -qF -- 'UDID-5A'
    then
        pass "$label"
    else
        fail "$label"
    fi
}
check_exact_reject "override: '.*' (regex metacharacters)" '.*'
check_exact_reject "override: 'UDID-5A.' (regex-looking prefix)" 'UDID-5A.'
check_exact_reject "override: 'udid-5a' (case must match exactly)" 'udid-5a'
check_exact_reject "override: 'UDID-1A' (iPhone on an older runtime)" 'UDID-1A'
check_exact_reject "override: 'UDID-3D' (unavailable iPhone)" 'UDID-3D'
check_exact_reject "override: 'UDID-4B' (iPad)" 'UDID-4B'
check_exact_reject "override: 'UDID-99' (unknown device)" 'UDID-99'

# 3b. A multiline value is one string, not one pattern per line: grep -F would
#     match the 'UDID-5A' line on its own and let the full malformed
#     destination reach xcodebuild. The whole override must be rejected, so the
#     xcodebuild call log stays empty and the diagnostics carry the entire
#     value (checked as exact substrings, which grep -F cannot do across
#     newlines).
multiline_override="$(printf '\\\nUDID-5A')"
run_mode pretty.json build "$multiline_override"
multiline_label="override: multiline backslash-newline-UDID-5A rejected before xcodebuild"
if [ "$RC" -ne 0 ] && args_lack xcodebuild &&
    python3 -c 'import sys; sys.exit(0 if sys.argv[1] in open(sys.argv[2]).read() else 1)' \
        "SIMULATOR_UDID=$multiline_override is not an available iPhone" "$WORK/err" &&
    python3 -c 'import sys; sys.exit(0 if sys.argv[1] in open(sys.argv[2]).read() else 1)' \
        "destination platform=iOS Simulator,id=$multiline_override would be rejected" "$WORK/err" &&
    printf '%s\n' "$ERR" | grep -qF -- 'iPhone Air'
then
    pass "$multiline_label"
else
    fail "$multiline_label"
fi

# 4. Every mode asks xcodebuild for its own fresh result bundle: the stale
#    bundle planted before the run is gone and the recorded arguments name
#    ios/.build/TestResults/<mode>.xcresult.
for mode in build unit ui all; do
    bundle="$WORK/ios/.build/TestResults/$mode.xcresult"
    mkdir -p "$bundle"
    printf 'stale\n' > "$bundle/stale.txt"
    run_mode pretty.json "$mode"
    check "$mode mode: fresh bundle $mode.xcresult requested" \
        "[ \"\$RC\" -eq 0 ] && args_have '-resultBundlePath' && args_have \"$bundle\" && [ ! -e \"$bundle/stale.txt\" ] && printf '%s\n' \"\$OUT\" | grep -qxF -- \"Results: \$bundle\""
    check "$mode mode: destination, project and derivedData in the xcodebuild call" \
        "args_have 'platform=iOS Simulator,id=UDID-5A' && args_have \"$WORK/ios/PhraseMatch.xcodeproj\" && args_have \"$WORK/ios/.build/DerivedData\""
done
run_mode pretty.json unit
check "unit mode: filtered to PhraseMatchTests" "args_have '-only-testing:PhraseMatchTests' && args_lack '-only-testing:PhraseMatchUITests'"
run_mode pretty.json ui
check "ui mode: filtered to PhraseMatchUITests" "args_have '-only-testing:PhraseMatchUITests' && args_lack '-only-testing:PhraseMatchTests'"
run_mode pretty.json all
check "all mode: no test filter" "args_lack '-only-testing:PhraseMatchTests' && args_lack '-only-testing:PhraseMatchUITests'"

# 5. No eligible device: nonzero exit, the diagnostic names the fix, and no
#    xcodebuild call.
run_mode none.json build
check "no eligible simulator: fails before xcodebuild with a fix hint" \
    "[ \"\$RC\" -ne 0 ] && args_lack xcodebuild && printf '%s\n' \"\$ERR\" | grep -qF -- 'no available iPhone simulator'"

# 6. Unknown mode fails before anything else.
run_mode pretty.json wat
check "unknown mode: fails before xcodebuild" \
    "[ \"\$RC\" -ne 0 ] && args_lack xcodebuild && printf '%s\n' \"\$ERR\" | grep -qF -- 'unknown mode'"

if [ "$failures" -ne 0 ]; then
    printf '%d check(s) FAILED\n' "$failures" >&2
    exit 1
fi
printf 'all checks passed\n'
