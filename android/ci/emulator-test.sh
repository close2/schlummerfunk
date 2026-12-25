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

# The relay tests need a real server. It refuses private addresses as targets, so this machine gets a public one.
arguments=()
if [[ -n ${SF_SERVER_BINARY:-} ]]; then
  ip=11.22.33.44; key=$(openssl rand -hex 16)
  sudo ip addr add $ip/32 dev lo || exit 1
  SF_LISTEN=127.0.0.1:8080 SF_RELAY_KEYS=$key SF_RELAY_PUBLIC_IP=$ip SF_OTHER_SERVERS=ws://127.0.0.1:8081 SF_METRICS_LISTEN=127.0.0.1:9090 "$SF_SERVER_BINARY" > "$out/server.txt" 2>&1 &
  first=$!
  # A second one, which takes over if the first one fails.
  SF_LISTEN=127.0.0.1:8081 SF_RELAY_KEYS=$key SF_RELAY_PUBLIC_IP=$ip SF_STUN_LISTEN=:3479 SF_STUN_PUBLIC_PORT=3479 \
    SF_RELAY_PORT_MIN=49400 SF_RELAY_PORT_MAX=49599 "$SF_SERVER_BINARY" > "$out/server2.txt" 2>&1 &
  second=$!
  # How many ports the relay needs.
  while sleep 2; do curl -s http://127.0.0.1:9090/metrics | grep '^schlummerfunk_relay_allocations'; done | uniq > "$out/allocations.txt" &
  trap "kill $first $second $!" EXIT
  adb reverse tcp:8080 tcp:8080 && adb reverse tcp:8081 tcp:8081 || exit 1
  arguments=(-e server ws://127.0.0.1:8080 -e relayKey "$key")
fi
adb logcat -c
timeout 1500 adb shell am instrument -w "${arguments[@]}" "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee "$out/result.txt"
adb logcat -d > "$out/logcat.txt"
adb pull "/sdcard/Android/data/$app/files/screenshots" "$out/" || true
adb exec-out run-as "$app" cat files/report/report.txt > "$out/report.txt" || true
grep -q '^OK (' "$out/result.txt"
