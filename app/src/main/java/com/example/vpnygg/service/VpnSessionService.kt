package com.example.vpnygg.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.example.vpnygg.MainActivity
import com.example.vpnygg.R
import com.example.vpnygg.VPNYGGApplication
import com.example.vpnygg.data.AppMode
import com.example.vpnygg.data.AppState
import com.example.vpnygg.data.ComponentState
import com.example.vpnygg.data.LogComponent
import com.example.vpnygg.data.LogLevel
import com.example.vpnygg.engines.TunLease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground [VpnService] that owns the Android TUN interface and the active
 * session. Android requires a visible notification while the VPN/overlay
 * session is running (FR-008, section 5.3).
 *
 * Every mode occupies the VPN channel. Mihomo always attaches the TUN; in
 * pure Yggdrasil mode it runs a minimal DIRECT config so the interface exists
 * while Yggstack carries overlay traffic. Yggstack itself never creates a
 * VpnService and lives in the separate `:ygg` process.
 *
 * Start order is important for AT-014:
 *  - Yggstack starts first, before the TUN exists, so hostname resolution and
 *    initial peer connections use the base network.
 *  - Local forwards are created against Yggstack's loopback SOCKS5 listener.
 *  - Mihomo applies the runtime YAML, then this service establishes the TUN,
 *    then Mihomo attaches it. All later Yggstack peer sockets are protected
 *    through the patched core hook and bypass the TUN.
 */
