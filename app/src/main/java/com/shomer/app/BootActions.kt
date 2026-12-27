package com.shomer.app

/**
 * Broadcasts that should bring Shomer back after boot or a BYD wake.
 * SCREEN_ON is registered at runtime: Android 8+ ignores it in the manifest.
 */
object BootActions {
    const val ACC_ON = "com.byd.action.ACC_ON"
    const val IGN_ON = "com.byd.action.IGN_ON"
    const val QUICKBOOT = "android.intent.action.QUICKBOOT_POWERON"
    const val HTC_QUICKBOOT = "com.htc.intent.action.QUICKBOOT_POWERON"
    const val LOCKED_BOOT = "android.intent.action.LOCKED_BOOT_COMPLETED"
    const val USER_PRESENT = "android.intent.action.USER_PRESENT"
    const val SCREEN_ON = "android.intent.action.SCREEN_ON"

    /**
     * Side doors: broadcasts Android still delivers to a stopped app, which come right after a restart or
     * during the night. BYD holds BOOT_COMPLETED back until the car is switched on.
     */
    private val SIDE = setOf(
        "android.intent.action.TIME_SET",
        "android.intent.action.TIMEZONE_CHANGED",
        "android.intent.action.MEDIA_MOUNTED",
        "android.bluetooth.device.action.ACL_CONNECTED",
    )

    /** Comes often while everything is fine: not worth a log line or an ADB call. */
    fun frequent(action: String?) = action == SCREEN_ON || action == USER_PRESENT || action in SIDE

    fun afterUpdate(action: String?) = action == "android.intent.action.MY_PACKAGE_REPLACED"

    fun startsCore(action: String?): Boolean = action in START || action in SIDE

    private val START = setOf(
        "android.intent.action.BOOT_COMPLETED",
        LOCKED_BOOT,
        QUICKBOOT,
        HTC_QUICKBOOT,
        USER_PRESENT,
        SCREEN_ON,
        ACC_ON,
        IGN_ON,
        "android.intent.action.MY_PACKAGE_REPLACED",
    )
}
