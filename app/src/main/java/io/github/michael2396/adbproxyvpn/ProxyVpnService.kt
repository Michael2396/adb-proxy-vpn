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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * VPN-сервис: создаёт tun-интерфейс (виртуальную сетевую карту), через который
 * Android отдаёт нам весь трафик телефона, и передаёт его дескриптор в tun2proxy.
 * tun2proxy читает IP-пакеты из tun и отправляет соединения в прокси.
 *
 * Потоки. Все переходы (старт, стоп, перезапуск, результаты проверки IP) выполняются ТОЛЬКО
 * в главном потоке. Команды из ControlProvider (binder-поток) пересылаются туда через main.post.
 *
 * Kill switch. tun открыт всё время, пока VPN включён, — и между перезапусками движка тоже.
 * Пока движок лежит, пакеты из tun никто не читает: трафик телефона пропадает, но НЕ уходит
 * напрямую мимо прокси. tun закрывается в stopVpn(): по stop/remove/onRevoke и при ошибках,
 * после которых движок запустить нельзя (прокси не расшифровать, establish() упал).
 * Границы: если процесс убит (обновление APK, нехватка памяти, force-stop), tun закрывает
 * ядро и до перезапуска сервиса трафик идёт напрямую. Это не системный «Always-on VPN».
 *
 * Выключение (stop/remove/onRevoke -> enabled=false) обязано вернуть телефону прямую сеть:
 * пока открыт хоть один fd tun, интерфейс жив и маршруты ведут в него. Если движок завис
 * и держит fd, процесс завершает себя (dieSoon) — ядро закроет все его fd, tun исчезнет.
 * Если движок завис, а VPN должен работать (enabled=true), процесс НЕ завершается: состояние
 * ERROR (HUNG_MSG), tun остаётся открытым, трафик заблокирован до команды stop.
 */
class ProxyVpnService : VpnService() {

    companion object {
        const val TAG = "AdbProxyVpn"
        /** Перезапустить движок (после set — с новой прокси), даже если он уже работает. */
        const val ACTION_RESTART = "io.github.michael2396.adbproxyvpn.RESTART"
        private const val CHANNEL_ID = "vpn"
        private const val NOTIF_ID = 1
        private const val MTU = 1500
        /** Через сколько после старта движка проверять IP. */
        private const val FIRST_CHECK_DELAY_MS = 1000L
        /** Повтор проверки IP, пока прокси не отвечает. */
        private const val RECHECK_MS = 30_000L
        /** Проверка IP после смены сети (даём сети «устояться»). */
        private const val NET_CHANGE_CHECK_MS = 3000L
        /** Сколько ждём выхода run() после stop(). */
        const val STOP_TIMEOUT_MS = 5000L
        /** Задержки перезапуска движка после падения: 1, 2, 5, 10, 10 с — максимум 5 попыток подряд. */
        private val BACKOFF_MS = longArrayOf(1000, 2000, 5000, 10_000, 10_000)
        /** Движок, проживший столько, считается «поднявшимся»: следующее падение — снова попытка 1. */
        private const val STABLE_ENGINE_MS = 30_000L
        /** Пауза перед самоубийством процесса: ControlProvider успевает отправить ответ. */
        private const val KILL_DELAY_MS = 1500L

        /** Ответ на start/set, пока процесс завершается после зависания движка. */
        const val DYING_MSG = "процесс завершается после зависания движка: повторите команду через 3 с"
        /** Движок завис при включённом VPN: tun остаётся открытым (kill switch), нужен stop. */
        const val HUNG_MSG = "движок завис: выполните stop, затем start (до stop трафик заблокирован)"

        /**
         * Запланировано завершение процесса (см. dieSoon). Поле процесса, а не сервиса:
         * сервис к этому моменту обычно уже уничтожен. ControlProvider по нему отказывает
         * в start/set, чтобы не включить VPN в процессе, который вот-вот умрёт.
         */
        @Volatile var dying = false
            private set

        /** Работающий экземпляр сервиса (тот же процесс) — для ControlProvider. */
        @Volatile var instance: ProxyVpnService? = null
            private set

        /** Кавычки для shlex (tun2proxy делит строку аргументов как POSIX-shell). */
        private fun shellQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"
    }

