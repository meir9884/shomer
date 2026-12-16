package com.shomer.core

/**
 * One feature of the core (vehicle state, health, web, later cameras...).
 *
 * Rules every module follows:
 * - [start] returns quickly; long work goes on the module's own thread.
 * - [stop] releases everything (listeners, cameras, sockets) and is safe to call twice.
 * - A module reports trouble by throwing from [start] or calling [ModuleHost.fail]; the host
 *   restarts it with growing delays and gives up after repeated failures, without touching others.
 */
interface Module {
    val id: String

    /** Modules that still run in safe mode: the ones needed to see and fix the problem. */
    val essential: Boolean get() = false

    fun start(core: Core)
    fun stop()

    /** Short human-readable detail for the status page. */
    fun detail(): String = ""
}
