package io.github.michael2396.adbproxyvpn

import android.util.Log

/** Состояния из ТЗ. */
enum class State { STOPPED, CONNECTING, CONNECTED, ERROR, REVOKED, NO_CONSENT }

/**
 * Текущее состояние VPN в памяти процесса. Сервис его меняет, ControlProvider читает.
 * Оба живут в одном процессе, поэтому достаточно одного объекта.
 * Если процесс убит — состояние снова STOPPED (это правда: VPN без процесса не работает).
 */
object VpnState {
    /**
     * Неизменяемый снимок: читатель видит согласованные поля.
     * ip/ipAt/ipMs — последняя успешная проверка IP (status отдаёт их без нового запроса).
     */
    data class Snapshot(
        val state: State,
        val error: String?,
        val ip: String? = null,
        val ipAt: Long = 0,  // время проверки, мс с 1970
        val ipMs: Long = 0,  // задержка запроса, мс
        /** Номер попытки запуска: растёт в onStartCommand. По нему start/set ждут СВОЙ результат. */
        val gen: Long = 0,
    )

    @Volatile var current = Snapshot(State.STOPPED, null)
        private set

    val state: State get() = current.state

    /** Текст ошибки не должен содержать URL прокси (там пароль). */
    @Synchronized
    fun set(s: State, err: String? = null) {
        current = current.copy(state = s, error = err)
        Log.i(ProxyVpnService.TAG, "state=$s" + (err?.let { " error=$it" } ?: ""))
    }

    /** Новая попытка запуска: gen+1, CONNECTING. */
    @Synchronized
    fun beginAttempt() {
        current = current.copy(gen = current.gen + 1, state = State.CONNECTING, error = null)
        Log.i(ProxyVpnService.TAG, "state=CONNECTING (попытка ${current.gen})")
    }

    @Synchronized
    fun setIp(ip: String, ms: Long) {
        current = current.copy(ip = ip, ipAt = System.currentTimeMillis(), ipMs = ms)
    }

    /** Забыть последний IP (remove: он относится к удалённой прокси). */
    @Synchronized
    fun clearIp() {
        current = current.copy(ip = null, ipAt = 0, ipMs = 0)
    }
}
