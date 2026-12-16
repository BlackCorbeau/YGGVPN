package com.example.vpnygg.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

fun interface Dialer {
    fun connect(host: String, port: Int, timeoutMs: Int): Socket
}

private const val RELAY_IDLE_TIMEOUT_MS = 300_000
private const val SOCKS_CONNECT_RETRIES = 2
private const val SOCKS_CONNECT_RETRY_DELAY_MS = 350L

/** Plain OS socket. Used for non-Yggdrasil manual forwards and tests. */
class DirectDialer : Dialer {
    override fun connect(host: String, port: Int, timeoutMs: Int): Socket {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.connect(InetSocketAddress(host, port), timeoutMs)
        socket.soTimeout = RELAY_IDLE_TIMEOUT_MS
        return socket
    }
}

/**
 * Minimal SOCKS5 client. When Yggstack is running we forward through its
 * loopback SOCKS proxy, so the Yggdrasil transport owns the overlay sockets
 * and Mihomo only ever sees 127.0.0.1 listeners.
 */
class Socks5Dialer(
    private val proxyHost: String = "127.0.0.1",
    private val proxyPort: Int = 1080,
    private val username: String = "",
    private val password: String = "",
) : Dialer {
    override fun connect(host: String, port: Int, timeoutMs: Int): Socket {
        var lastError: IOException? = null
        repeat(SOCKS_CONNECT_RETRIES) { attempt ->
            try {
                return connectOnce(host, port, timeoutMs)
            } catch (e: IOException) {
                lastError = e
                // Retry only transient local/proxy-connect failures; do not retry
                // deterministic SOCKS protocol/auth errors.
                if (!isRetryableConnectError(e) || attempt == SOCKS_CONNECT_RETRIES - 1) throw e
                try {
                    Thread.sleep(SOCKS_CONNECT_RETRY_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                }
            }
        }
        throw lastError ?: IOException("SOCKS5: не удалось подключиться")
    }

    private fun connectOnce(host: String, port: Int, timeoutMs: Int): Socket {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.connect(InetSocketAddress(proxyHost, proxyPort), timeoutMs)
        try {
            socket.soTimeout = timeoutMs
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val useAuth = username.isNotEmpty() || password.isNotEmpty()
            if (useAuth) {
                output.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
            } else {
                output.write(byteArrayOf(0x05, 0x01, 0x00))
            }
            output.flush()
            val version = input.readUnsignedByte()
            if (version != 0x05) throw IOException("SOCKS5: неверная версия ответа")
            val method = input.readUnsignedByte()
            if (method == 0x02) {
                val user = username.toByteArray(Charsets.UTF_8)
                val pass = password.toByteArray(Charsets.UTF_8)
                if (user.size > 255 || pass.size > 255) throw IOException("SOCKS5: слишком длинный логин/пароль")
                output.write(byteArrayOf(0x01, user.size.toByte()))
                output.write(user)
                output.write(byteArrayOf(pass.size.toByte()))
                output.write(pass)
                output.flush()
                input.readUnsignedByte()
                val status = input.readUnsignedByte()
                if (status != 0x00) throw IOException("SOCKS5: аутентификация отклонена")
            } else if (method != 0x00 && method != 0xFF) {
                throw IOException("SOCKS5: неподдерживаемый метод аутентификации")
            } else if (method == 0xFF) {
                throw IOException("SOCKS5: прокси не принял методы аутентификации")
            }

            val address = buildAddress(host)
            val request = byteArrayOf(0x05, 0x01, 0x00) + address + byteArrayOf(
                ((port shr 8) and 0xFF).toByte(),
                (port and 0xFF).toByte(),
            )
            output.write(request)
            output.flush()
            if (input.readUnsignedByte() != 0x05) throw IOException("SOCKS5: неверный ответ")
            val reply = input.readUnsignedByte()
            if (reply != 0x00) throw IOException(socksError(reply))
            input.readUnsignedByte() // reserved
            when (input.readUnsignedByte()) {
                0x01 -> input.readFully(ByteArray(4))
                0x03 -> {
                    val length = input.readUnsignedByte()
                    input.readFully(ByteArray(length))
                }
                0x04 -> input.readFully(ByteArray(16))
                else -> throw IOException("SOCKS5: неизвестный тип адреса в ответе")
            }
            input.readUnsignedShort()
            socket.soTimeout = RELAY_IDLE_TIMEOUT_MS
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw if (e is IOException) e else IOException("SOCKS5: ${e.message}", e)
        }
    }

    private fun isRetryableConnectError(e: IOException): Boolean {
        val msg = (e.message ?: "").lowercase()
        // Retry transient local/proxy transport failures.
        if (e is java.net.ConnectException ||
            e is java.net.SocketTimeoutException ||
            e is java.net.NoRouteToHostException ||
            e is java.net.PortUnreachableException ||
            msg.contains("connection refused") ||
            msg.contains("failed to connect") ||
            msg.contains("connect timed out") ||
            msg.contains("econnrefused") ||
            msg.contains("enetunreach") ||
            msg.contains("ehostunreach")
        ) return true

        // Some SOCKS5 replies are transient at overlay level (route flap / peer
        // reconnect / temporary remote reachability issue). Retry these once.
        if (msg.startsWith("socks5:")) {
            return msg.contains("хост недоступен") ||
                msg.contains("сеть недоступна") ||
                msg.contains("истекло время ожидания") ||
                msg.contains("общий сбой прокси") ||
                msg.contains("connection refused") // rare textual variant
        }
        return false
    }

    private fun buildAddress(host: String): ByteArray {
        val clean = host.removePrefix("[").removeSuffix("]")
        return try {
            val address = InetAddress.getByName(clean)
            if (address.address.size == 16) {
                byteArrayOf(0x04) + address.address
            } else {
                byteArrayOf(0x01) + address.address
            }
        } catch (_: Exception) {
            val bytes = clean.toByteArray(Charsets.UTF_8)
            if (bytes.size > 255) throw IOException("SOCKS5: слишком длинное имя хоста")
            byteArrayOf(0x03, bytes.size.toByte()) + bytes
        }
    }

    private fun socksError(code: Int): String = when (code) {
        0x01 -> "SOCKS5: общий сбой прокси"
        0x02 -> "SOCKS5: соединение запрещено правилами"
        0x03 -> "SOCKS5: сеть недоступна"
        0x04 -> "SOCKS5: хост недоступен"
        0x05 -> "SOCKS5: соединение отклонено"
        0x06 -> "SOCKS5: истекло время ожидания"
        0x07 -> "SOCKS5: команда не поддерживается"
        0x08 -> "SOCKS5: тип адреса не поддерживается"
        else -> "SOCKS5: ошибка $code"
    }
}

data class ForwardStatus(
    val key: String,
    val localPort: Int,
    val remoteHost: String,
    val remotePort: Int,
    val activeConnections: Int,
    val totalConnections: Long,
    val bytesUp: Long,
    val bytesDown: Long,
    val lastError: String = "",
)

private class ForwardServer(
    val key: String,
    val serverSocket: ServerSocket,
    val host: String,
    val port: Int,
    val dialer: Dialer,
    val onLog: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = AtomicLong(0)
    private val total = AtomicLong(0)
    private val up = AtomicLong(0)
    private val down = AtomicLong(0)
    @Volatile var lastError: String = ""

    val localPort: Int get() = serverSocket.localPort

    fun start() {
        scope.launch {
            while (isActive && !serverSocket.isClosed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                total.incrementAndGet()
                active.incrementAndGet()
                scope.launch { handle(client) }
            }
        }
    }

    private suspend fun handle(client: Socket) {
        var upstream: Socket? = null
        try {
            client.tcpNoDelay = true
            client.keepAlive = true
            client.soTimeout = RELAY_IDLE_TIMEOUT_MS
            upstream = dialer.connect(host, port, CONNECT_TIMEOUT_MS)
            upstream.tcpNoDelay = true
            upstream.keepAlive = true
            if (upstream.soTimeout <= 0) upstream.soTimeout = RELAY_IDLE_TIMEOUT_MS
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()
            val upIn = upstream.getInputStream()
            val upOut = upstream.getOutputStream()
            val upJob = scope.launch { copy(clientIn, upOut, up) }
            val downJob = scope.launch { copy(upIn, clientOut, down) }
            upJob.invokeOnCompletion { runCatching { upstream.close() } }
            downJob.invokeOnCompletion { runCatching { client.close() } }
            // Wait for both directions so active-connection accounting is correct.
            upJob.join()
            downJob.join()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            lastError = e.message ?: e.javaClass.simpleName
            val msg = e.message.orEmpty()
            val normalClose = e is java.net.SocketException &&
                (msg.contains("closed", ignoreCase = true) || msg.contains("reset", ignoreCase = true))
            if (!normalClose && !serverSocket.isClosed) {
                onLog("Проброс 127.0.0.1:${serverSocket.localPort} → [$host]:$port: ${e.message}")
            }
            runCatching { client.close() }
            runCatching { upstream?.close() }
        } finally {
            active.decrementAndGet()
        }
    }

    private suspend fun copy(input: InputStream, output: OutputStream, counter: AtomicLong) {
        val buffer = ByteArray(16 * 1024)
        try {
            while (true) {
                val read = withContext(Dispatchers.IO) { input.read(buffer) }
                if (read <= 0) break
                withContext(Dispatchers.IO) { output.write(buffer, 0, read) }
                counter.addAndGet(read.toLong())
            }
        } catch (_: Exception) {
            // Normal socket close.
        } finally {
            runCatching { output.close() }
            runCatching { input.close() }
        }
    }

    fun snapshot(): ForwardStatus = ForwardStatus(
        key = key,
        localPort = localPort,
        remoteHost = host,
        remotePort = port,
        activeConnections = active.get().toInt(),
        totalConnections = total.get(),
        bytesUp = up.get(),
        bytesDown = down.get(),
        lastError = lastError,
    )

    fun stop() {
        runCatching { serverSocket.close() }
        scope.cancel()
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
    }
}

class PortForwardManager(
    private val onLog: (String) -> Unit = {},
) {
    private val servers = ConcurrentHashMap<String, ForwardServer>()

    suspend fun start(
        key: String,
        preferredPort: Int,
        remoteHost: String,
        remotePort: Int,
        dialer: Dialer,
    ): Result<Int> = withContext(Dispatchers.IO) {
        stop(key)
        val attempts = buildList {
            if (preferredPort in 1..65535) add(preferredPort)
            addAll(PortAllocator.candidates(8))
        }
        var lastException: Exception? = null
        for (port in attempts.distinct().take(8)) {
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 64)
                val server = ForwardServer(key, socket, remoteHost, remotePort, dialer, onLog)
                servers[key] = server
                server.start()
                onLog("Локальный проброс создан: 127.0.0.1:${socket.localPort} → [$remoteHost]:$remotePort")
                return@withContext Result.success(socket.localPort)
            } catch (e: Exception) {
                lastException = e
            }
        }
        Result.failure(
            lastException ?: IOException("Не удалось назначить локальный порт"),
        )
    }

    fun stop(key: String) {
        servers.remove(key)?.stop()
    }

    fun stopAll() {
        servers.values.forEach { it.stop() }
        servers.clear()
    }

    fun isRunning(key: String): Boolean = servers.containsKey(key)

    fun localPort(key: String): Int? = servers[key]?.localPort

    fun statuses(): List<ForwardStatus> = servers.values.map { it.snapshot() }

    suspend fun awaitListening(port: Int, timeoutMs: Long = 2_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isListening(port)) return true
            delay(100)
        }
        return false
    }

    fun isListening(port: Int): Boolean {
        if (port !in 1..65535) return false
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 400)
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}

object PortAllocator {
    const val RANGE_START = 20000
    const val RANGE_END = 29999

    fun candidates(count: Int, random: SecureRandom = SecureRandom()): List<Int> {
        val span = RANGE_END - RANGE_START + 1
        return (0 until count * 4)
            .map { RANGE_START + random.nextInt(span) }
            .distinct()
            .take(count)
    }

    fun findFreePort(preferred: Int = 0): Int? {
        if (preferred in 1..65535) {
            if (tryBind(preferred) != null) return preferred
        }
        for (port in candidates(40)) {
            if (tryBind(port) != null) return port
        }
        return null
    }

    private fun tryBind(port: Int): ServerSocket? = try {
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 1)
        }.also { it.close() }
    } catch (_: Exception) {
        null
    }
}
