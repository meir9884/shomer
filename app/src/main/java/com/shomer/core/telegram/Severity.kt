package com.shomer.core.telegram

/**
 * Three Telegram / Sentry tiers. Ordinal order is NOTICE < ALERT < CRITICAL,
 * so an event can only rise, never fall, while it is open.
 */
enum class Severity {
    /** Background motion, a brief passer-by, small or unknown movement. */
    NOTICE,
    /** Sustained or significant motion near the car; someone close or approaching. */
    ALERT,
    /** Impact, a locked door/trunk opening, or very-close sustained intrusion. */
    CRITICAL;

    companion object {
        fun max(a: Severity, b: Severity): Severity = if (a.ordinal >= b.ordinal) a else b
    }
}