    private val main = Handler(Looper.getMainLooper())
    private val ipExec = Executors.newSingleThreadExecutor()

    // Поля ниже — только из главного потока.
    private var tun: ParcelFileDescriptor? = null
    private var worker: Thread? = null
    /** Движок, не вышедший после stop(): его fd трогать нельзя (см. stopVpn). */
    private var hung: Thread? = null
    /**
     * fd tun отдан зависшему движку (detachFd) и остался открытым. В этом процессе его уже
     * не закрыть безопасно, и новый движок не запустить -> процесс «испорчен» до своей гибели.
     * Флаг не сбрасывается: даже если зависший поток позже выйдет, fd никто не закроет.
     */
    private var leakedTun = false
    private var engineStartedAt = 0L
    private var proxy: ProxyUrl? = null
    private var crashCount = 0
    private var restartPending = false
    private var lastStartId = 0
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var netWatchSince = 0L

    /**
     * Номер проверки IP. Увеличивается при каждом планировании/запуске проверки;
     * результат применяется, только если его номер — последний. Так ответ старой проверки
     * (до смены сети, до перезапуска) не перезапишет новое состояние.
     */
    private var checkSeq = 0
    @Volatile private var latestSeq = 0
    /** Кто ждёт результата ближайшей проверки (команда ip). */
    private val ipWaiters = mutableListOf<(Result<IpCheck.Result>?) -> Unit>()

