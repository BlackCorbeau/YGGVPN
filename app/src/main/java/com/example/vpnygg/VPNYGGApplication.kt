package com.example.vpnygg

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import com.example.vpnygg.data.AppRepository
import com.example.vpnygg.data.ComponentState
import com.example.vpnygg.data.LogComponent
import com.example.vpnygg.data.LogLevel
import com.example.vpnygg.data.SecretCipher
import com.example.vpnygg.data.StateStore
import com.example.vpnygg.engines.MihomoController
import com.example.vpnygg.engines.YggstackClient
import com.example.vpnygg.net.PortForwardManager
import com.example.vpnygg.runtime.ConnectivityWatcher
import com.example.vpnygg.runtime.DiagnosticsRunner
import com.example.vpnygg.runtime.RuntimeOrchestrator
import com.example.vpnygg.subscription.SubscriptionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class VPNYGGApplication : Application() {
    lateinit var repository: AppRepository
        private set
    lateinit var secretCipher: SecretCipher
        private set
    lateinit var bridge: YggstackClient
        private set
    lateinit var forwards: PortForwardManager
        private set
    lateinit var orchestrator: RuntimeOrchestrator
        private set
    lateinit var subscriptions: SubscriptionManager
        private set
    lateinit var diagnostics: DiagnosticsRunner
        private set
    lateinit var mihomo: MihomoController
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Bridge between the ActivityResult API (which lives in an Activity) and
     * callers such as [com.example.vpnygg.ui.AppViewModel] that need the
     * system VPN consent dialog. Only the currently resumed activity may
     * launch the intent, so it registers itself here.
     */
    private var vpnConsentLauncher: ((Intent) -> Unit)? = null
    private var vpnConsentCallback: ((Boolean) -> Unit)? = null
    private var notificationPermissionLauncher: ((String) -> Unit)? = null
    private var notificationPermissionCallback: ((Boolean) -> Unit)? = null

    fun registerNotificationPermissionLauncher(launcher: ((String) -> Unit)?) {
        notificationPermissionLauncher = launcher
    }

    /**
     * Requests POST_NOTIFICATIONS through the currently resumed Activity.
     * Below Android 13 the permission is implicit and the callback is immediate.
     */
    fun requestNotificationPermission(context: Context, onResult: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            onResult(true)
            return
        }
        val granted = android.content.pm.PackageManager.PERMISSION_GRANTED ==
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS,
            )
        if (granted) {
            onResult(true)
            return
        }
        val launcher = notificationPermissionLauncher
        if (launcher == null) {
            onResult(false)
            return
        }
        notificationPermissionCallback = onResult
        runCatching { launcher(android.Manifest.permission.POST_NOTIFICATIONS) }.onFailure {
            notificationPermissionCallback = null
            onResult(false)
        }
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        val callback = notificationPermissionCallback
        notificationPermissionCallback = null
        callback?.invoke(granted)
    }

    fun registerVpnConsentLauncher(launcher: ((Intent) -> Unit)?) {
        // Keep a pending consent callback across activity recreation: the
        // ActivityResultRegistry re-delivers the result to the recreated
        // activity, which registers a fresh launcher.
        vpnConsentLauncher = launcher
    }

    /**
     * Requests the system VPN consent for the package if it has not been
     * granted yet. [onResult] runs on the main thread once the dialog closes.
     * When consent already exists the callback fires immediately.
     */
    fun requestVpnConsent(context: Context, onResult: (Boolean) -> Unit) {
        val intent = VpnService.prepare(context)
        if (intent == null) {
            onResult(true)
            return
        }
        val launcher = vpnConsentLauncher
        if (launcher == null) {
            onResult(false)
            return
        }
        vpnConsentCallback = onResult
        runCatching { launcher(intent) }.onFailure {
            // The registered activity may have been destroyed between the tap
            // and the dialog launch. Fail the start instead of crashing.
            vpnConsentCallback = null
            onResult(false)
        }
    }

    fun onVpnConsentResult(granted: Boolean) {
        val callback = vpnConsentCallback
        vpnConsentCallback = null
        callback?.invoke(granted)
    }

    override fun onCreate() {
        super.onCreate()
        // The `:ygg` process hosts only the Yggstack Go runtime. Running the
        // full Application here would also create Mihomo, StateStore and the
        // orchestrator, which is exactly the two-Go-runtime situation this
        // split exists to avoid.
        if (isYggProcess()) return
        secretCipher = SecretCipher()
        repository = AppRepository(StateStore(this))
        bridge = YggstackClient(this)
        forwards = PortForwardManager { message ->
            appScope.launch { repository.log(LogComponent.PORT_FORWARD, LogLevel.DEBUG, message) }
        }
        val mihomo = MihomoController(this)
        this.mihomo = mihomo
        orchestrator = RuntimeOrchestrator(
            context = this,
            repository = repository,
            secretCipher = secretCipher,
            bridge = bridge,
            forwards = forwards,
            mihomo = mihomo,
            scope = appScope,
        )
        subscriptions = SubscriptionManager(repository, secretCipher)
        diagnostics = DiagnosticsRunner(this, repository, orchestrator, bridge, forwards)
        ConnectivityWatcher(this, orchestrator, appScope)

        appScope.launch {
            val snapshot = repository.current()
            if (snapshot.runtime.startedAt != 0L) {
                // The previous process is gone: no sockets or native engines
                // survive it. Never leave a phantom "running" session.
                repository.mutate { state ->
                    state.copy(
                        runtime = state.runtime.copy(
                            yggState = ComponentState.STOPPED,
                            mihomoState = ComponentState.STOPPED,
                            yggError = "",
                            mihomoError = "",
                            activeForwardPorts = emptyMap(),
                            startedAt = 0L,
                        ),
                    )
                }
                repository.log(
                    LogComponent.APP,
                    LogLevel.WARN,
                    "Обнаружено завершение предыдущего процесса. Состояние компонентов сброшено, ресурсы освобождены.",
                )
            }
            orchestrator.ensureIdentity().onFailure {
                repository.log(
                    LogComponent.SECURITY,
                    LogLevel.ERROR,
                    "Не удалось подготовить ключ Yggdrasil: ${it.message}",
                )
            }
            repository.log(LogComponent.APP, LogLevel.INFO, "VPNYGG запущен")
        }
    }

    /**
     * True inside the dedicated Yggstack process. Android instantiates this
     * Application class in every process of the app, so the guard must run
     * before any engine is created.
     */
    private fun isYggProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            runCatching {
                // /proc/self/cmdline is NUL-separated; the process name is the
                // first token. trim('\u0000') would keep a second argument.
                java.io.File("/proc/self/cmdline").readText().substringBefore('\u0000')
            }.getOrNull()
        }
        return processName?.endsWith(YGG_PROCESS_SUFFIX) == true
    }

    companion object {
        private const val YGG_PROCESS_SUFFIX = ":ygg"
    }
}
