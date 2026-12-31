package com.shomer.core

/**
 * OverDrive-style single-instance shell loop that brings `shomer.core` back if vold (or anything
 * else) kills it. Stops itself when the user pressed stop or an update is installing.
 */
object CoreWatchdog {
    const val SCRIPT_NAME = "watchdog.sh"
    const val PID_NAME = "watchdog.pid"
    const val SLEEP_S = 3

    fun shouldRun(stopped: Boolean, updating: Boolean): Boolean = !stopped && !updating

    fun script(
        root: String,
        pin: String = "taskset 0f ",
        bmm: String = "/system/framework/bmmcamera.jar",
    ): String = """
        |#!/system/bin/sh
        |# Restart shomer.core unless the user stopped it or an update is installing.
        |R=$root
        |PIDF=${'$'}R/state/$PID_NAME
        |mkdir -p ${'$'}R/state ${'$'}R/logs
        |if [ -f "${'$'}PIDF" ]; then
        |  OLD=${'$'}(cat "${'$'}PIDF" 2>/dev/null)
        |  if [ -n "${'$'}OLD" ] && [ "${'$'}OLD" != "${'$'}${'$'}" ] && kill -0 "${'$'}OLD" 2>/dev/null &&
        |     grep -q $SCRIPT_NAME "/proc/${'$'}OLD/cmdline" 2>/dev/null; then
        |    exit 0
        |  fi
        |fi
        |echo ${'$'}${'$'} > "${'$'}PIDF"
        |trap "rm -f ${'$'}PIDF" EXIT
        |while true; do
        |  [ -f "${'$'}R/state/stopped" ] && exit 0
        |  [ -f "${'$'}R/state/updating" ] && exit 0
        |  if ! pidof shomer.core >/dev/null 2>&1; then
        |    APK=${'$'}(pm path com.shomer.app | cut -d: -f2)
        |    if [ -n "${'$'}APK" ]; then
        |      LIBS=${'$'}(dirname "${'$'}APK")/lib/arm64
        |      CP=${'$'}APK
        |      [ -f $bmm ] && CP=$bmm:${'$'}APK
        |      CLASSPATH=${'$'}CP nohup ${pin}nice -n 10 app_process -Djava.library.path=${'$'}LIBS:/system/lib64:/vendor/lib64 /system/bin --nice-name=shomer.core com.shomer.core.CoreMain ${'$'}R >> ${'$'}R/logs/stdout.log 2>&1 &
        |    fi
        |  fi
        |  sleep $SLEEP_S
        |done
        |""".trimMargin()

    fun writeAndLaunchCmd(root: String, pin: String = "taskset 0f "): String {
        val body = script(root, pin)
        return "mkdir -p $root/state $root/logs && cat > $root/$SCRIPT_NAME << 'SHOMER_WD'\n" +
            body + "SHOMER_WD\nchmod 755 $root/$SCRIPT_NAME && " + launchCmd(root)
    }

    fun launchCmd(root: String): String =
        "nohup sh $root/$SCRIPT_NAME </dev/null >/dev/null 2>&1 &"

    /** Kill the watchdog loop. Does not touch shomer.core. */
    fun stopCmd(root: String): String =
        "if [ -f $root/state/$PID_NAME ]; then W=\$(cat $root/state/$PID_NAME); " +
            "[ -n \"\$W\" ] && kill \$W 2>/dev/null; rm -f $root/state/$PID_NAME; fi; true"
}