class VpnSessionService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var observation: Job? = null
    private lateinit var app: VPNYGGApplication

    @Volatile
    private var tunnelActive = false

    /** Mode of the session currently being established. */
    @Volatile
    private var sessionMode: AppMode = AppMode.CLASH

    override fun onCreate() {
        super.onCreate()
        app = application as VPNYGGApplication
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSession()
            else -> startSession()
        }
        return START_NOT_STICKY
    }

    private fun startSession() {
        val initial = app.repository.current()
        startForegroundCompat(
            buildNotification(
                state = initial,
                title = "Подготовка VPNYGG",
                text = "Запуск компонентов…",
            ),
        )
        observation?.cancel()
        observation = scope.launch {
            app.repository.state.collectLatest { state ->
                if (state.runtime.startedAt > 0L) notify(buildNotification(state))
            }
        }

        val mode = initial.settings.mode
        sessionMode = mode
        // Install before Yggstack starts. The callback is a no-op until the TUN
        // exists, then protects every new peer socket (AT-014).
        app.bridge.setProtectCallback { fd -> protectPeerSocket(fd) }

        scope.launch {
            val result = app.orchestrator.start(
                tunProvider = { establishTunnel() },
                protect = { fd -> protectCoreSocket(fd) },
            )
            if (result.isSuccess) {
                notify(buildNotification(app.repository.current()))
            } else {
                tunnelActive = false
                app.bridge.setProtectCallback(null)
                val message = result.exceptionOrNull()?.message ?: "Не удалось запустить сессию"
                notify(
                    buildNotification(
                        state = app.repository.current(),
                        title = "VPNYGG: ошибка запуска",
                        text = message.take(180),
                    ),
                )
                // Keep the error visible for a short time, then release the
                // service. The failure itself stays visible on the dashboard.
                delay(3_000)
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    /**
     * Builds the Android TUN and hands ownership of the detached fd to Mihomo.
     * Called by the orchestrator after Yggstack and the local forwards are up.
     */
    private fun establishTunnel(): TunLease {
        val builder = Builder()
        builder.setSession("VPNYGG")
        builder.setMtu(TUN_MTU)
        builder.addAddress(IPV4_ADDRESS, IPV4_PREFIX)
        builder.addRoute("0.0.0.0", 0)

        // In pure Yggdrasil mode the underlying network is usually IPv4-only.
        // Advertising an IPv6 address/route/DNS makes Android prefer AAAA and
        // try DNS-over-TLS to the IPv6 DNS server, which then dies with
        // `network is unreachable`. Keep the TUN IPv4-only there.
        val useIpv6 = sessionMode != AppMode.YGGDRASIL
        if (useIpv6) {
            runCatching {
                builder.addAddress(IPV6_ADDRESS, IPV6_PREFIX)
                builder.addRoute("::", 0)
            }
        }
        builder.addDnsServer(DNS4)
        if (useIpv6) {
            runCatching { builder.addDnsServer(DNS6) }
        }
        builder.setBlocking(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val pfd = establishWithRetry(builder)
            ?: throw IllegalStateException("Android не разрешил создать VPN-интерфейс")
        // Native code owns the fd from here. Do not close pfd: detachFd()
        // transfers ownership and prevents a double-close (fdsan abort).
        val fd = pfd.detachFd()
        tunnelActive = true
        return TunLease(
            fd = fd,
            address = if (useIpv6) {
                "$IPV4_ADDRESS/$IPV4_PREFIX,$IPV6_ADDRESS/$IPV6_PREFIX"
            } else {
                "$IPV4_ADDRESS/$IPV4_PREFIX"
            },
            dns = if (useIpv6) "$DNS4,$DNS6" else DNS4,
            mtu = TUN_MTU,
        )
    }

    private fun establishWithRetry(builder: Builder): ParcelFileDescriptor? {
        repeat(ESTABLISH_ATTEMPTS) { attempt ->
            try {
                builder.establish()?.let { return it }
            } catch (t: Throwable) {
                if (attempt == ESTABLISH_ATTEMPTS - 1) throw t
            }
            if (attempt < ESTABLISH_ATTEMPTS - 1) {
                runCatching { Thread.sleep(ESTABLISH_RETRY_MS) }
            }
        }
        return null
    }

    private fun protectPeerSocket(fd: Int): Boolean {
        // Before the TUN exists, initial Yggdrasil peer connections must go
        // over the base network normally.
        if (!tunnelActive) return true
        // Never propagate an error into Go: a thrown exception here is what
        // produces `fatal error: addspecial on invalid pointer` on shutdown.
        return runCatching { this.protect(fd) }.getOrDefault(false)
    }

    private fun protectCoreSocket(fd: Int): Boolean {
        val protected = runCatching { this.protect(fd) }.getOrDefault(false)
        if (!protected) {
            scope.launch {
                runCatching {
                    app.repository.log(
                        LogComponent.MIHOMO,
                        LogLevel.WARN,
                        "Не удалось защитить сокет Mihomo от VPN-петли",
                    )
                }
            }
        }
        return protected
    }

    private fun stopSession() {
        startForegroundCompat(
            buildNotification(
                state = app.repository.current(),
                title = "Остановка VPNYGG",
                text = "Освобождение локальных портов…",
            ),
        )
        scope.launch {
            tunnelActive = false
            runCatching { app.bridge.setProtectCallback(null) }
            runCatching { app.orchestrator.stop() }
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun shutdownTunnel() {
        tunnelActive = false
        runCatching { app.bridge.setProtectCallback(null) }
    }

    override fun onRevoke() {
        scope.launch {
            app.repository.log(
                LogComponent.APP,
                LogLevel.WARN,
                "VPN-разрешение отозвано системой; сессия останавливается",
            )
        }
        stopSession()
        super.onRevoke()
    }

    override fun onDestroy() {
        observation?.cancel()
        shutdownTunnel()
        // The session service is going away: release the TUN's engines and
        // unbind the `:ygg` process so the native Go runtime stops even when
        // the service is destroyed by the system rather than by the user.
        runCatching { app.orchestrator.releaseResources() }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Состояние подключения",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Постоянное уведомление во время активного сеанса"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(
        state: AppState,
        title: String = notificationTitle(state),
        text: String = notificationText(state),
    ): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VpnSessionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_vpnygg)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Остановить", stopIntent)
            .build()
    }

    private fun notify(notification: Notification) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun notificationTitle(state: AppState): String = when {
        state.runtime.mihomoState == ComponentState.ERROR -> "VPNYGG: ошибка Mihomo"
        state.runtime.yggState == ComponentState.ERROR -> "VPNYGG: ошибка Yggdrasil"
        state.runtime.mode == AppMode.CLASH -> "VPNYGG: Clash Meta"
        state.runtime.mode == AppMode.YGGDRASIL -> "VPNYGG: Yggdrasil"
        else -> "VPNYGG: Clash Meta через Yggdrasil"
    }

    private fun notificationText(state: AppState): String {
        if (state.runtime.mihomoState == ComponentState.ERROR && state.runtime.mihomoError.isNotBlank()) {
            return state.runtime.mihomoError
        }
        if (state.runtime.yggState == ComponentState.ERROR && state.runtime.yggError.isNotBlank()) {
            return state.runtime.yggError
        }
        val mihomo = componentLabel(state.runtime.mihomoState)
        val ygg = componentLabel(state.runtime.yggState)
        val address = state.yggConfig.address
        val forwards = state.runtime.activeForwardPorts.size
        return buildString {
            append("Mihomo: $mihomo")
            if (state.runtime.mode != AppMode.CLASH) {
                append(" · Yggstack: $ygg")
            }
            if (address.isNotBlank() && state.runtime.mode != AppMode.CLASH) {
                append(" · ${address.take(23)}…")
            }
            if (forwards > 0) append(" · пробросов: $forwards")
        }
    }

    private fun componentLabel(state: ComponentState): String = when (state) {
        ComponentState.STOPPED -> "остановлен"
        ComponentState.STARTING -> "запускается"
        ComponentState.RUNNING -> "работает"
        ComponentState.RECONNECTING -> "переподключение"
        ComponentState.ERROR -> "ошибка"
    }

    companion object {
        private const val CHANNEL_ID = "vpnygg_session"
        private const val NOTIFICATION_ID = 4701
        const val ACTION_START = "com.example.vpnygg.action.START"
        const val ACTION_STOP = "com.example.vpnygg.action.STOP"

        private const val IPV4_ADDRESS = "172.19.0.1"
        private const val IPV4_PREFIX = 30
        private const val IPV6_ADDRESS = "fdfe:dcba:9876::1"
        private const val IPV6_PREFIX = 126
        private const val DNS4 = "172.19.0.2"
        private const val DNS6 = "fdfe:dcba:9876::2"
        private const val TUN_MTU = 1500
        private const val ESTABLISH_ATTEMPTS = 3
        private const val ESTABLISH_RETRY_MS = 300L

        fun start(context: Context) {
            val intent = Intent(context, VpnSessionService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(Intent(context, VpnSessionService::class.java).setAction(ACTION_STOP))
            }
        }
    }
}
