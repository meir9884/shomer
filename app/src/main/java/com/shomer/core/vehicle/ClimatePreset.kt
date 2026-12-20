package com.shomer.core.vehicle

internal object ClimatePreset {
    fun apply(id: Int, allowed: () -> Boolean, send: (String, Int) -> Controls.Result): Controls.Result {
        val (temp, fan) = when (id) {
            1 -> 19 to 5
            2 -> 22 to 2
            3 -> 25 to 3
            else -> return Controls.Result(false, "מצב מיזוג לא מוכר")
        }
        // DiLink 3.0: set the target temperature before start(), matching OverDrive's proven sequence.
        val steps = listOf("ac_temp" to temp, "ac_on" to 0, "ac_fan" to fan)
        for ((i, step) in steps.withIndex()) {
            val partial = if (i == 0) "" else "בוצעו $i מתוך 3 פעולות. ייתכן שהמזגן פועל. "
            if (!allowed()) return Controls.Result(false, partial + "נדרש רכב דולק ועומד ב־P במצב רגיל")
            val result = send(step.first, step.second)
            if (!result.ok) return Controls.Result(false, partial + result.message)
        }
        return Controls.Result(true, "המזגן הופעל · $temp° · מאוורר $fan")
    }
}
