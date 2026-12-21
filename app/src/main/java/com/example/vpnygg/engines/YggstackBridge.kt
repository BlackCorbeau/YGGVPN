package com.example.vpnygg.engines

import com.example.vpnygg.data.YggConfig
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

data class YggstackInfo(
    val address: String?,
    val publicKey: String?,
)

/**
 * Bridge to the bundled Yggstack gomobile AAR.
 *
 * IMPORTANT: this class must only be instantiated inside the dedicated `:ygg`
 * process. Yggstack and Mihomo each embed a complete Go runtime; keeping them
 * in one process corrupts the TLS `g` pointer and signal handlers and ends in
 * `fatal error: unknown caller pc`. The main process talks to this bridge
 * through [com.example.vpnygg.yggproc.IYggService] via [YggstackClient].
 *
 * The native classes are resolved reflectively so a build without the AAR
 * degrades with a clear diagnostic instead of failing to load.
 *
 * The native core owns the Yggdrasil transport and the loopback SOCKS5
 * listener. Our PortForwardManager then dials that SOCKS5 endpoint, so the
 * overlay sockets are created inside the native core and never enter
 * Mihomo's TUN.
 */
class YggstackBridge {
    private val started = AtomicBoolean(false)
    // Written by start/stop and read by monitor methods on other binder
    // threads, so the references must be volatile.
    @Volatile
    private var instance: Any? = null
    @Volatile
    private var engineClass: Class<*>? = null
    @Volatile
    private var protector: ((Int) -> Boolean)? = null

    val availabilityError: String by lazy {
        try {
            Class.forName(MOBILE_CLASS)
            ""
        } catch (_: Throwable) {
            "Ядро Yggstack не встроено в этот APK. Добавьте app/libs/yggstack.aar " +
                "и пересоберите приложение."
        }
    }

    /**
     * Installs the AT-014 hook used by the patched Yggdrasil core for every
     * outbound peer transport socket. The callback must call
     * `VpnService.protect(fd)` while the TUN is active and may return true
     * before the TUN exists (initial peer connections are established over the
     * base network before Mihomo attaches the interface).
     */
    @Synchronized
    fun setProtectCallback(callback: ((Int) -> Boolean)?) {
        protector = callback
        val engine = instance ?: return
        runCatching { applyProtectCallback(engine) }
    }

    val isAvailable: Boolean get() = availabilityError.isEmpty()

    fun isRunning(): Boolean {
        val value = instance ?: return false
        return try {
            value.javaClass.getMethod("isRunning").invoke(value) as? Boolean ?: started.get()
        } catch (_: Throwable) {
            started.get()
        }
    }

    fun getPeersJson(): String {
        val value = instance ?: return "[]"
        return runCatching { value.javaClass.getMethod("getPeersJSON").invoke(value) as? String ?: "[]" }
            .getOrDefault("[]")
    }

    /**
     * Yggdrasil keeps an exponentially growing backoff between peer dials.
     * After a network switch that can leave the overlay without peers for
     * minutes even though the native engine is technically "running".
     * The bundled core exposes retryPeersNow(); call it to reset that backoff
     * immediately instead of waiting for the internal timer.
     */
    @Synchronized
    fun retryPeersNow(): Boolean {
        val engine = instance ?: return false
        return runCatching {
            engine.javaClass.getMethod("retryPeersNow").invoke(engine)
            true
        }.getOrDefault(false)
    }

    fun start(config: YggConfig, privateKeyHex: String): Result<YggstackInfo> {
        val nativeConfig = runCatching { YggNativeConfig.build(config, privateKeyHex) }
            .getOrElse { return Result.failure(IllegalStateException(it.message, it)) }
        return startNative(
            nativeConfigJson = nativeConfig,
            socks = YggNativeConfig.socksAddress(config),
            http = YggNativeConfig.httpAddress(config),
            dns = YggNativeConfig.dnsServer(config),
        )
    }

