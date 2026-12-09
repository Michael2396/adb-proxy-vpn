package io.github.michael2396.adbproxyvpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.github.shadowsocks.bg.Tun2proxy
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The VPN service: it creates the tun interface (a virtual network card) through which
 * Android hands us all traffic of the phone, and passes its descriptor to tun2proxy.
 * tun2proxy reads IP packets from the tun and sends the connections to the proxy.
 *
 * Threads. All transitions (start, stop, restart, IP check results) run ONLY on the main
 * thread. Commands from ControlProvider (a binder thread) are forwarded there with main.post.
 *
 * Kill switch. The tun stays open the whole time the VPN is on, also between engine restarts.
 * While the engine is down, nobody reads packets from the tun: the phone's traffic is lost,
 * but it does NOT go out directly around the proxy. The tun is closed in stopVpn(): on
 * stop/remove/onRevoke and when a tun cannot be had at all (establish() failed, no consent).
 * A saved proxy that cannot be used (it cannot be decrypted, fails validation, is missing)
 * does NOT close the tun while the VPN must be on: see blockOrStop().
 * Limits: if the process is killed (APK update, low memory, force-stop), the kernel closes
 * the tun, and traffic goes out directly until the service is started again. This is not the
 * system-level "Always-on VPN".
 *
 * Turning off (stop/remove/onRevoke -> enabled=false) must give the phone its direct network
 * back: as long as one tun fd is open, the interface lives and the routes lead into it. If
 * the engine hangs and holds the fd, the process ends itself (dieSoon): the kernel closes all
 * its fds and the tun disappears.
 * If the engine hangs while the VPN must stay on (enabled=true), the process does NOT end:
 * the state is ERROR (HUNG_MSG), the tun stays open, traffic is blocked until a stop command.
 */
class ProxyVpnService : VpnService() {

    companion object {
        const val TAG = "AdbProxyVpn"
        /** Added to the error when the saved proxy cannot be used and the tun is kept (see blockOrStop). */
        const val BLOCKED_MSG = "the VPN stays on and traffic is blocked: run set, or stop to get the direct network back"
        /** Restart the engine (after set: with the new proxy), even if it is already running. */
        const val ACTION_RESTART = "io.github.michael2396.adbproxyvpn.RESTART"
        private const val CHANNEL_ID = "vpn"
        private const val NOTIF_ID = 1
        private const val MTU = 1500
        /** How long after an engine start the IP is checked. */
        private const val FIRST_CHECK_DELAY_MS = 1000L
        /** IP check repeat interval while the proxy does not answer. */
        private const val RECHECK_MS = 30_000L
        /** IP check delay after a network change (lets the network settle). */
        private const val NET_CHANGE_CHECK_MS = 3000L
        /** How long we wait for run() to return after stop(). */
        const val STOP_TIMEOUT_MS = 5000L
        /** How long we wait for the system to resolve the proxy host name. */
        private const val RESOLVE_TIMEOUT_MS = 8000L
        /**
         * How many lookup threads may run at once. An abandoned lookup lives until the system
         * resolver gives up (27 s was seen), and every attempt or command starts a new one.
         */
        private const val MAX_LOOKUPS = 4
        /** The engine is restarted because the proxy's address changed at most this often. */
        private const val ADDRESS_RESTART_MIN_MS = 5 * 60_000L
        private val lookups = AtomicInteger(0)

        /** All addresses of a host, IPv4 first. Blocks: never on the main thread. */
        private fun lookup(host: String): List<InetAddress> {
            DebugHooks.beforeResolve() // debug: may make the lookup slow (test); release: empty
            val all = InetAddress.getAllByName(host)
            // IPv4 first: it works on every network the phone has (464XLAT on IPv6-only ones).
            return all.filter { it is Inet4Address } + all.filter { it !is Inet4Address }
        }

        /**
         * Runs a lookup on its own thread and posts the result to the main thread.
         * false means too many lookups are still running, and nothing was started.
         */
        private fun lookupAsync(host: String, main: Handler, done: (Result<List<InetAddress>>) -> Unit): Boolean {
            if (lookups.incrementAndGet() > MAX_LOOKUPS) {
                lookups.decrementAndGet()
                return false
            }
            try {
                Thread({
                    val r = try {
                        runCatching { lookup(host) }
                    } finally {
                        lookups.decrementAndGet()
                    }
                    main.post { done(r) }
                }, "resolve-proxy").apply { isDaemon = true }.start()
            } catch (e: Throwable) { // no memory for a new thread
                lookups.decrementAndGet()
                return false
            }
            return true
        }
        /** Engine restart delays after a crash: 1, 2, 5, 10, 10 s; at most 5 attempts in a row. */
        private val BACKOFF_MS = longArrayOf(1000, 2000, 5000, 10_000, 10_000)
        /** An engine that lived this long counts as "up": its next crash is attempt 1 again. */
        private const val STABLE_ENGINE_MS = 30_000L
        /** Pause before the process ends itself: gives ControlProvider time to send its answer. */
        private const val KILL_DELAY_MS = 1500L

        /** The answer to start/set while the process is exiting after an engine hang. */
        const val DYING_MSG = "the process is exiting after an engine hang: repeat the command in 3 s"
        /** The engine hung while the VPN is on: the tun stays open (kill switch), a stop is needed. */
        const val HUNG_MSG = "the engine hung: run stop, then start (traffic is blocked until stop)"

        /**
         * The process is scheduled to end (see dieSoon). A field of the process, not of the
         * service: by then the service is usually destroyed already. ControlProvider uses it
         * to refuse start/set, so that the VPN is not turned on in a process about to die.
         */
        @Volatile var dying = false
            private set

        /** The running service instance (same process), for ControlProvider. */
        @Volatile var instance: ProxyVpnService? = null
            private set

        /** Quoting for shlex (tun2proxy splits the argument string like a POSIX shell). */
        private fun shellQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"
    }

