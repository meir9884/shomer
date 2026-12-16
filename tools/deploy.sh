#!/bin/bash
# Installs a Shomer APK on the car and restarts the core on it.
# BYD drops "package replaced" broadcasts to apps that are not running (ssc_skip), so the app cannot
# always restart the core by itself after an update; this does the same steps over ADB.
# Usage: tools/deploy.sh <apk> [device]   — only when the car is in P.
set -e
APK=$1; D=${2:-172.20.10.10:5555}
adb connect $D >/dev/null
G=$(adb -s $D shell 'logcat -d -t 400 | grep -o "getGearboxAutoModeType type is: [0-9]*" | tail -1')
case "$G" in *": 1") ;; *) echo "not in P ($G) — not installing"; exit 1;; esac
adb -s $D install -r "$APK"
adb -s $D shell '
R=/data/local/tmp/shomer; T=$(cat $R/state/token 2>/dev/null)
pm grant com.shomer.app android.permission.RECORD_AUDIO; appops set com.shomer.app SYSTEM_ALERT_WINDOW allow
[ -n "$T" ] && curl -s -m 5 -X POST -H "x-shomer-token: $T" -d "{}" http://127.0.0.1:8080/api/prepare-update >/dev/null
for i in $(seq 1 15); do pidof shomer.core >/dev/null || break; sleep 1; done
P=$(pidof shomer.core) && kill $P && sleep 2
[ -f $R/state/stopped ] && { echo "core was stopped by the user — left stopped"; exit 0; }
APK=$(pm path com.shomer.app | cut -d: -f2); LIBS=$(dirname $APK)/lib/arm64; rm -f $R/state/updating
CLASSPATH=/system/framework/bmmcamera.jar:$APK nohup taskset 0f nice -n 10 app_process -Djava.library.path=$LIBS:/system/lib64:/vendor/lib64 /system/bin --nice-name=shomer.core com.shomer.core.CoreMain $R >> $R/logs/stdout.log 2>&1 &
sleep 8; echo core=$(pidof shomer.core)'
