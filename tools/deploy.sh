#!/bin/bash
# Installs a Shomer APK on the car and restarts the core on it.
# BYD drops "package replaced" broadcasts to apps that are not running (ssc_skip), so the app cannot
# always restart the core by itself after an update; this does the same steps over ADB.
# Usage: tools/deploy.sh <apk> [device]   — only when the car is in P.
set -eo pipefail
APK=$1; D=${2:-${SHOMER_CAR:-10.0.0.144:5555}}   # home Wi-Fi; on the phone hotspot it is 172.20.10.10:5555
adb connect "$D" >/dev/null
# The dashboard moved from 8080 to 8090 in 0.41 (8080 belongs to OverDrive). Ask the version that is installed now.
MINOR=$(adb -s "$D" shell 'dumpsys package com.shomer.app' | sed -n 's/.*versionName=0\.\([0-9]*\)\..*/\1/p' | sort -n | tail -1)
WEB=8090; if [ -n "$MINOR" ] && [ "$MINOR" -lt 41 ]; then WEB=8080; fi
# Requires the live sensor endpoint introduced in 0.19.0. Never infer parking from logs.
if ! adb -s "$D" shell "WEB=$WEB;"'T=$(cat /data/local/tmp/shomer/state/token) && curl -fsS -m 4 -H "x-shomer-token: $T" -d "{}" http://127.0.0.1:$WEB/api/power/check' |
    jq -es 'length == 1 and (.[0] | .ready == true and .power == "ON" and .gear == "P" and .speed == 0)' >/dev/null
then
    echo "Install blocked. Require jq, running Shomer 0.19.0+, live ON, P and zero speed." >&2
    exit 1
fi
adb -s "$D" install -r "$APK"
adb -s "$D" shell "WEB=$WEB;"'
# One-time BYD start-control: append Shomer, never replace the existing whitelist.
append_ssc() {
  ns=$1
  cur=$(settings get "$ns" ssc_whitelist 2>/dev/null || true)
  case "$cur" in
    *com.shomer.app*) ;;
    ""|null|NULL) settings put "$ns" ssc_whitelist com.shomer.app ;;
    *) settings put "$ns" ssc_whitelist "$cur,com.shomer.app" ;;
  esac
}
append_ssc global || true
append_ssc secure || true
cmd appops set com.shomer.app BOOT_COMPLETED allow || true
cmd appops set com.shomer.app AUTO_START allow || true
dumpsys deviceidle whitelist +com.shomer.app || true
pm grant com.shomer.app android.permission.ACCESS_FINE_LOCATION || true
pm grant com.shomer.app android.permission.ACCESS_COARSE_LOCATION || true
pm grant com.shomer.app android.permission.ACCESS_BACKGROUND_LOCATION || true
APP_UID=$(pm list packages -U com.shomer.app | sed -n 's/.*uid://p')
[ -n "$APP_UID" ] && cmd appops set --uid "$APP_UID" COARSE_LOCATION allow || true
[ -n "$APP_UID" ] && cmd appops set --uid "$APP_UID" FINE_LOCATION allow || true
R=/data/local/tmp/shomer; T=$(cat $R/state/token 2>/dev/null)
pm grant com.shomer.app android.permission.RECORD_AUDIO; appops set com.shomer.app SYSTEM_ALERT_WINDOW allow
[ -n "$T" ] && curl -s -m 5 -X POST -H "x-shomer-token: $T" -d "{}" http://127.0.0.1:$WEB/api/prepare-update >/dev/null
date > $R/state/updating
if [ -f $R/state/watchdog.pid ]; then W=$(cat $R/state/watchdog.pid); [ -n "$W" ] && kill $W 2>/dev/null; rm -f $R/state/watchdog.pid; fi
for i in $(seq 1 15); do pidof shomer.core >/dev/null || break; sleep 1; done
P=$(pidof shomer.core) && kill $P && sleep 2
[ -f $R/state/stopped ] && { echo "core was stopped by the user — left stopped"; exit 0; }
rm -f $R/state/updating'
if adb -s "$D" shell '[ -f /data/local/tmp/shomer/state/stopped ]'; then
    echo "core was stopped by the user — left stopped"
    exit 0
fi
# Same watchdog the app starts: relaunches shomer.core if vold kills it after ACC-OFF.
adb -s "$D" push "$(dirname "$0")/watchdog.sh" /data/local/tmp/shomer/watchdog.sh
adb -s "$D" shell 'chmod 755 /data/local/tmp/shomer/watchdog.sh; nohup sh /data/local/tmp/shomer/watchdog.sh >/dev/null 2>&1 & sleep 8; echo core=$(pidof shomer.core)'
