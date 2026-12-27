#!/usr/bin/env python3
"""Static 0.2.4 regression checks (no Android device or APK build required)."""
import pathlib
import sys

root = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else ".").resolve()
errors = []


def read(rel):
    return (root / rel).read_text(encoding="utf-8")


def require(cond, message):
    if cond:
        print("PASS  " + message)
    else:
        errors.append(message)
        print("FAIL  " + message)


main_activity = read("src/app/roam/pocket/MainActivity.java")
instant_page = read("src/app/roam/pocket/InstantPage.java")
instant_scripts = read("src/app/roam/pocket/InstantScripts.java")
launch_recovery = read("src/app/roam/pocket/LaunchRecovery.java")
runtime = read("src/app/roam/pocket/PocketRuntime.java")
build = read("build.sh")
verify = read("verify.sh")
upgrade = read("tools/verify_upgrade.sh")
payload = read("tools/build_payload.sh")
host_tests = read("tests/run-host-tests.sh")
ledger = read("tools/payload_ledger.py")
preflight = read("tools/preflight_overlay.sh")

require("new LaunchRecovery()" in main_activity,
        "MainActivity uses LaunchRecovery recovery policy")
require("onInstantReadyTimedOut" in main_activity
        and 'onInstantFailed("timeout")' not in main_activity,
        "3.5s instant timeout no longer destroys desktop/falls back to legacy loader")
require("recovery.onInstantTimeout" in main_activity
        and "instantView.destroy()" not in main_activity.split("private void onInstantReadyTimedOut", 1)[1].split("private ", 1)[0],
        "instant timeout keeps the bundled WebView alive")
require("recovery.onInstantReady" in main_activity
        and "recovery.onPiHomeObserved" in main_activity
        and "applyPiRecoveryAction" in main_activity
        and "reloadPiPageForRecovery" in main_activity,
        "MainActivity accepts late instantReady and wires Pi Home recovery")
require("SHOW_RETRY_HINT" in launch_recovery
        and "SHOW_RETRY_HINT" in main_activity
        and "piRetryHintShown" in launch_recovery,
        "slow Pi load offers non-destructive SHOW_RETRY_HINT instead of timer reload")
handoff_branch = launch_recovery.split("if (handoffDone) {", 1)[1].split("// Real renderer crash", 1)[0]
require("NO_ACTION" in handoff_branch
        and "!webViewPresent || pageFailed" in handoff_branch
        and "piViewRecreateNeeded || piFailedAt >= 0" in handoff_branch,
        "handed-off coding/settings waits on slow state and only falls back on real failure/crash")
require("piRetryNoticeMessage" in main_activity
        and "piRetryNoticeMessage != null" in main_activity
        and "s.phase == StatusSnapshot.Phase.READY" in main_activity
        and "instantRetryNoticeJson" in main_activity,
        "retry notice persists across ordinary runtime READY status pushes")
require("clearPiRetryNotice" in main_activity
        and "recovery.resetPiForManualRetry" in main_activity
        and "homeObserved && piRetryNoticeMessage != null" in main_activity
        and "handoff.cancelPending" in main_activity,
        "retry/fallback/late-home/cancel paths clear or preserve retry notice safely")
slow_branch = main_activity.split("if (action == LaunchRecovery.Action.SHOW_RETRY_HINT) {", 1)[1] \
    .split("\n        if (handoffDoneFlag)", 1)[0]
require("fallBackToInstant" not in slow_branch
        and "reloadPiPageForRecovery" not in slow_branch
        and "pushInstantErrorEvent" in slow_branch,
        "slow-hint action never falls back/reloads; only shows retry prompt")
require('public static final String BRIDGE_OBJECT = "__RoamInstantNative";' in instant_page,
        "InstantPage bridge name is __RoamInstantNative")
require("window.__RoamInstantNative" in instant_scripts,
        "InstantScripts uses __RoamInstantNative")

require('VERSION_NAME="${ROAM_VERSION_NAME:-0.2.4}"' in build
        and 'VERSION_CODE="${ROAM_VERSION_CODE:-7}"' in build,
        "build.sh defaults to 0.2.4 / versionCode 7")
require('Roam-0.2.4.apk' in verify
        and 'EXPECTED_VERSION="0.2.4"' in verify
        and "0.2.4) EXPECTED_CODE=7" in verify
        and "LaunchRecovery" in verify,
        "verify.sh validates 0.2.4 / versionCode 7 + LaunchRecovery")
require('APP_VERSION = "0.2.4"' in runtime,
        "PocketRuntime APP_VERSION is 0.2.4")
require('String vn = "0.2.4";' in main_activity and "int vc = 7;" in main_activity,
        "MainActivity startup metrics fallback version is 0.2.4 / 7")
require('OLD_APK="${1:-$ROOT/dist/Roam-0.2.3.apk}"' in upgrade
        and 'NEW_APK="${2:-$ROOT/dist/Roam-0.2.4.apk}"' in upgrade
        and "roam-pocket-0.2.4-" in upgrade,
        "verify_upgrade.sh defaults to 0.2.3 -> 0.2.4 and accepts 0.2.4 payload versions")
require('VERSION_NAME="${ROAM_VERSION:-0.2.4}"' in payload,
        "build_payload.sh defaults to 0.2.4")
require('ROAM_VERSION="${ROAM_VERSION:-0.2.4}"' in host_tests,
        "tests/run-host-tests.sh defaults to 0.2.4")
require(ledger.count("roam-pocket-0.2.4-") >= 4,
        "payload_ledger.py enforces 0.2.3+ ledgers for 0.2.4 payloads")
require("0.2.4 (versionCode 7)" in preflight and "0.2.4 / 7" in preflight,
        "preflight_overlay.sh targets 0.2.4 / 7")

if errors:
    print("SOURCE/META CHECK: FAIL (%d)" % len(errors))
    sys.exit(1)
print("SOURCE/META CHECK: PASS (0.2.4 timeout/recovery/bridge + version/upgrade config)")