    private val main = Handler(Looper.getMainLooper())
    private val ipExec = Executors.newSingleThreadExecutor()

    // The fields below are used only from the main thread.
    private var tun: ParcelFileDescriptor? = null
    private var worker: Thread? = null
    /** An engine that did not return after stop(): its fd must not be touched (see stopVpn). */
    private var hung: Thread? = null
    /**
     * The tun fd was given up to a hung engine (detachFd) and stayed open. In this process it
     * can no longer be closed safely, and a new engine cannot be started -> the process is
     * "spoiled" until it dies. The flag is never reset: even if the hung thread returns
     * later, nobody will close the fd.
     */
    private var leakedTun = false
    private var engineStartedAt = 0L
    private var proxy: ProxyUrl? = null
    /** The proxy as the operator gave it, if it is given by name (see recheckAddress); else null. */
    private var proxyByName: ProxyUrl? = null
    private var recheckRunning = false
    private var lastAddressRestartAt = 0L
    private var crashCount = 0
    private var restartPending = false
    /**
     * The proxy host name is being resolved (see resolveThenLaunch). resolveSeq is the number
     * of the lookup: an answer or a timeout with an older number is ignored.
     */
    private var resolving = false
    private var resolveSeq = 0
    private var resolveTimeout: Runnable? = null
    private var lastStartId = 0
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var netWatchSince = 0L

    /**
     * The number of the IP check. It grows each time a check is scheduled or started; a
     * result is applied only if its number is the latest. So the answer of an old check
     * (from before a network change or a restart) does not overwrite the new state.
     */
    private var checkSeq = 0
    @Volatile private var latestSeq = 0
    /** Who waits for the result of the next check (the ip command). */
    private val ipWaiters = mutableListOf<(Result<IpCheck.Result>?) -> Unit>()

