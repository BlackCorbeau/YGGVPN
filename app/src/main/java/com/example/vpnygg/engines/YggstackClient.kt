package com.example.vpnygg.engines

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import com.example.vpnygg.data.YggConfig
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_CLEAR_PROTECTOR
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_GET_PEERS
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_IS_RUNNING
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_PROTECT
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_RETRY_PEERS
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_SET_PROTECTOR
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_START
import com.example.vpnygg.yggproc.YggBinderProtocol.CMD_STOP
import com.example.vpnygg.yggproc.YggBinderProtocol.PROTECTOR_DESCRIPTOR
import com.example.vpnygg.yggproc.YggBinderProtocol.SERVICE_DESCRIPTOR
import com.example.vpnygg.yggproc.YggProcessService
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Main-process client for the dedicated `:ygg` process.
 *
 * This class deliberately contains no reference to the gomobile classes. Only
 * [YggstackBridge] (used exclusively inside `:ygg`) may touch them, so the
 * main process never loads the Yggstack Go runtime next to Mihomo.
 *
 * The public API mirrors the old in-process bridge so the orchestrator,
 * diagnostics and UI stay unchanged.
 */
class YggstackClient(context: Context) {
    private val appContext: Context = context.applicationContext
    private val lock = java.lang.Object()

    private var serviceBinder: IBinder? = null
    private var connecting = false
    private var connectLatch = CountDownLatch(0)
    private var protector: IBinder? = null

    private val deathRecipient = IBinder.DeathRecipient {
        synchronized(lock) {
            serviceBinder = null
            connecting = false
            connectLatch.countDown()
            lock.notifyAll()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            synchronized(lock) {
                serviceBinder = binder
                connecting = false
                connectLatch.countDown()
                lock.notifyAll()
            }
            if (binder != null) {
                runCatching { binder.linkToDeath(deathRecipient, 0) }
            }
            applyProtector()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(lock) {
                serviceBinder = null
                // The binding is still registered; the system will reconnect.
                connecting = true
                connectLatch = CountDownLatch(1)
                lock.notifyAll()
            }
        }

        override fun onBindingDied(name: ComponentName?) {
            synchronized(lock) {
                serviceBinder = null
                connecting = false
                connectLatch.countDown()
                lock.notifyAll()
            }
            runCatching { appContext.unbindService(this) }
        }
    }

    val availabilityError: String by lazy {
        if (hasNativeLibrary("libgojni.so")) {
            ""
        } else {
            "Ядро Yggstack не встроено в этот APK. Добавьте app/libs/yggstack.aar " +
                "и пересоберите приложение."
        }
    }

    val isAvailable: Boolean get() = availabilityError.isEmpty()

    /**
     * Checks for a packaged native library without loading it. Loading the
     * Yggstack library in the main process would bring its Go runtime next to
     * Mihomo, which is exactly what the `:ygg` split avoids.
     *
     * The extracted native library happens in [Context.getApplicationInfo]'s
     * `nativeLibraryDir` when `extractNativeLibs=true`; otherwise the library
     * stays inside the APK, so fall back to inspecting the archive.
     */
    private fun hasNativeLibrary(name: String): Boolean {
        val extracted = File(appContext.applicationInfo.nativeLibraryDir, name)
        if (extracted.exists()) return true
        val apk = appContext.applicationInfo.sourceDir ?: return false
        return runCatching {
            java.util.zip.ZipFile(apk).use { zip ->
                zip.entries().asSequence().any { entry ->
                    entry.name.startsWith("lib/") && entry.name.endsWith("/$name")
                }
            }
        }.getOrDefault(false)
    }