    /**
     * Starts the native engine from an already serialized config. Used by the
     * `:ygg` service, which receives the document from the main process.
     */
    @Synchronized
    fun startNative(
        nativeConfigJson: String,
        socks: String,
        http: String,
        dns: String,
    ): Result<YggstackInfo> {
        if (!isAvailable) return Result.failure(IllegalStateException(availabilityError))
        if (nativeConfigJson.isBlank()) {
            return Result.failure(IllegalStateException("Пустая конфигурация Yggstack"))
        }
        if (started.get()) stop()
        return try {
            val mobileClass = Class.forName(MOBILE_CLASS)
            val newYggstack = mobileClass.getMethod("newYggstack")
            val engine = newYggstack.invoke(null)
                ?: return Result.failure(IllegalStateException("Yggstack вернул пустой экземпляр"))
            instance = engine
            engineClass = engine.javaClass
            invokeQuietly(engine, "setLogLevel", arrayOf(String::class.java), arrayOf("info"))
            applyProtectCallback(engine)
            invoke(engine, "loadConfigJSON", arrayOf(String::class.java), arrayOf(nativeConfigJson))
            invoke(
                engine,
                "start",
                arrayOf(String::class.java, String::class.java, String::class.java),
                arrayOf(socks, http, dns),
            )
            started.set(true)
            val address = readString(engine, "getAddress")
            val publicKey = readString(engine, "getPublicKey")
            Result.success(YggstackInfo(address, publicKey))
        } catch (e: Throwable) {
            runCatching { stop() }
            Result.failure(IllegalStateException(friendlyError(e), e))
        }
    }

    @Synchronized
    fun stop() {
        val engine = instance ?: return
        // Prevent a second native stop/release from a concurrent service
        // teardown path: that race is what crashes the Go runtime.
        instance = null
        engineClass = null
        started.set(false)
        runCatching { engine.javaClass.getMethod("clearProtectCallback").invoke(engine) }
        runCatching { engine.javaClass.getMethod("stop").invoke(engine) }
        runCatching { engine.javaClass.getMethod("release").invoke(engine) }
    }

    private fun applyProtectCallback(engine: Any) {
        val callback = protector
        val iface = runCatching {
            Class.forName(PROTECT_CALLBACK_CLASS)
        }.getOrNull() ?: return
        val method = runCatching {
            engine.javaClass.getMethod("setProtectCallback", iface)
        }.getOrNull()
        if (callback == null || method == null) {
            runCatching { engine.javaClass.getMethod("clearProtectCallback").invoke(engine) }
            return
        }
        val proxy = java.lang.reflect.Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface),
        ) { _, invoked, args ->
            when (invoked.name) {
                "protect" -> callback((args?.firstOrNull() as? Number)?.toInt() ?: -1)
                "equals" -> engine === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(engine)
                "toString" -> "VPNYGG Yggstack protect callback"
                else -> null
            }
        }
        method.invoke(engine, proxy)
    }

    private fun readString(engine: Any, methodName: String): String? =
        runCatching { engineClass?.getMethod(methodName)?.invoke(engine) as? String }.getOrNull()

    private fun invoke(
        engine: Any,
        name: String,
        parameterTypes: Array<Class<*>>,
        arguments: Array<Any?>,
    ) {
        val method: Method = engine.javaClass.getMethod(name, *parameterTypes)
        method.invoke(engine, *arguments)
    }

    private fun invokeQuietly(
        engine: Any,
        name: String,
        parameterTypes: Array<Class<*>>,
        arguments: Array<Any?>,
    ) {
        runCatching { invoke(engine, name, parameterTypes, arguments) }
    }

    private fun friendlyError(error: Throwable): String {
        val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
        var message = cause.message ?: cause.javaClass.simpleName
        if (message.length > 300) message = message.take(300) + "…"
        return "Yggstack: $message"
    }

    companion object {
        private const val MOBILE_CLASS = "link.yggdrasil.yggstack.mobile.Mobile"
        private const val PROTECT_CALLBACK_CLASS =
            "link.yggdrasil.yggstack.mobile.ProtectCallback"
    }
}
