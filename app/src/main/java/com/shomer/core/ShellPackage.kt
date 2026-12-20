package com.shomer.core

/**
 * app_process runs as UID 2000, but the system context still reports package "android" (UID 1000).
 * AppOps then throws: Given calling package android does not match caller's uid 2000.
 * The matching package for that UID is com.android.shell.
 */
object ShellPackage {
    const val NAME = "com.android.shell"
    const val SYSTEM = "android"
    const val SHELL_UID = 2000

    fun opPackage(uid: Int, reported: String?): String {
        if (uid == SHELL_UID && (reported.isNullOrBlank() || reported == SYSTEM)) return NAME
        return reported?.takeIf { it.isNotBlank() } ?: NAME
    }
}
