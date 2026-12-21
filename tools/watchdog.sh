#!/system/bin/sh
# Restart shomer.core unless the user stopped it or an update is installing.
R=/data/local/tmp/shomer
PIDF=$R/state/watchdog.pid
mkdir -p $R/state $R/logs
if [ -f "$PIDF" ]; then
  OLD=$(cat "$PIDF" 2>/dev/null)
  if [ -n "$OLD" ] && [ "$OLD" != "$$" ] && kill -0 "$OLD" 2>/dev/null; then
    exit 0
  fi
fi
echo $$ > "$PIDF"
trap "rm -f $PIDF" EXIT
while true; do
  [ -f "$R/state/stopped" ] && exit 0
  [ -f "$R/state/updating" ] && exit 0
  if ! pidof shomer.core >/dev/null 2>&1; then
    APK=$(pm path com.shomer.app | cut -d: -f2)
    if [ -n "$APK" ]; then
      LIBS=$(dirname "$APK")/lib/arm64
      CP=$APK
      [ -f /system/framework/bmmcamera.jar ] && CP=/system/framework/bmmcamera.jar:$APK
      CLASSPATH=$CP nohup taskset 0f nice -n 10 app_process -Djava.library.path=$LIBS:/system/lib64:/vendor/lib64 /system/bin --nice-name=shomer.core com.shomer.core.CoreMain $R >> $R/logs/stdout.log 2>&1 &
    fi
  fi
  sleep 3
done
