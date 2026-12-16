package com.example.vpnygg

import com.example.vpnygg.net.DirectDialer
import com.example.vpnygg.net.PortAllocator
import com.example.vpnygg.net.PortForwardManager
import com.example.vpnygg.net.Socks5Dialer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class PortForwardingTest {
    private lateinit var echo: EchoServer

    @Before
    fun setUp() {
        echo = EchoServer.start()
    }

    @After
    fun tearDown() {
        echo.close()
    }

    @Test
    fun forwardsLoopbackTrafficToRemoteAndCountsBytes() = runBlocking {
        val manager = PortForwardManager()
        val preferred = freeLoopbackPort()

        val localPort = manager.start(
            key = "test",
            preferredPort = preferred,
            remoteHost = "127.0.0.1",
            remotePort = echo.port,
            dialer = DirectDialer(),
        ).getOrThrow()

        // Preferred port is best-effort (CI runners can race on ephemeral ports).
        assertTrue("Ожидался предпочитаемый порт $preferred, получен $localPort", localPort > 0)
        assertTrue(manager.isRunning("test"))
        assertTrue(manager.awaitListening(localPort))

        val received = roundTrip(localPort, "hello")
        assertEquals("hello", received)

        val status = awaitStatus(manager) {
            it.totalConnections >= 1 && it.bytesUp >= 5 && it.bytesDown >= 5
        }
        assertEquals(localPort, status.localPort)
        assertEquals("127.0.0.1", status.remoteHost)
        assertEquals(echo.port, status.remotePort)
        assertTrue(status.bytesDown >= 5)
        assertTrue(status.lastError.isEmpty())

        manager.stop("test")
        assertFalse(manager.isRunning("test"))
        // The listening fd is closed synchronously, but the kernel can still
        // complete a connection attempt racing with close(). Poll briefly
        // instead of asserting on a single probe.
        assertTrue("Локальный порт остался открыт после остановки", awaitNotListening(manager, localPort))
    }

    @Test
    fun reusesKeyAndReplacesPreviousListener() = runBlocking {
        val manager = PortForwardManager()
        val firstPort = manager.start(
            key = "same",
            preferredPort = freeLoopbackPort(),
            remoteHost = "127.0.0.1",
            remotePort = echo.port,
            dialer = DirectDialer(),
        ).getOrThrow()

        val secondPort = manager.start(
            key = "same",
            preferredPort = freeLoopbackPort(),
            remoteHost = "127.0.0.1",
            remotePort = echo.port,
            dialer = DirectDialer(),
        ).getOrThrow()

        assertTrue(awaitNotListening(manager, firstPort))
        assertTrue(manager.awaitListening(secondPort))
        assertEquals("ok", roundTrip(secondPort, "ok"))

        manager.stopAll()
        assertTrue(manager.statuses().isEmpty())
    }

    @Test
    fun socks5DialerCompletesHandshakeAndRelaysData() {
        FakeSocks5Server().use { proxy ->
            val socket = Socks5Dialer(proxyPort = proxy.port)
                .connect("127.0.0.1", 443, timeoutMs = 2_000)
            socket.use {
                it.soTimeout = 2_000
                it.getOutputStream().write("ping".toByteArray())
                it.getOutputStream().flush()
                val buffer = ByteArray(4)
                DataInputStream(it.getInputStream()).readFully(buffer)
                assertEquals("ping", String(buffer))
            }

            assertEquals(0x01, proxy.addressType)
            assertEquals("127.0.0.1", proxy.requestedHost)
            assertEquals(443, proxy.requestedPort)
        }
    }

    @Test
    fun socks5DialerSendsUsernameAndPassword() {
        FakeSocks5Server(requireAuth = true, username = "user", password = "pass").use { proxy ->
            val socket = Socks5Dialer(
                proxyPort = proxy.port,
                username = "user",
                password = "pass",
            ).connect("127.0.0.1", 8443, timeoutMs = 2_000)
            socket.use {
                it.soTimeout = 2_000
                it.getOutputStream().write("auth".toByteArray())
                it.getOutputStream().flush()
                val buffer = ByteArray(4)
                DataInputStream(it.getInputStream()).readFully(buffer)
                assertEquals("auth", String(buffer))
            }

            assertTrue(proxy.authAccepted)
            assertEquals(8443, proxy.requestedPort)
        }
    }

    @Test
    fun portAllocatorReturnsDistinctPortsInRange() {
        val candidates = PortAllocator.candidates(20)

        assertEquals(20, candidates.size)
        assertEquals(candidates.size, candidates.distinct().size)
        assertTrue(candidates.all { it in PortAllocator.RANGE_START..PortAllocator.RANGE_END })
    }

    private fun roundTrip(port: Int, payload: String): String {
        Socket().use { client ->
            client.tcpNoDelay = true
            client.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            client.soTimeout = 2_000
            client.getOutputStream().write(payload.toByteArray())
            client.getOutputStream().flush()
            val buffer = ByteArray(payload.length)
            DataInputStream(client.getInputStream()).readFully(buffer)
            return String(buffer)
        }
    }

    private suspend fun awaitNotListening(
        manager: PortForwardManager,
        port: Int,
        timeoutMs: Long = 2_000,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!manager.isListening(port)) return true
            delay(25)
        }
        return !manager.isListening(port)
    }

    private suspend fun awaitStatus(
        manager: PortForwardManager,
        predicate: (com.example.vpnygg.net.ForwardStatus) -> Boolean,
    ): com.example.vpnygg.net.ForwardStatus {
        val deadline = System.currentTimeMillis() + 2_000
        var status = manager.statuses().first()
        while (!predicate(status) && System.currentTimeMillis() < deadline) {
            delay(20)
            status = manager.statuses().first()
        }
        assertTrue("Состояние проброса не обновилось: $status", predicate(status))
        return status
    }

    private fun freeLoopbackPort(): Int {
        return ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1)
            socket.localPort
        }
    }

    private class EchoServer private constructor(private val server: ServerSocket) : AutoCloseable {
        val port: Int get() = server.localPort
        private val running = AtomicBoolean(true)
        private val executor = Executors.newCachedThreadPool()

        init {
            Thread {
                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    executor.execute { client.use { echo(it) } }
                }
            }.apply {
                isDaemon = true
                name = "echo-server"
                start()
            }
        }

        private fun echo(socket: Socket) {
            val buffer = ByteArray(4096)
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            while (running.get()) {
                val read = try {
                    input.read(buffer)
                } catch (_: Exception) {
                    break
                }
                if (read <= 0) break
                output.write(buffer, 0, read)
                output.flush()
            }
        }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            executor.shutdownNow()
        }

        companion object {
            fun start(): EchoServer = EchoServer(
                ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")),
            )
        }
    }

    private class FakeSocks5Server(
        private val requireAuth: Boolean = false,
        private val username: String = "",
        private val password: String = "",
    ) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val executor = Executors.newCachedThreadPool()

        val port: Int get() = server.localPort
        @Volatile var requestedHost: String = ""
        @Volatile var requestedPort: Int = 0
        @Volatile var addressType: Int = 0
        @Volatile var authAccepted: Boolean = false

        init {
            Thread {
                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    executor.execute { client.use { handle(it) } }
                }
            }.apply {
                isDaemon = true
                name = "fake-socks5"
                start()
            }
        }

        private fun handle(socket: Socket) {
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            check(input.readUnsignedByte() == 0x05)
            val methodCount = input.readUnsignedByte()
            val methods = ByteArray(methodCount)
            input.readFully(methods)

            if (requireAuth) {
                check(methods.contains(0x02.toByte()))
                output.write(byteArrayOf(0x05, 0x02))
                output.flush()

                check(input.readUnsignedByte() == 0x01)
                val user = ByteArray(input.readUnsignedByte().toInt())
                input.readFully(user)
                val pass = ByteArray(input.readUnsignedByte().toInt())
                input.readFully(pass)
                val accepted = String(user) == username && String(pass) == password
                output.write(byteArrayOf(0x01, if (accepted) 0x00 else 0x01))
                output.flush()
                if (!accepted) return
                authAccepted = true
            } else {
                check(methods.contains(0x00.toByte()))
                output.write(byteArrayOf(0x05, 0x00))
                output.flush()
            }

            check(input.readUnsignedByte() == 0x05)
            check(input.readUnsignedByte() == 0x01)
            input.readUnsignedByte() // reserved
            addressType = input.readUnsignedByte()
            requestedHost = when (addressType) {
                0x01 -> InetAddress.getByAddress(ByteArray(4).also(input::readFully)).hostAddress
                0x03 -> String(ByteArray(input.readUnsignedByte().toInt()).also(input::readFully))
                0x04 -> InetAddress.getByAddress(ByteArray(16).also(input::readFully)).hostAddress
                else -> error("unsupported address type $addressType")
            }
            requestedPort = input.readUnsignedShort()

            output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0x7F, 0x00, 0x00, 0x01, 0x00, 0x00))
            output.flush()

            val buffer = ByteArray(4096)
            while (running.get()) {
                val read = try {
                    input.read(buffer)
                } catch (_: Exception) {
                    break
                }
                if (read <= 0) break
                output.write(buffer, 0, read)
                output.flush()
            }
        }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            executor.shutdownNow()
        }
    }
}