    private val ipCheckRunnable = Runnable { startIpCheck() }
    private val restartRunnable = Runnable { restartPending = false; startEngine() }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // После startForegroundService() есть ~5 с на startForeground(), иначе краш.
        goForeground()
        // intent == null — перезапуск системой после гибели процесса (START_STICKY).
        // Поднимаемся, только если пользователь не выключал VPN командой stop.
        if (!ConfigStore.isEnabled(this)) {
            stopVpn()
            return START_NOT_STICKY
        }
        // Новое «поколение»: ControlProvider ждёт результат именно этой попытки, а не старый.
        VpnState.beginAttempt()
        // Процесс испорчен зависшим движком (в том числе: только что был stop/remove и уже
        // запланировано завершение процесса). Запускать здесь новый движок нельзя.
        if (leakedTun || hung?.isAlive == true || dying) {
            stopVpn(State.ERROR, if (dying) DYING_MSG else HUNG_MSG)
            return START_NOT_STICKY
        }
        val restart = intent?.action == ACTION_RESTART
        if (restart || worker?.isAlive != true) {
            crashCount = 0 // явная команда — счётчик падений с нуля
            cancelPending()
            if (!stopEngine()) {
                // stopVpn отдаст tun зависшему движку (leakTun) и НЕ убьёт процесс: enabled=true,
                // значит, блокировка трафика (kill switch) важнее. Выход — команда stop.
                stopVpn(State.ERROR, HUNG_MSG)
                return START_NOT_STICKY
            }
            startEngine()
        } else {
            // Движок уже работает (start повторно) — просто перепроверим прокси.
            startIpCheck()
        }
        return START_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "VPN", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("ADB Proxy VPN")
            .setContentText("VPN активен")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    /** Создаёт tun (если его ещё нет) и запускает движок. */
    private fun startEngine() {
        if (leakedTun || hung?.isAlive == true) {
            // Старый run() ещё жив (новый вернул бы -1, "already started") или держит старый tun.
            stopVpn(State.ERROR, HUNG_MSG)
            return
        }
        VpnState.set(State.CONNECTING)
        val url = try {
            ConfigStore.loadProxy(this)
        } catch (e: Exception) {
            stopVpn(State.ERROR, ConfigStore.CORRUPT_MSG)
            return
        }
        if (url == null) {
            stopVpn(State.ERROR, "прокси не задана: используйте команду set")
            return
        }
        // Повторная проверка: в tun2proxy ошибки разбора URL содержат всю строку (с паролем)
        // и после первого запуска попадают в logcat. Невалидное в движок не отдаём.
        val p = try {
            ProxyUrl.parse(url)
        } catch (e: IllegalArgumentException) {
            stopVpn(State.ERROR, "сохранённая прокси невалидна: ${e.message}")
            return
        }
        proxy = p

        val fd = tun ?: try {
            Builder()
                .setSession("ADB Proxy VPN")
                .setMtu(MTU)
                // Адреса самого tun-интерфейса (частные, ни с чем не пересекаются).
                .addAddress("10.111.222.1", 32)
                .addAddress("fd00:6661::1", 128)
                // Весь IPv4 и весь IPv6 — в туннель (IPv6 обязательно, иначе утечка мимо VPN).
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                // Любой адрес: tun2proxy перехватывает все UDP-запросы на порт 53 (--dns virtual).
                .addDnsServer("8.8.8.8")
                // Своё приложение — мимо VPN: иначе tun2proxy заворачивал бы сам себя в петлю
                // (в tun2proxy нет колбэка protect()).
                .addDisallowedApplication(packageName)
                .establish()
        } catch (e: Exception) {
            stopVpn(State.ERROR, "establish(): ${e.javaClass.simpleName}")
            return
        }
        if (fd == null) {
            stopVpn(State.NO_CONSENT, "establish() вернул null: нет согласия на VPN")
            return
        }
        if (tun == null) {
            tun = fd
            watchNetwork()
        }

        Log.i(TAG, "Запуск tun2proxy, proxy=${p.masked}")
        // Строку args НЕ логировать: в ней пароль.
        // Первый токен — имя программы: clap его пропускает, как argv[0].
        // --close-fd-on-drop false: tun закрываем сами (он переживает перезапуски движка).
        val args = "tun2proxy --tun-fd ${fd.fd} --close-fd-on-drop false " +
            "--proxy ${shellQuote(p.raw)} --dns virtual --verbosity info"

        // run() блокирует поток до остановки, поэтому — отдельный поток.
        lateinit var w: Thread
        w = Thread({
            val rc = Tun2proxy.run(args, MTU.toChar())
            DebugHooks.afterEngineRun() // debug: может «зависнуть» (тест); release: пусто
            Log.i(TAG, "tun2proxy завершился, код $rc")
            // worker === w: колбэк старого потока не должен трогать новый движок.
            main.post { if (worker === w) onEngineDied(rc) }
        }, "tun2proxy")
        worker = w
        engineStartedAt = SystemClock.elapsedRealtime()
        w.start()

        // CONNECTED выставит только успешная проверка IP через прокси.
        scheduleIpCheck(FIRST_CHECK_DELAY_MS)
    }

    /**
     * run() вышел сам. Это падение, даже если rc == 0 (ошибка разбора аргументов
     * теряется до запуска логгера, а run() возвращает 0 — см. README, Device notes).
     * Перезапуск с backoff 1, 2, 5, 10, 10 с; после 5 попыток подряд — ждём смены сети или start.
     * tun при этом остаётся открытым (kill switch).
     */
    private fun onEngineDied(rc: Int) {
        worker = null
        cancelIpCheck()
        // Счётчик сбрасывает только «прожил долго»: успешная проверка IP идёт мимо движка
        // (прямой сокет к прокси) и не доказывает, что движок жив.
        if (SystemClock.elapsedRealtime() - engineStartedAt >= STABLE_ENGINE_MS) crashCount = 0
        if (crashCount < BACKOFF_MS.size) {
            val delay = BACKOFF_MS[crashCount]
            crashCount++
            VpnState.set(
                State.CONNECTING,
                "движок завершился (код $rc), перезапуск через ${delay / 1000} с, попытка $crashCount/${BACKOFF_MS.size}",
            )
            restartPending = true
            main.postDelayed(restartRunnable, delay)
        } else {
            VpnState.set(
                State.ERROR,
                "движок падал ${BACKOFF_MS.size} раз подряд (код $rc); ждём смены сети или команду start",
            )
        }
    }

