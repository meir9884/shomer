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

    fun afterUpdate(action: String?) = action == "android.intent.action.MY_PACKAGE_REPLACED"

    fun startsCore(action: String?): Boolean = action in START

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
