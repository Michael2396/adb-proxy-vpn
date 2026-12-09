package io.github.michael2396.adbproxyvpn

/** release: there are no test hooks (the real ones are in app/src/debug). */
object DebugHooks {
    @Suppress("UNUSED_PARAMETER")
    fun command(ctx: android.content.Context, method: String): String? = null
    fun afterEngineRun() {}
    fun beforeResolve() {}
}
