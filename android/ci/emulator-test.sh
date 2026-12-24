#!/bin/bash
# Runs the end-to-end tests on a running emulator and collects screenshots and reports in $1.
set -uo pipefail
out=$1; app=monster.hexe.schlummerfunk.debug
mkdir -p "$out"
cd "$(dirname "$0")/.."
adb install -r -t app/build/outputs/apk/debug/app-debug.apk || exit 1
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || exit 1
# Slow emulators cover the app with "Launcher is not responding".
adb shell settings put global hide_error_dialogs 1
adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null
adb logcat -c
timeout 1200 adb shell am instrument -w "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee "$out/result.txt"
adb logcat -d > "$out/logcat.txt"
adb pull "/sdcard/Android/data/$app/files/screenshots" "$out/" || true
adb exec-out run-as "$app" cat files/report/report.txt > "$out/report.txt" || true
grep -q '^OK (' "$out/result.txt"