    private val ipCheckRunnable = Runnable { startIpCheck() }
    private val restartRunnable = Runnable {
        restartPending = false
        // Never a second attempt next to a running one: a second run() returns -1 at once and
        // its callback would make us lose track of the engine that is really running.
        if (!resolving && worker?.isAlive != true) startEngine()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // After startForegroundService() there are ~5 s to call startForeground(), or the app crashes.
        goForeground()
        // intent == null: the system restarted us after the process died (START_STICKY).
        // Come up only if the operator did not turn the VPN off with stop.
        if (!ConfigStore.isEnabled(this)) {
            stopVpn()
            return START_NOT_STICKY
        }
        // A new "generation": ControlProvider waits for the result of this attempt, not an old one.
        VpnState.beginAttempt()
        // The process is spoiled by a hung engine (this includes: stop/remove has just run and
        // the end of the process is already scheduled). A new engine must not be started here.
        if (leakedTun || hung?.isAlive == true || dying) {
            if (dying) {
                stopVpn(State.ERROR, Code.PROCESS_EXITING, DYING_MSG)
            } else {
                stopVpn(State.ERROR, Code.ENGINE_HUNG, HUNG_MSG)
            }
            return START_NOT_STICKY
        }
        val restart = intent?.action == ACTION_RESTART
        if (restart || worker?.isAlive != true) {
            crashCount = 0 // an explicit command: the crash counter starts from zero
            cancelPending()
            if (!stopEngine()) {
                // stopVpn gives the tun up to the hung engine (leakTun) and does NOT kill the
                // process: enabled=true, so blocking traffic (kill switch) matters more.
                // The way out is the stop command.
                stopVpn(State.ERROR, Code.ENGINE_HUNG, HUNG_MSG)
                return START_NOT_STICKY
            }
            startEngine()
        } else {
            // The engine is already running (a repeated start): just recheck the proxy.
            startIpCheck()
        }
        return START_STICKY
    }