    /**
     * Stores the callback that must run in the main process (the owner of the
     * VpnService). The `:ygg` process forwards duplicated transport fds here.
     */
    fun setProtectCallback(callback: ((Int) -> Boolean)?) {
        val binder = callback?.let { cb ->
            object : Binder() {
                override fun onTransact(
                    code: Int,
                    data: Parcel,
                    reply: Parcel?,
                    flags: Int,
                ): Boolean {
                    if (code == CMD_PROTECT) {
                        data.enforceInterface(PROTECTOR_DESCRIPTOR)
                        val pfd = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                        val result = try {
                            cb(pfd.fd)
                        } catch (_: Throwable) {
                            false
                        } finally {
                            runCatching { pfd.close() }
                        }
                        reply?.writeNoException()
                        reply?.writeInt(if (result) 1 else 0)
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }
        }
        synchronized(lock) { protector = binder }
        applyProtector()
    }

    fun start(config: YggConfig, privateKeyHex: String): Result<YggstackInfo> {
        val nativeConfig = runCatching { YggNativeConfig.build(config, privateKeyHex) }
            .getOrElse { return Result.failure(IllegalStateException(it.message, it)) }
        return try {
            val remote = ensureBound(CONNECT_TIMEOUT_MS)
                ?: return Result.failure(
                    IllegalStateException(
                        "Не удалось подключиться к процессу Yggstack. " +
                            "Проверьте, что приложение не ограничено системой.",
                    ),
                )
            applyProtector(remote)
            val raw = transact(
                remote,
                CMD_START,
                write = {
                    writeString(nativeConfig)
                    writeString(YggNativeConfig.socksAddress(config))
                    writeString(YggNativeConfig.httpAddress(config))
                    writeString(YggNativeConfig.dnsServer(config))
                },
                read = { readString().orEmpty() },
            )
            parseStartResult(raw)
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(friendlyError(t), t))
        }
    }

    fun stop() {
        val remote = synchronized(lock) { serviceBinder }
        if (remote != null) {
            runCatching { transactVoid(remote, CMD_CLEAR_PROTECTOR) }
            runCatching { transactVoid(remote, CMD_STOP) }
        }
        unbind()
    }

    fun isRunning(): Boolean {
        val remote = synchronized(lock) { serviceBinder } ?: return false
        return runCatching {
            transact(remote, CMD_IS_RUNNING, read = { readInt() != 0 })
        }.getOrDefault(false)
    }

    fun getPeersJson(): String {
        val remote = synchronized(lock) { serviceBinder } ?: return "[]"
        return runCatching {
            transact(remote, CMD_GET_PEERS, read = { readString().orEmpty() })
        }.getOrDefault("[]")
    }

    /** Forces an immediate peer redial in the native core (resets its backoff). */
    fun retryPeersNow(): Boolean {
        val remote = synchronized(lock) { serviceBinder } ?: return false
        return runCatching {
            transact(remote, CMD_RETRY_PEERS, read = { readInt() != 0 })
        }.getOrDefault(false)
    }

    private fun ensureBound(timeoutMs: Long): IBinder? {
        val latch: CountDownLatch
        var shouldBind = false
        synchronized(lock) {
            serviceBinder?.let { return it }
            if (!connecting) {
                connecting = true
                connectLatch = CountDownLatch(1)
                shouldBind = true
            }
            latch = connectLatch
        }
        if (shouldBind) {
            val intent = Intent(appContext, YggProcessService::class.java)
            val bound = runCatching {
                appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
            if (!bound) {
                synchronized(lock) {
                    connecting = false
                    connectLatch.countDown()
                    lock.notifyAll()
                }
                return null
            }
        }
        val connected = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        if (!connected) {
            // Release a half-open bind so a later attempt can start over.
            synchronized(lock) {
                if (serviceBinder == null && connectLatch === latch) {
                    connecting = false
                    runCatching { appContext.unbindService(connection) }
                }
            }
        }
        return synchronized(lock) { serviceBinder }
    }

    private fun applyProtector() {
        val remote = synchronized(lock) { serviceBinder } ?: return
        applyProtector(remote)
    }

    private fun applyProtector(remote: IBinder) {
        val current = synchronized(lock) { protector }
        runCatching {
            if (current == null) {
                transactVoid(remote, CMD_CLEAR_PROTECTOR)
            } else {
                transactVoid(remote, CMD_SET_PROTECTOR, write = {
                    writeStrongBinder(current)
                })
            }
        }
    }

    private fun unbind() {
        val binder: IBinder?
        synchronized(lock) {
            binder = serviceBinder
            serviceBinder = null
            connecting = false
            connectLatch.countDown()
            lock.notifyAll()
        }
        if (binder != null) {
            runCatching { binder.unlinkToDeath(deathRecipient, 0) }
        }
        runCatching { appContext.unbindService(connection) }
    }

    private fun <T> transact(
        remote: IBinder,
        code: Int,
        write: Parcel.() -> Unit = {},
        read: Parcel.() -> T,
    ): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR)
            data.write()
            if (!remote.transact(code, data, reply, 0)) {
                throw IllegalStateException("Процесс Yggstack не ответил на запрос")
            }
            reply.readException()
            return reply.read()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactVoid(
        remote: IBinder,
        code: Int,
        write: Parcel.() -> Unit = {},
    ) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR)
            data.write()
            if (!remote.transact(code, data, reply, 0)) {
                throw IllegalStateException("Процесс Yggstack не ответил на запрос")
            }
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun parseStartResult(raw: String): Result<YggstackInfo> {
        if (raw.isBlank()) {
            return Result.failure(IllegalStateException("Процесс Yggstack вернул пустой ответ"))
        }
        val obj = runCatching { actionJson.parseToJsonElement(raw).jsonObject }
            .getOrElse {
                return Result.failure(IllegalStateException("Некорректный ответ процесса Yggstack"))
            }
        val ok = obj["ok"]?.jsonPrimitive?.booleanOrNull == true
        if (!ok) {
            val error = obj["error"]?.jsonPrimitive?.contentOrNull
                ?: "Не удалось запустить Yggstack"
            return Result.failure(IllegalStateException(error))
        }
        return Result.success(
            YggstackInfo(
                address = obj["address"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() },
                publicKey = obj["publicKey"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() },
            ),
        )
    }

    private fun friendlyError(error: Throwable): String {
        var message = error.message ?: error.javaClass.simpleName
        if (message.length > 300) message = message.take(300) + "…"
        return "Yggstack: $message"
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private val actionJson = Json { ignoreUnknownKeys = true }
    }
}
