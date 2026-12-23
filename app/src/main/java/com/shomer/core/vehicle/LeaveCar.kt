package com.shomer.core.vehicle

/**
 * "Switch off and leave" (Meir, 23.12): one press closes open windows, folds the mirrors, switches the
 * car off and locks it. Pure sequence, so the order and every refusal are unit-tested without a car.
 *
 * - Windows and mirrors move first, while the car is still on; off can cut their power.
 * - Nothing is locked unless the car is confirmed off, and never with a door or the trunk open.
 * - The car may unlock itself when it switches off, so the lock is read again a moment later.
 * - The message says exactly what happened; [Controls.Result.ok] only when off, locked and windows shut.
 */
internal object LeaveCar {
    interface Car {
        fun isOff(): Boolean
        /** True when any side window reports open; null when no window answers. */
        fun windowOpen(): Boolean?
        fun closeWindows(): Boolean
        fun foldMirrors(): Boolean
        fun unfoldMirrors()
        fun powerOff(): Controls.Result
        /** True when a door or the trunk reports open; null when unknown. */
        fun openingOpen(): Boolean?
        fun lock(): Boolean
        fun locked(): Boolean?
        fun sleep(ms: Long)
    }

    const val WINDOW_POLLS = 20
    const val WINDOW_POLL_MS = 500L
    /** Let the car finish its own shutdown before the lock frame. */
    const val SETTLE_MS = 2_000L
    const val RECHECK_MS = 1_500L

    fun run(car: Car): Controls.Result {
        val notes = ArrayList<String>()
        var windowsShut = true
        if (car.windowOpen() == true) {
            windowsShut = car.closeWindows() && waitWindows(car)
            notes += if (windowsShut) "החלונות נסגרו" else "חלון נשאר פתוח"
        }
        val folded = car.foldMirrors()
        notes += if (folded) "נשלחה פקודה לקיפול המראות" else "המראות לא קיבלו את הפקודה"

        if (!car.isOff()) {
            val off = car.powerOff()
            if (!off.ok) {
                if (folded) car.unfoldMirrors()
                return Controls.Result(false, "${off.message}. הרכב לא ננעל")
            }
            car.sleep(SETTLE_MS)
        }
        if (car.openingOpen() == true)
            return result(false, "הרכב כבוי אבל לא ננעל: דלת או תא מטען פתוחים", notes)

        var locked = car.lock()
        car.sleep(RECHECK_MS)
        if (!locked || car.locked() != true) locked = car.lock() && car.locked() == true
        return if (locked) result(windowsShut, "הרכב כבוי ונעול", notes)
        else result(false, "הרכב כבוי, אבל הנעילה לא אומתה. נסו לנעול שוב", notes)
    }

    private fun waitWindows(car: Car): Boolean {
        repeat(WINDOW_POLLS) {
            if (car.windowOpen() == false) return true
            car.sleep(WINDOW_POLL_MS)
        }
        return car.windowOpen() == false
    }

    private fun result(ok: Boolean, head: String, notes: List<String>) =
        Controls.Result(ok, (listOf(head) + notes).joinToString(" · "))
}
