package com.shomer.core.ota

import java.io.File

/**
 * Detached install helper. Survives the core shutdown, re-checks the install gate, then
 * pm-installs the already verified APK and brings the new core back.
 */
internal object OtaInstall {
    fun writeScript(dir: File, apk: File, root: File): File {
        dir.mkdirs()
        val script = File(dir, "install.sh")
        script.writeText(scriptText(apk.absolutePath, root.absolutePath))
        script.setExecutable(true, false)
        return script
    }

    fun launch(script: File) {
        ProcessBuilder("sh", "-c", "nohup sh ${script.absolutePath} >/dev/null 2>&1 &")
            .redirectErrorStream(true)
            .start()
    }

    internal fun scriptText(apk: String, root: String) = """
        |#!/system/bin/sh
        |# Shomer OTA helper. Runs as shell after the core has been asked to stop.
        |R=$root
        |APK=$apk
        |LOG=${'$'}R/logs/core.log
        |ACT=${'$'}R/state/activity.jsonl
        |note() { echo "${'$'}(date) I Ota: ${'$'}1" >> "${'$'}LOG"; }
        |fail() {
        |  note "install failed: ${'$'}1"
        |  echo "{\"t\":${'$'}(date +%s)000,\"event\":\"ota\",\"source\":\"core\",\"detail\":\"${'$'}1\",\"ok\":false}" >> "${'$'}ACT"
        |  rm -f "${'$'}R/state/updating" "${'$'}R/state/ota-pending"
        |  start_core
        |  exit 1
        |}
        |start_core() {
        |  [ -f "${'$'}R/state/stopped" ] && return 0
        |  APKPATH=${'$'}(pm path com.shomer.app | cut -d: -f2)
        |  [ -n "${'$'}APKPATH" ] || return 0
        |  LIBS=${'$'}(dirname "${'$'}APKPATH")/lib/arm64
        |  rm -f "${'$'}R/state/updating"
        |  if [ -f "${'$'}R/watchdog.sh" ]; then
        |    nohup sh "${'$'}R/watchdog.sh" >/dev/null 2>&1 &
        |  else
        |    CLASSPATH=/system/framework/bmmcamera.jar:${'$'}APKPATH nohup taskset 0f nice -n 10 app_process -Djava.library.path=${'$'}LIBS:/system/lib64:/vendor/lib64 /system/bin --nice-name=shomer.core com.shomer.core.CoreMain ${'$'}R >> ${'$'}R/logs/stdout.log 2>&1 &
        |  fi
        |}
        |append_ssc() {
        |  ns=${'$'}1
        |  cur=${'$'}(settings get "${'$'}ns" ssc_whitelist 2>/dev/null || true)
        |  case "${'$'}cur" in
        |    *com.shomer.app*) ;;
        |    ""|null|NULL) settings put "${'$'}ns" ssc_whitelist com.shomer.app ;;
        |    *) settings put "${'$'}ns" ssc_whitelist "${'$'}cur,com.shomer.app" ;;
        |  esac
        |}
        |note "helper start"
        |T=${'$'}(cat "${'$'}R/state/token" 2>/dev/null)
        |[ -n "${'$'}T" ] || fail "no token"
        |GATE=${'$'}(curl -s -m 4 -H "x-shomer-token: ${'$'}T" http://127.0.0.1:8080/api/ota/gate)
        |echo "${'$'}GATE" | grep -q '"allow":true' || fail "install gate closed"
        |curl -s -m 5 -X POST -H "x-shomer-token: ${'$'}T" -d "{}" http://127.0.0.1:8080/api/prepare-update >/dev/null
        |for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
        |  pidof shomer.core >/dev/null || break
        |  sleep 1
        |done
        |P=${'$'}(pidof shomer.core) && kill ${'$'}P && sleep 2
        |[ -f "${'$'}APK" ] || fail "missing apk"
        |pm install -r "${'$'}APK" || fail "pm install"
        |pm grant com.shomer.app android.permission.RECORD_AUDIO || true
        |pm grant com.shomer.app android.permission.ACCESS_FINE_LOCATION || true
        |pm grant com.shomer.app android.permission.ACCESS_COARSE_LOCATION || true
        |pm grant com.shomer.app android.permission.ACCESS_BACKGROUND_LOCATION || true
        |APP_UID=${'$'}(pm list packages -U com.shomer.app | sed -n 's/.*uid://p')
        |[ -n "${'$'}APP_UID" ] && cmd appops set --uid "${'$'}APP_UID" COARSE_LOCATION allow || true
        |[ -n "${'$'}APP_UID" ] && cmd appops set --uid "${'$'}APP_UID" FINE_LOCATION allow || true
        |appops set com.shomer.app SYSTEM_ALERT_WINDOW allow || true
        |dumpsys deviceidle whitelist +com.shomer.app || true
        |append_ssc global || true
        |append_ssc secure || true
        |cmd appops set com.shomer.app BOOT_COMPLETED allow || true
        |cmd appops set com.shomer.app AUTO_START allow || true
        |note "install ok"
        |echo "{\"t\":${'$'}(date +%s)000,\"event\":\"ota\",\"source\":\"core\",\"detail\":\"הותקן עדכון\",\"ok\":true}" >> "${'$'}ACT"
        |start_core
        |sleep 6
        |note "core=${'$'}(pidof shomer.core)"
        |""".trimMargin()
}
