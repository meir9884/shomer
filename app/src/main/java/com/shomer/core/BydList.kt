package com.shomer.core

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.os.HandlerThread
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo

/**
 * BYD's "disable autostart" list, read and pressed through Android's UiAutomation (as `uiautomator` does).
 * `uiautomator dump` itself only sees the *active* window, which on DiLink stays the launcher behind BYD's
 * dialog, so this goes over all windows and takes BYD's own. The row is pressed as an object, not at a guessed spot.
 */
class BydList : AutoCloseable {
    private val thread = HandlerThread("byd-list").apply { start() }
    private val ui: UiAutomation

    init {
        val conn = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
        ui = UiAutomation::class.java
            .getDeclaredConstructor(Looper::class.java, Class.forName("android.app.IUiAutomationConnection"))
            .apply { isAccessible = true }.newInstance(thread.looper, conn)
        // Does not switch off the accessibility services that are already running (BYD's status bar uses one).
        UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType)
            .invoke(ui, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        Thread.sleep(500)
    }

    private fun nodes(id: String): List<AccessibilityNodeInfo> = ui.windows.mapNotNull { it.root }
        .firstOrNull { it.packageName?.toString() == PKG }?.findAccessibilityNodeInfosByViewId("$PKG:id/$id").orEmpty()

    /** The row whose label is exactly [label]; null = not on screen now. */
    private fun row(label: String) = nodes("text").firstOrNull { it.text?.toString() == label }?.parent

    private fun switchIn(row: AccessibilityNodeInfo) =
        row.findAccessibilityNodeInfosByViewId("$PKG:id/select_button").singleOrNull()

    /** true = BYD blocks it, false = allowed, null = the row is not on screen. */
    fun blocked(label: String = SHOMER): Boolean? = row(label)?.let(::switchIn)?.isChecked

    /** Presses the row, only if its switch is on right now. */
    fun allow(label: String = SHOMER): Boolean {
        val r = row(label) ?: return false
        return switchIn(r)?.isChecked == true && r.isClickable && r.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    fun scroll(): Boolean =
        nodes("installed_app").firstOrNull()?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true

    fun describe() = nodes("text").joinToString { t -> "${t.text}=${t.parent?.let(::switchIn)?.isChecked}" }

    override fun close() {
        try { UiAutomation::class.java.getMethod("disconnect").invoke(ui) } catch (_: Throwable) {}
        thread.quitSafely()
    }

    companion object {
        const val PKG = "com.byd.appstartmanagement"
        const val SHOMER = "Shomer"

        /** Diagnosis from a shell: `CLASSPATH=<apk> app_process /system/bin com.shomer.core.BydList [allow]`. */
        @JvmStatic fun main(args: Array<String>) {
            try {
                BydList().use {
                    println(it.describe())
                    if ("allow" in args) { println("press: " + it.allow()); Thread.sleep(1_000); println(it.describe()) }
                }
            } catch (t: Throwable) { t.printStackTrace() }
            System.exit(0)
        }
    }
}
