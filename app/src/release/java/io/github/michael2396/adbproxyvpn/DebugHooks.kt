package io.github.michael2396.adbproxyvpn

/** release: тестовых крючков нет (настоящие — в app/src/debug). */
object DebugHooks {
    @Suppress("UNUSED_PARAMETER")
    fun command(method: String): String? = null
    fun afterEngineRun() {}
}
