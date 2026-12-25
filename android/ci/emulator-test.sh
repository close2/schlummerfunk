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

# The relay tests need a real server, at an address that the emulator does not have itself.
arguments=()
if [[ -n ${SF_SERVER_BINARY:-} ]]; then
  ip=11.22.33.44; key=$(openssl rand -hex 16)
  sudo ip addr add $ip/32 dev lo || exit 1
  SF_LISTEN=127.0.0.1:8080 SF_RELAY_KEYS=$key SF_RELAY_PUBLIC_IP=$ip SF_OTHER_SERVERS=ws://127.0.0.1:8081 "$SF_SERVER_BINARY" > "$out/server.txt" 2>&1 &
  first=$!
  # A second one, which takes over if the first one fails.
  SF_LISTEN=127.0.0.1:8081 SF_RELAY_KEYS=$key SF_RELAY_PUBLIC_IP=$ip SF_STUN_LISTEN=:3479 SF_STUN_PUBLIC_PORT=3479 \
    "$SF_SERVER_BINARY" > "$out/server2.txt" 2>&1 &
  second=$!
  # A third one with a relay for everybody, which has used 95 % of its month.
  state=$(mktemp); echo "{\"month\":\"$(date -u +%Y-%m)\",\"monthBytes\":950000000000}" > "$state"
  SF_LISTEN=127.0.0.1:8082 SF_RELAY_OPEN=true SF_RELAY_MONTHLY_GB=1000 SF_STATE_FILE=$state SF_RELAY_PUBLIC_IP=$ip \
    SF_STUN_LISTEN=:3480 SF_STUN_PUBLIC_PORT=3480 "$SF_SERVER_BINARY" > "$out/server3.txt" 2>&1 &
  trap "kill $first $second $!" EXIT
  adb reverse tcp:8080 tcp:8080 && adb reverse tcp:8081 tcp:8081 && adb reverse tcp:8082 tcp:8082 || exit 1
  arguments=(-e server ws://127.0.0.1:8080 -e relayKey "$key")
fi
# Android sometimes restarts its services once more after it has started.
for _ in $(seq 60); do adb shell am get-current-user 2>/dev/null | grep -q '^0' && break; sleep 2; done
adb logcat -c
timeout 1500 adb shell am instrument -w "${arguments[@]}" "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee "$out/result.txt"
good=0
grep -q '^OK (' "$out/result.txt" || good=1
# A browser on this computer watches the emulator.
if [[ -n ${SF_SERVER_BINARY:-} ]]; then
  CHROMIUM=${CHROMIUM:-google-chrome} timeout 420 node --experimental-websocket ../server/testdata/watch.mjs http://127.0.0.1:8080 "$out" > "$out/browser.txt" 2>&1 &
  browser=$!
  for _ in $(seq 60); do [[ -s $out/code.txt ]] && break; sleep 1; done
  timeout 400 adb shell am instrument -w "${arguments[@]}" -e watch "'$(cat "$out/code.txt")'" -e class monster.hexe.schlummerfunk.EndToEndTest#browserWatches \
    "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee "$out/result-browser.txt"
  grep -q '^OK (' "$out/result-browser.txt" || good=1
  wait $browser || good=1
  cat "$out/browser.txt"
fi
adb logcat -d > "$out/logcat.txt"
adb pull "/sdcard/Android/data/$app/files/screenshots" "$out/" || true
adb exec-out run-as "$app" cat files/report/report.txt > "$out/report.txt" || true
exit $good
