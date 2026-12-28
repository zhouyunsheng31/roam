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
runtime = read("src/app/roam/pocket/PocketRuntime.java")
build = read("build.sh")
verify = read("verify.sh")
upgrade = read("tools/verify_upgrade.sh")
payload = read("tools/build_payload.sh")
host_tests = read("tests/run-host-tests.sh")
ledger = read("tools/payload_ledger.py")
preflight = read("tools/preflight_overlay.sh")

require("ensureInstantView" not in main_activity and "instant-start" not in build
        and "assets/instant" not in build and "INSTANT_UI" not in preflight,
        "no bundled instant launcher or second startup WebView")
home = read("../native-home/overlay-src/plugins/home/home-app.tsx")
require("RoamLoading" not in home and "data-roam-home-wait" not in home and "<Launcher " in home and "data-roam-layout=" in home,
        "Home renders the app registry independently of shared state")
loading = main_activity.split("private View buildLoadingLayer", 1)[1].split("private View buildFailureLayer", 1)[0]
require('makeButton("复制日志"' in loading and 'copyDiagnosticReport()' in loading
        and 'startupLog.report()' in main_activity and 'observeFirstPage(view,' in main_activity,
        "native splash can copy the startup timeline before the page is ready")
finish = main_activity.split("private void revealPage", 1)[1].split("private void", 1)[0]
require("showWeb();" in finish and finish.index("showWeb();") < finish.index("beginDesktopProbe();")
        and "handoff" not in finish, "show Pi before probing interactivity")

require('VERSION_NAME="${ROAM_VERSION_NAME:-0.2.4}"' in build
        and 'VERSION_CODE="${ROAM_VERSION_CODE:-7}"' in build,
        "build.sh defaults to 0.2.4 / versionCode 7")
require('Roam-0.2.4.apk' in verify
        and 'EXPECTED_VERSION="0.2.4"' in verify
        and "0.2.4) EXPECTED_CODE=7" in verify
        and "PiScripts" in verify,
        "verify.sh validates 0.2.4 / versionCode 7 + PiScripts")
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
