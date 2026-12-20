package com.shomer.app

internal object UpdatePolicy {
    fun accepts(name: String?, installed: Long, next: Long, current: Set<String>, candidate: Set<String>) =
        name == "com.shomer.app" && next > installed && current.isNotEmpty() && current == candidate
}