    private fun goForeground(text: String = "VPN is active") {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "VPN", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("ADB Proxy VPN")
            .setContentText(text)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    /**
     * Creates the tun (if there is none yet) and starts the engine. If the proxy is given by
     * name, the name is resolved first (resolveThenLaunch) and the engine gets an IP address.
     */
    private fun startEngine() {
        if (leakedTun || hung?.isAlive == true) {
            // The old run() is still alive (a new one would return -1, "already started") or holds the old tun.
            stopVpn(State.ERROR, Code.ENGINE_HUNG, HUNG_MSG)
            return
        }
        VpnState.set(State.CONNECTING)
        val url = try {
            ConfigStore.loadProxy(this)
        } catch (e: Exception) {
            blockOrStop(Code.PROXY_CORRUPT, ConfigStore.CORRUPT_MSG)
            return
        }
        if (url == null) {
            blockOrStop(Code.NO_PROXY, "no proxy is set: run set first")
            return
        }
        // A second validation: URL parse errors in tun2proxy contain the whole string (with the
        // password) and, after the first run, reach logcat. An invalid URL never goes to the engine.
        val p = try {
            ProxyUrl.parse(url)
        } catch (e: IllegalArgumentException) {
            blockOrStop(Code.INVALID_PROXY_URL, "the saved proxy URL is invalid: ${e.message}")
            return
        }
        val fd = openTun() ?: return
        if (blockedNote) { // the proxy is usable again (a network event retried the Keystore)
            blockedNote = false
            goForeground()
        }
        if (p.hostIsLiteral) launchEngine(fd, p, null) else resolveThenLaunch(p)
    }

    /**
     * The saved proxy cannot be used, so no engine can be started. While the operator wants the
     * VPN on (enabled=true) the phone must not fall back to its direct network: the tun is kept
     * (or opened) with no engine behind it, and traffic goes nowhere until set or stop.
     * This happens after a reboot or a restart of the service (the Keystore lost the key, the
     * file is damaged, an update made a saved URL invalid) and on an engine restart.
     * A new network event tries again (see onNetworkEvent): a Keystore error may be temporary.
     */
    private var blockedNote = false // the notification shows the "blocked" text

    private fun blockOrStop(code: Code, msg: String) {
        if (!ConfigStore.isEnabled(this)) {
            stopVpn(State.ERROR, code, msg)
            return
        }
        openTun() ?: return // no tun can be had: stopVpn has already reported why
        VpnState.set(State.ERROR, code, "$msg; $BLOCKED_MSG")
        // The notification must not say "active" while nothing gets through.
        blockedNote = true
        goForeground("Traffic is blocked: the saved proxy cannot be used")
    }

    /** The tun, opened if it is not open yet. null: it could not be opened, the VPN is stopped. */
    private fun openTun(): ParcelFileDescriptor? {
        tun?.let { return it }
        val fd = try {
            Builder()
                .setSession("ADB Proxy VPN")
                .setMtu(MTU)
                // Addresses of the tun interface itself (private, they overlap with nothing).
                .addAddress("10.111.222.1", 32)
                .addAddress("fd00:6661::1", 128)
                // All IPv4 and all IPv6 go into the tunnel (IPv6 is a must, or it leaks around the VPN).
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                // Any address will do: tun2proxy intercepts every UDP request to port 53 (--dns virtual).
                .addDnsServer("8.8.8.8")
                // Our own app goes around the VPN: otherwise tun2proxy would loop into itself
                // (tun2proxy has no protect() callback).
                .addDisallowedApplication(packageName)
                .establish()
        } catch (e: Exception) {
            stopVpn(State.ERROR, Code.ESTABLISH_FAILED, "establish() failed: ${e.javaClass.simpleName}")
            return null
        }
        if (fd == null) {
            stopVpn(State.NO_CONSENT, Code.NO_CONSENT, "establish() returned null: no VPN consent")
            return null
        }
        tun = fd
        watchNetwork()
        return fd
    }

    /**
     * Resolves the proxy host name here, not in the engine. tun2proxy resolves the name inside
     * run() and cannot be stopped meanwhile: on a mobile network the lookup of a name that
     * does not exist took 12 and 27 s on the test ZTE, and a stop or set in that window ended
     * in "the engine hung". A lookup on our own thread can simply be abandoned.
     * The address is resolved again at every engine start.
     */
    private fun resolveThenLaunch(p: ProxyUrl) {
        cancelResolve()
        val seq = ++resolveSeq
        resolving = true
        val t0 = SystemClock.elapsedRealtime()
        Log.i(TAG, "resolving the proxy host, proxy=${p.masked}")
        val timeout = Runnable {
            if (seq == resolveSeq) onResolveFailed("no answer in ${RESOLVE_TIMEOUT_MS / 1000} s")
        }
        resolveTimeout = timeout
        main.postDelayed(timeout, RESOLVE_TIMEOUT_MS)
        // Our app is excluded from the VPN, so the lookup goes over the real network.
        val started = lookupAsync(p.host, main) { r ->
            if (seq != resolveSeq) return@lookupAsync // cancelled, timed out, or a newer lookup runs
            val fd = tun
            r.onSuccess { addrs ->
                cancelResolve()
                Log.i(TAG, "the proxy host resolved in ${SystemClock.elapsedRealtime() - t0} ms")
                // Every path that closes the tun cancels the lookup first, so fd is not null
                // here. If it ever is, the VPN was stopped: do not bring it back.
                if (fd != null) {
                    launchEngine(fd, p.withAddress(addrs.first()), p)
                } else {
                    Log.w(TAG, "a lookup answer after the tun was closed: ignored")
                }
            }.onFailure { onResolveFailed(it.javaClass.simpleName) }
        }
        if (!started) {
            cancelResolve()
            Log.i(TAG, "the lookup of the proxy host was not started: earlier lookups are still running")
            onAttemptFailed("the proxy host was not looked up ($MAX_LOOKUPS earlier lookups are still running: slow DNS)")
        }
    }

    private fun cancelResolve() {
        resolveTimeout?.let { main.removeCallbacks(it) }
        resolveTimeout = null
        resolveSeq++
        resolving = false
    }

    /** No address for the proxy host: a failed attempt, like an engine crash at start. */
    private fun onResolveFailed(why: String) {
        cancelResolve()
        Log.i(TAG, "the proxy host did not resolve ($why)")
        onAttemptFailed("the proxy host did not resolve ($why)")
    }

    /** Starts the engine. p.host is an IP address here; byName is the proxy before the lookup. */
    private fun launchEngine(fd: ParcelFileDescriptor, p: ProxyUrl, byName: ProxyUrl?) {
        proxy = p // the IP check goes to the same address as the engine
        proxyByName = byName
        Log.i(TAG, "starting tun2proxy, proxy=${p.masked}")
        // Do NOT log the args string: it holds the password.
        // The first token is a program name: clap skips it, like argv[0].
        // --close-fd-on-drop false: we close the tun ourselves (it outlives engine restarts).
        val args = "tun2proxy --tun-fd ${fd.fd} --close-fd-on-drop false " +
            "--proxy ${shellQuote(p.raw)} --dns virtual --verbosity info"

        // run() blocks its thread until it is stopped, so it gets its own thread.
        lateinit var w: Thread
        w = Thread({
            val rc = Tun2proxy.run(args, MTU.toChar())
            DebugHooks.afterEngineRun() // debug: may "hang" (test); release: empty
            Log.i(TAG, "tun2proxy exited, code $rc")
            // worker === w: the callback of an old thread must not touch a new engine.
            main.post { if (worker === w) onEngineDied(rc) }
        }, "tun2proxy")
        worker = w
        engineStartedAt = SystemClock.elapsedRealtime()
        w.start()

        // Only a successful IP check through the proxy sets CONNECTED.
        scheduleIpCheck(FIRST_CHECK_DELAY_MS)
    }

    /**
     * run() returned by itself. This is a crash even if rc == 0 (an argument parse error is
     * lost before the logger starts, and run() returns 0; see README, Device notes).
     * Restart with backoff 1, 2, 5, 10, 10 s; after 5 attempts in a row wait for a network
     * change or a start command. The tun stays open meanwhile (kill switch).
     */
    private fun onEngineDied(rc: Int) {
        worker = null
        cancelIpCheck()
        // Only "lived long enough" resets the counter: a successful IP check goes around the
        // engine (a direct socket to the proxy) and does not prove that the engine is alive.
        if (SystemClock.elapsedRealtime() - engineStartedAt >= STABLE_ENGINE_MS) crashCount = 0
        onAttemptFailed("the engine exited (code $rc)")
    }

    /** An attempt failed (the engine exited, or the proxy host did not resolve): backoff. */
    private fun onAttemptFailed(reason: String) {
        if (crashCount < BACKOFF_MS.size) {
            val delay = BACKOFF_MS[crashCount]
            crashCount++
            VpnState.set(
                State.CONNECTING, Code.ENGINE_RESTARTING,
                "$reason, restart in ${delay / 1000} s, attempt $crashCount/${BACKOFF_MS.size}",
            )
            restartPending = true
            main.postDelayed(restartRunnable, delay)
        } else {
            VpnState.set(
                State.ERROR, Code.ENGINE_CRASHED,
                "${BACKOFF_MS.size} restart attempts in a row failed (last: $reason): waiting for a network change or a start command",
            )
        }
    }

    // ---------- IP check ----------

    /** Schedule a check. The number grows at once: checks already running become stale. */
    private fun scheduleIpCheck(delayMs: Long) {
        main.removeCallbacks(ipCheckRunnable)
        latestSeq = ++checkSeq
        main.postDelayed(ipCheckRunnable, delayMs)
    }

    private fun cancelIpCheck() {
        main.removeCallbacks(ipCheckRunnable)
        latestSeq = ++checkSeq
        flushWaiters(null)
    }

    /** IP check in the background (a network request is not allowed on the main thread). */
    private fun startIpCheck() {
        main.removeCallbacks(ipCheckRunnable)
        val w = worker
        val p = proxy
        if (w == null || !w.isAlive || p == null) {
            flushWaiters(null)
            return
        }
        val seq = ++checkSeq
        latestSeq = seq
        ipExec.execute {
            if (seq != latestSeq) return@execute // a newer check appeared while this one waited in the queue
            val r = runCatching { IpCheck.check(p) }
            main.post { if (worker === w && seq == checkSeq) applyIp(r) }
        }
    }

    /** The result of the (latest) IP check -> the state. Main thread only. */
    private fun applyIp(r: Result<IpCheck.Result>) {
        r.onSuccess {
            VpnState.setIp(it.ip, it.ms)
            VpnState.set(State.CONNECTED)
        }.onFailure {
            val code = IpCheck.code(it)
            VpnState.set(State.ERROR, code, IpCheck.describe(it))
            scheduleIpCheck(RECHECK_MS) // repeat until the proxy works
            if (code == Code.PROXY_UNREACHABLE) recheckAddress()
        }
        flushWaiters(r)
    }

    /**
     * The proxy is given by name and its address does not answer: maybe the name leads to
     * another address now (another network, a changed DNS record). The engine got the address
     * once, at its start, so look the name up again and, if the address we use is no longer
     * among the answers, restart the engine. If it still is, the proxy is simply down.
     */
    private fun recheckAddress() {
        val named = proxyByName ?: return
        val current = proxy?.host ?: return
        val w = worker ?: return
        // One recheck at a time, and one lookup slot always stays free for engine starts.
        if (recheckRunning || lookups.get() >= MAX_LOOKUPS - 1) return
        recheckRunning = lookupAsync(named.host, main) { r ->
            recheckRunning = false
            if (worker !== w) return@lookupAsync // the engine was restarted or stopped meanwhile
            // The proxy answers again: nothing to repair.
            if (VpnState.current.code != Code.PROXY_UNREACHABLE) return@lookupAsync
            val addrs = r.getOrNull() ?: return@lookupAsync
            if (addrs.any { named.withAddress(it).host == current }) return@lookupAsync
            // A name with a rotating set of addresses must not restart the engine every 30 s.
            val now = SystemClock.elapsedRealtime()
            if (lastAddressRestartAt != 0L && now - lastAddressRestartAt < ADDRESS_RESTART_MIN_MS) return@lookupAsync
            lastAddressRestartAt = now
            Log.i(TAG, "the proxy host has another address now: restarting the engine")
            crashCount = 0
            cancelPending()
            if (stopEngine()) startEngine() else stopVpn(State.ERROR, Code.ENGINE_HUNG, HUNG_MSG)
        }
    }

    private fun flushWaiters(r: Result<IpCheck.Result>?) {
        val ws = ipWaiters.toList()
        ipWaiters.clear()
        ws.forEach { it(r) }
    }

    /**
     * The ip command while the VPN is running: start the service's own check and wait for its
     * result. null means the engine is not running (the caller checks the IP itself) or a timeout.
     */
    fun checkIpFromControl(timeoutMs: Long): Result<IpCheck.Result>? {
        val done = CountDownLatch(1)
        var res: Result<IpCheck.Result>? = null
        main.post {
            ipWaiters += { r -> res = r; done.countDown() }
            startIpCheck()
        }
        done.await(timeoutMs, TimeUnit.MILLISECONDS)
        return res
    }

    // ---------- Network changes ----------

    /**
     * Watch the physical networks (Wi-Fi, mobile): any network with internet, except a VPN.
     * On a network change the tun and the engine are left alone: new connections to the proxy
     * use the new network by themselves (our app is excluded from the VPN). We only recheck
     * the IP, and if the engine has used up its attempts, we start it again.
     *
     * Why not registerDefaultNetworkCallback: on the test ZTE (Android 15), for an app excluded
     * from the VPN, it sent events only at registration and reported neither Wi-Fi/LTE switches
     * nor airplane mode. A LISTEN request with NOT_VPN sends events for every network.
     */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post { onNetworkEvent("network available") }
            }
            override fun onLost(network: Network) {
                main.post { onNetworkEvent("network lost") }
            }
        }
        // Right after registration onAvailable arrives for networks that already exist: not a change.
        netWatchSince = SystemClock.elapsedRealtime()
        cm.registerNetworkCallback(request, cb)
        netCallback = cb
    }

    private fun onNetworkEvent(what: String) {
        if (netCallback == null) return // the VPN is already stopped
        if (SystemClock.elapsedRealtime() - netWatchSince < 2000) return
        Log.i(TAG, "$what: rechecking the proxy")
        when {
            // Several events in a row (Wi-Fi lost, LTE available) are merged into one check;
            // a check running now (over the old network) becomes stale.
            worker?.isAlive == true -> scheduleIpCheck(NET_CHANGE_CHECK_MS)
            resolving -> Unit // an attempt is in progress; if it fails, backoff retries it
            // The engine thread has ended but its onEngineDied is still in the queue: that
            // call starts the backoff. Starting an attempt here would run next to it.
            worker != null -> Unit
            !restartPending && tun != null -> { // attempts are used up: a new network is a new chance
                crashCount = 0
                startEngine()
            }
        }
    }

    // ---------- Stopping ----------

    private fun cancelPending() {
        cancelIpCheck()
        main.removeCallbacks(restartRunnable)
        restartPending = false
        cancelResolve()
    }

    /**
     * Stops the engine and waits for run() to return. Does NOT close the tun.
     * false means the engine did not return within STOP_TIMEOUT_MS: it is remembered in hung,
     * a new one must not be started (run() would return -1), and its fd must not be closed
     * (see leakTun).
     */
    private fun stopEngine(): Boolean {
        val w = worker ?: return hung?.isAlive != true
        worker = null // from now on the callbacks of this thread are ignored
        val deadline = SystemClock.elapsedRealtime() + STOP_TIMEOUT_MS
        while (w.isAlive && SystemClock.elapsedRealtime() < deadline) {
            // Repeat stop(): if run() has only just started, the first stop() may arrive
            // before the engine has registered itself, and get lost.
            Tun2proxy.stop()
            w.join(200)
        }
        if (w.isAlive) {
            Log.e(TAG, "tun2proxy did not stop within $STOP_TIMEOUT_MS ms")
            hung = w
            return false
        }
        return true
    }

    /** A full stop: engine + tun + state + service. Main thread only. */
    private fun stopVpn(finalState: State = State.STOPPED, code: Code? = null, error: String? = null) {
        cancelPending()
        netCallback?.let {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)
        }
        netCallback = null
        if (stopEngine()) {
            tun?.close()
        } else {
            leakTun()
        }
        tun = null
        VpnState.set(finalState, code, error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        // stopSelf(id) does not stop the service if a newer start command has already arrived
        // after this id (for example set right after stop); otherwise that command would be lost.
        stopSelf(lastStartId)
        // The VPN is being turned off (stop/remove/onRevoke), but a hung engine holds the tun:
        // without ending the process the phone would stay without network. With enabled=true we
        // do not kill: a tun without a reader is exactly the kill switch; the operator sees
        // HUNG_MSG and runs stop. leakedTun is never reset, so stop works even if the hung
        // thread has already returned.
        if (leakedTun && !ConfigStore.isEnabled(this)) dieSoon("the engine hung with the tun open")
    }

    /**
     * The engine did not return after stop() and still reads and writes the tun fd. close()
     * would hand the fd number to the next opened file or tun, and simply dropping the
     * ParcelFileDescriptor is not an option: the garbage collector would close it. detachFd():
     * the object lets go of the fd, and the fd stays open in the engine. While it is open,
     * the tun lives and the phone's traffic goes nowhere; an fd held by a native thread can be
     * closed only by ending the process (see dieSoon).
     */
    private fun leakTun() {
        if (tun != null) leakedTun = true
        tun?.detachFd()
        tun = null
    }

    /**
     * End the process after KILL_DELAY_MS: the kernel closes every fd and the tun disappears.
     * Runs once. The system does not restart the service afterwards: by then it is stopped
     * (stopSelf), and on the test ZTE even a running START_STICKY service was not restarted
     * after killProcess.
     */
    private fun dieSoon(why: String) {
        if (dying) return
        dying = true
        Log.e(TAG, "$why: ending the process to close the tun")
        main.postDelayed({ Process.killProcess(Process.myPid()) }, KILL_DELAY_MS)
    }

    /**
     * A stop requested by ControlProvider (a binder thread): forward it to the main thread
     * and wait, so that the answer already carries the final state.
     */
    fun stopFromControl() {
        val done = CountDownLatch(1)
        main.post {
            try { stopVpn() } finally { done.countDown() }
        }
        done.await(STOP_TIMEOUT_MS + 2000, TimeUnit.MILLISECONDS)
    }

    /**
     * The system revoked the VPN: the user turned it off in Settings, or another VPN app took
     * its place. enabled = false: after a reboot we do not bring the VPN back against the
     * decision of the user or the system, and we do not fight another VPN. Use start to turn
     * it on again.
     */
    override fun onRevoke() {
        Log.w(TAG, "the VPN was revoked by the system")
        ConfigStore.setEnabled(this, false)
        stopVpn(State.REVOKED, Code.VPN_REVOKED, "the VPN was revoked by the system (Settings or another VPN app)")
    }

    override fun onDestroy() {
        if (worker != null || tun != null) stopVpn()
        ipExec.shutdownNow()
        if (instance === this) instance = null
        super.onDestroy()
    }
}
