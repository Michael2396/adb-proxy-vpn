package io.github.michael2396.adbproxyvpn

import android.util.Log

/** Tunnel states, as shown in the `state` field of every answer. */
enum class State { STOPPED, CONNECTING, CONNECTED, ERROR, REVOKED, NO_CONSENT }

/**
 * Stable error codes for the `code` field of every answer. Scripts should match on these,
 * not on the `error` text (the text is for people and may change).
 * The names are part of the public interface: do not rename them. They are listed in README.md.
 */
enum class Code {
    // Bad command input: nothing was changed. (INVALID_PROXY_URL is also the state code if a
    // stored URL fails validation at start.)
    UNKNOWN_COMMAND, INVALID_PROXY_URL, INVALID_ROTATE_URL, INVALID_ROTATE_MODE,

    // Saved settings are missing or cannot be read.
    NO_PROXY, PROXY_CORRUPT, NO_ROTATE_URL, ROTATE_URL_CORRUPT,

    // The tunnel could not be started or stopped.
    NO_CONSENT, FGS_START_DENIED, ESTABLISH_FAILED, NOT_CONNECTED, NOT_STOPPED,

    // The engine (tun2proxy) or the VPN service.
    ENGINE_RESTARTING, ENGINE_CRASHED, ENGINE_HUNG, PROCESS_EXITING, VPN_REVOKED,

    // The proxy, as seen by the IP check.
    PROXY_UNREACHABLE, PROXY_AUTH_FAILED, PROXY_REFUSED, IP_CHECK_FAILED,

    // IP rotation.
    ROTATE_URL_UNREACHABLE, ROTATE_HTTP_ERROR, ROTATE_NO_IP, ROTATE_OLD_IP_UNKNOWN, IP_UNCHANGED,

    INTERNAL_ERROR,
}

/**
 * The current VPN state, kept in the memory of the process. The service changes it and
 * ControlProvider reads it. Both live in one process, so one object is enough.
 * If the process is killed, the state is STOPPED again (which is true: no process, no VPN).
 */
object VpnState {
    /**
     * An immutable snapshot: a reader sees fields that belong together.
     * code and error are set together or are both null.
     * ip/ipAt/ipMs are the last successful IP check (status returns them without a new request).
     */
    data class Snapshot(
        val state: State,
        val code: Code?,
        val error: String?,
        val ip: String? = null,
        val ipAt: Long = 0,  // time of the check, ms since 1970
        val ipMs: Long = 0,  // how long the request took, ms
        /** Number of the start attempt: grows in onStartCommand. start/set use it to wait for THEIR result. */
        val gen: Long = 0,
    )

    @Volatile var current = Snapshot(State.STOPPED, null, null)
        private set

    val state: State get() = current.state

    /** The error text must not contain the proxy URL (it holds the password). */
    @Synchronized
    fun set(s: State, code: Code? = null, err: String? = null) {
        current = current.copy(state = s, code = code, error = err)
        Log.i(ProxyVpnService.TAG, "state=$s" + (code?.let { " code=$it" } ?: "") + (err?.let { " error=$it" } ?: ""))
    }

    /** A new start attempt: gen+1, CONNECTING. */
    @Synchronized
    fun beginAttempt() {
        current = current.copy(gen = current.gen + 1, state = State.CONNECTING, code = null, error = null)
        Log.i(ProxyVpnService.TAG, "state=CONNECTING (attempt ${current.gen})")
    }

    @Synchronized
    fun setIp(ip: String, ms: Long) {
        current = current.copy(ip = ip, ipAt = System.currentTimeMillis(), ipMs = ms)
    }

    /** Forget the last IP (remove: it belongs to the deleted proxy). */
    @Synchronized
    fun clearIp() {
        current = current.copy(ip = null, ipAt = 0, ipMs = 0)
    }
}
