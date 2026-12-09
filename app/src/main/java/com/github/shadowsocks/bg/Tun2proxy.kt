package com.github.shadowsocks.bg

/**
 * JNI bridge to libtun2proxy.so.
 *
 * The package and class name must be exactly these: Rust exports the functions
 * Java_com_github_shadowsocks_bg_Tun2proxy_run / _stop, and the JVM looks for the native
 * implementation by the full class name + method name.
 * The Rust functions take JClass (not an object), so the methods are static:
 * object + @JvmStatic.
 */
object Tun2proxy {
    init {
        System.loadLibrary("tun2proxy") // loads lib/arm64-v8a/libtun2proxy.so from the APK
    }

    /** Blocks the thread until stopped. 0 - normal exit, <0 - error (-1: already running). */
    @JvmStatic
    external fun run(cliArgs: String, tunMtu: Char): Int

    /** Asks the running run() to finish. */
    @JvmStatic
    external fun stop(): Int
}