    // ---------- Проверка IP ----------

    /** Запланировать проверку. Номер растёт сразу: уже идущие проверки станут устаревшими. */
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

    /** Проверка IP в фоне (сетевой запрос нельзя делать в главном потоке). */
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
            if (seq != latestSeq) return@execute // пока ждала в очереди, появилась новее
            val r = runCatching { IpCheck.check(p) }
            main.post { if (worker === w && seq == checkSeq) applyIp(r) }
        }
    }

    /** Результат (последней) проверки IP -> состояние. Только главный поток. */
    private fun applyIp(r: Result<IpCheck.Result>) {
        r.onSuccess {
            VpnState.setIp(it.ip, it.ms)
            VpnState.set(State.CONNECTED)
        }.onFailure {
            VpnState.set(State.ERROR, IpCheck.describe(it))
            scheduleIpCheck(RECHECK_MS) // повторяем, пока прокси не заработает
        }
        flushWaiters(r)
    }

    private fun flushWaiters(r: Result<IpCheck.Result>?) {
        val ws = ipWaiters.toList()
        ipWaiters.clear()
        ws.forEach { it(r) }
    }

    /**
     * Команда ip при работающем VPN: запускаем проверку самого сервиса и ждём её результат.
     * null — движок не работает (вызывающий проверит IP сам) или таймаут.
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

    // ---------- Смена сети ----------

    /**
     * Следим за физическими сетями (Wi-Fi, мобильная): любая сеть с интернетом, кроме VPN.
     * При смене сети tun и движок не трогаем: новые соединения к прокси сами пойдут
     * через новую сеть (наше приложение исключено из VPN). Только перепроверяем IP,
     * а если движок исчерпал попытки — запускаем его снова.
     *
     * Почему не registerDefaultNetworkCallback: на тестовом ZTE (Android 15) для приложения,
     * исключённого из VPN, он прислал события только при регистрации, а смены Wi-Fi/LTE
     * и режима полёта не сообщал. LISTEN-запрос NOT_VPN присылает события по каждой сети.
     */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post { onNetworkEvent("сеть появилась") }
            }
            override fun onLost(network: Network) {
                main.post { onNetworkEvent("сеть пропала") }
            }
        }
        // Сразу после регистрации приходят onAvailable по уже существующим сетям — это не смена.
        netWatchSince = SystemClock.elapsedRealtime()
        cm.registerNetworkCallback(request, cb)
        netCallback = cb
    }

    private fun onNetworkEvent(what: String) {
        if (netCallback == null) return // VPN уже остановлен
        if (SystemClock.elapsedRealtime() - netWatchSince < 2000) return
        Log.i(TAG, "$what — перепроверим прокси")
        when {
            // Несколько событий подряд (Wi-Fi пропал, LTE появился) склеиваются в одну проверку;
            // идущая сейчас проверка (по старой сети) становится устаревшей.
            worker?.isAlive == true -> scheduleIpCheck(NET_CHANGE_CHECK_MS)
            !restartPending && tun != null -> { // попытки исчерпаны — новая сеть, новый шанс
                crashCount = 0
                startEngine()
            }
        }
    }

    // ---------- Остановка ----------

    private fun cancelPending() {
        cancelIpCheck()
        main.removeCallbacks(restartRunnable)
        restartPending = false
    }

    /**
     * Останавливает движок и ждёт выхода run(). tun НЕ закрывает.
     * false — движок не вышел за STOP_TIMEOUT_MS: он запоминается в hung,
     * новый запускать нельзя (run() вернёт -1), а его fd нельзя закрывать (см. leakTun).
     */
    private fun stopEngine(): Boolean {
        val w = worker ?: return hung?.isAlive != true
        worker = null // с этого момента колбэки этого потока игнорируются
        val deadline = SystemClock.elapsedRealtime() + STOP_TIMEOUT_MS
        while (w.isAlive && SystemClock.elapsedRealtime() < deadline) {
            // Повторяем stop(): если run() только стартовал, первый stop() мог прийти
            // раньше, чем движок зарегистрировался, и потеряться.
            Tun2proxy.stop()
            w.join(200)
        }
        if (w.isAlive) {
            Log.e(TAG, "tun2proxy не остановился за $STOP_TIMEOUT_MS мс")
            hung = w
            return false
        }
        return true
    }

    /** Полная остановка: движок + tun + состояние + сервис. Только главный поток. */
    private fun stopVpn(finalState: State = State.STOPPED, error: String? = null) {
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
        VpnState.set(finalState, error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        // stopSelf(id) не остановит сервис, если после этого id уже пришла новая команда
        // старта (например, set сразу после stop) — иначе она бы потерялась.
        stopSelf(lastStartId)
        // VPN выключают (stop/remove/onRevoke), а tun держит зависший движок: без завершения
        // процесса телефон остался бы без сети. При enabled=true не убиваем: tun без читателя —
        // это и есть kill switch; оператор увидит HUNG_MSG и выполнит stop.
        // leakedTun не сбрасывается, поэтому stop сработает, даже если зависший поток уже вышел.
        if (leakedTun && !ConfigStore.isEnabled(this)) dieSoon("движок завис с открытым tun")
    }

    /**
     * Движок не вышел после stop() и всё ещё читает/пишет fd tun. close() отдал бы номер fd
     * следующему открытому файлу/tun, а просто бросить ParcelFileDescriptor нельзя — его
     * закроет сборщик мусора. detachFd(): объект отпускает fd, fd остаётся открытым у движка.
     * Пока он открыт, tun жив и трафик телефона уходит в никуда; закрыть fd, который держит
     * нативный поток, можно только завершением процесса (см. dieSoon).
     */
    private fun leakTun() {
        if (tun != null) leakedTun = true
        tun?.detachFd()
        tun = null
    }

    /**
     * Завершить процесс через KILL_DELAY_MS: ядро закроет все fd, tun исчезнет. Один раз.
     * Система сервис после этого не перезапускает: к этому моменту он остановлен (stopSelf),
     * а на тестовом ZTE после killProcess не перезапускался и запущенный START_STICKY-сервис.
     */
    private fun dieSoon(why: String) {
        if (dying) return
        dying = true
        Log.e(TAG, "$why: завершаем процесс, чтобы закрыть tun")
        main.postDelayed({ Process.killProcess(Process.myPid()) }, KILL_DELAY_MS)
    }

    /**
     * Остановка по команде stop из ControlProvider (binder-поток):
     * пересылаем в главный поток и ждём, чтобы ответить уже итоговым состоянием.
     */
    fun stopFromControl() {
        val done = CountDownLatch(1)
        main.post {
            try { stopVpn() } finally { done.countDown() }
        }
        done.await(STOP_TIMEOUT_MS + 2000, TimeUnit.MILLISECONDS)
    }

    /**
     * Система отозвала VPN: пользователь выключил его в настройках или другое
     * VPN-приложение заняло место. enabled = false — после перезагрузки не воскрешаем VPN
     * вопреки решению пользователя/системы и не воюем с другим VPN. Вернуть — командой start.
     */
    override fun onRevoke() {
        Log.w(TAG, "VPN отозван системой")
        ConfigStore.setEnabled(this, false)
        stopVpn(State.REVOKED, "VPN отозван системой (настройки или другое VPN-приложение)")
    }

    override fun onDestroy() {
        if (worker != null || tun != null) stopVpn()
        ipExec.shutdownNow()
        if (instance === this) instance = null
        super.onDestroy()
    }
}
