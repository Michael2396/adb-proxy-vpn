package com.github.shadowsocks.bg

/**
 * JNI-мост к libtun2proxy.so.
 *
 * Пакет и имя класса обязаны быть именно такими: Rust экспортирует функции
 * Java_com_github_shadowsocks_bg_Tun2proxy_run / _stop, и JVM ищет нативную
 * реализацию по полному имени класса + метода.
 * Rust-функции принимают JClass (а не объект), значит методы статические:
 * object + @JvmStatic.
 */
object Tun2proxy {
    init {
        System.loadLibrary("tun2proxy") // загрузит lib/arm64-v8a/libtun2proxy.so из APK
    }

    /** Блокирует поток до остановки. 0 — нормальный выход, <0 — ошибка (-1: уже запущен). */
    @JvmStatic
    external fun run(cliArgs: String, tunMtu: Char): Int

    /** Просит работающий run() завершиться. */
    @JvmStatic
    external fun stop(): Int
}
