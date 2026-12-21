package com.example.vpnygg.runtime

import android.content.Context
import android.net.ConnectivityManager
import com.example.vpnygg.data.AppMode
import com.example.vpnygg.data.AppRepository
import com.example.vpnygg.data.CheckResult
import com.example.vpnygg.data.CheckState
import com.example.vpnygg.data.ClashProfile
import com.example.vpnygg.data.ComponentState
import com.example.vpnygg.data.DiagnosticsSnapshot
import com.example.vpnygg.data.LogComponent
import com.example.vpnygg.data.LogLevel
import com.example.vpnygg.data.MappingStatus
import com.example.vpnygg.data.ProxyBinding
import com.example.vpnygg.data.RoutingMode
import com.example.vpnygg.data.RuntimeSnapshot
import com.example.vpnygg.data.SecretCipher
import com.example.vpnygg.data.Transport
import com.example.vpnygg.data.YggEndpoint
import com.example.vpnygg.data.YggConfig
import com.example.vpnygg.engines.MihomoController
import com.example.vpnygg.engines.TunLease
import com.example.vpnygg.engines.YggstackClient
import com.example.vpnygg.engines.YggstackInfo
import com.example.vpnygg.net.Dialer
import com.example.vpnygg.net.DirectDialer
import com.example.vpnygg.net.PortAllocator
import com.example.vpnygg.net.PortForwardManager
import com.example.vpnygg.net.Socks5Dialer
import com.example.vpnygg.subscription.RuntimeConfigException
import com.example.vpnygg.subscription.RuntimeConfigGenerator
import com.example.vpnygg.util.Validation
import com.example.vpnygg.util.hexToBytes
import com.example.vpnygg.ygg.YggKeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

class RuntimeOrchestrator(
    private val context: Context,
    private val repository: AppRepository,
    private val secretCipher: SecretCipher,
    private val bridge: YggstackClient,
    private val forwards: PortForwardManager,
    private val mihomo: MihomoController,
    private val scope: CoroutineScope,
) {
    private val mutex = Mutex()
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    // Bounded retries for a failed recovery after a network handover.
    // Accessed only while holding `mutex`.
    private var recoveryAttempts = 0

    suspend fun ensureIdentity(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val state = repository.current()
            val config = state.yggConfig
            if (config.privateKeyEncrypted.isNotBlank()) {
                val privateKey = secretCipher.decrypt(config.privateKeyEncrypted)
                if (privateKey.length == 128 && (config.publicKey.isBlank() || config.address.isBlank())) {
                    val publicKey = privateKey.takeLast(64)
                    val seed = privateKey.take(64).hexToBytes()
                    val pub = publicKey.hexToBytes()
                    val key = YggKeyGenerator.fromSeed(seed, pub)
                    repository.mutate {
                        it.copy(
                            yggConfig = it.yggConfig.copy(
                                publicKey = key.publicKeyHex,
                                address = key.address,
                                updatedAt = System.currentTimeMillis(),
                            ),
                        )
                    }
                    repository.log(LogComponent.APP, LogLevel.INFO, "Yggdrasil-адрес восстановлен из ключа")
                }
                return@withContext Result.success(Unit)
            }
            val key = YggKeyGenerator.generate()
            val sealed = secretCipher.encrypt(key.privateKeyHex)
            if (sealed.isBlank()) {
                return@withContext Result.failure(
                    IllegalStateException("Не удалось защитить ключ через Android Keystore"),
                )
            }
            repository.mutate {
                it.copy(
                    yggConfig = it.yggConfig.copy(
                        privateKeyEncrypted = sealed,
                        publicKey = key.publicKeyHex,
                        address = key.address,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
            repository.log(
                LogComponent.SECURITY,
                LogLevel.SUCCESS,
                "Сгенерирован новый Ed25519-ключ Yggdrasil; приватная часть зашифрована Android Keystore",
            )
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Replaces the Yggdrasil identity with a fresh Ed25519 key pair. The old
     * address stops working immediately, so an active session must be stopped
     * first to make the consequence explicit to the user.
     */
    suspend fun regenerateIdentity(): Result<Unit> = withContext(Dispatchers.IO) {
        if (repository.current().runtime.startedAt != 0L) {
            return@withContext Result.failure(
                IllegalStateException("Сначала остановите сессию: смена ключа изменит Yggdrasil-адрес"),
            )
        }
        try {
            val key = YggKeyGenerator.generate()
            val sealed = secretCipher.encrypt(key.privateKeyHex)
            if (sealed.isBlank()) {
                return@withContext Result.failure(
                    IllegalStateException("Не удалось защитить ключ через Android Keystore"),
                )
            }
            repository.mutate {
                it.copy(
                    yggConfig = it.yggConfig.copy(
                        privateKeyEncrypted = sealed,
                        publicKey = key.publicKeyHex,
                        address = key.address,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
            repository.log(
                LogComponent.SECURITY,
                LogLevel.SUCCESS,
                "Сгенерирован новый Ed25519-ключ Yggdrasil; приватная часть зашифрована Android Keystore",
            )
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Starts the selected mode.
     *
     * [tunProvider] is required for modes that use the Android VPN interface
     * (CLASH and CLASH_VIA_YGG). It is invoked only after Yggstack and the
     * loopback forwards are ready, so initial Yggdrasil peer DNS/connections
     * are established before the TUN takes over the default route. Mihomo then
     * attaches the interface and protects its own sockets.
     */
    suspend fun start(
        tunProvider: (() -> TunLease)? = null,
        protect: (Int) -> Boolean = { true },
    ): Result<Unit> = mutex.withLock {
        _busy.value = true
        recoveryAttempts = 0
        try {
            val state = repository.current()
            // A repeated start (or a mode switch) must never leave stale
            // loopback listeners or native engines behind.
            releaseResources()
            when (state.settings.mode) {
                AppMode.CLASH -> {
                    if (tunProvider == null) {
                        return@withLock failClash("VPN-интерфейс не создан. Разрешите VPN-подключение.")
                    }
                    startClash(
                        state.profiles.selected(state.settings.selectedProfileId),
                        tunProvider,
                        protect,
                    )
                }
                AppMode.YGGDRASIL -> {
                    if (tunProvider == null) {
                        return@withLock failYgg("VPN-интерфейс не создан. Разрешите VPN-подключение.")
                    }
                    startYggOnly(tunProvider, protect)
                }
                AppMode.CLASH_VIA_YGG -> {
                    if (tunProvider == null) {
                        return@withLock failCombined("VPN-интерфейс не создан. Разрешите VPN-подключение.")
                    }
                    startCombined(tunProvider, protect)
                }
            }
        } finally {
            _busy.value = false
        }
    }

    private suspend fun failClash(message: String): Result<Unit> {
        updateRuntime { it.copy(mihomoState = ComponentState.ERROR, mihomoError = message) }
        repository.log(LogComponent.APP, LogLevel.ERROR, message)
        return Result.failure(IllegalStateException(message))
    }

    private suspend fun failYgg(message: String): Result<Unit> {
        updateRuntime { it.copy(yggState = ComponentState.ERROR, yggError = message) }
        repository.log(LogComponent.APP, LogLevel.ERROR, message)
        return Result.failure(IllegalStateException(message))
    }

    private suspend fun startClash(
        profile: ClashProfile?,
        tunProvider: () -> TunLease,
        protect: (Int) -> Boolean,
    ): Result<Unit> {
        if (profile == null) {
            val message = "Не выбран Clash-профиль. Импортируйте подписку и выберите профиль."
            updateRuntime { it.copy(mode = AppMode.CLASH, mihomoState = ComponentState.ERROR, mihomoError = message) }
            repository.log(LogComponent.APP, LogLevel.ERROR, message)
            return Result.failure(IllegalStateException(message))
        }
        if (profile.originalConfig.isBlank()) {
            val message = "Профиль «${profile.name}» пуст. Обновите подписку."
            updateRuntime { it.copy(mode = AppMode.CLASH, mihomoState = ComponentState.ERROR, mihomoError = message) }
            return Result.failure(IllegalStateException(message))
        }
        val routingMode = repository.current().settings.routingMode
        repository.log(
            LogComponent.APP,
            LogLevel.INFO,
            "Запуск режима Clash Meta (${if (routingMode == RoutingMode.GLOBAL) "общий" else "по правилам"})",
        )
        updateRuntime {
            it.copy(
                mode = AppMode.CLASH,
                mihomoState = ComponentState.STARTING,
                mihomoError = "",
                yggState = ComponentState.STOPPED,
                startedAt = System.currentTimeMillis(),
                activeForwardPorts = emptyMap(),
            )
        }
        val file = runCatching {
            mihomo.writeRuntime(
                profile.originalConfig,
                routingMode = if (routingMode == RoutingMode.GLOBAL) "global" else "rule",
            )
        }.getOrElse { e ->
            val message = "Не удалось подготовить конфигурацию Mihomo: ${e.message}"
            updateRuntime { it.copy(mihomoState = ComponentState.ERROR, mihomoError = message) }
            repository.log(LogComponent.MIHOMO, LogLevel.ERROR, message)
            return Result.failure(e)
        }
        updateRuntime { it.copy(runtimeConfigPath = file.absolutePath) }
        return mihomo.start(tunProvider, protect).fold(
            onSuccess = {
                updateRuntime { it.copy(mihomoState = ComponentState.RUNNING, mihomoError = "") }
                repository.log(LogComponent.MIHOMO, LogLevel.SUCCESS, "Mihomo запущен")
                Result.success(Unit)
            },
            onFailure = { error ->
                val message = error.message ?: "Ошибка запуска Mihomo"
                updateRuntime { it.copy(mihomoState = ComponentState.ERROR, mihomoError = message) }
                repository.log(LogComponent.MIHOMO, LogLevel.ERROR, message)
                Result.failure(error)
            },
        )
    }

    private suspend fun startYggOnly(
        tunProvider: () -> TunLease,
        protect: (Int) -> Boolean,
    ): Result<Unit> {
        val state = repository.current()
        ensureIdentity().getOrElse { e ->
            val message = "Yggdrasil: ${e.message}"
            updateRuntime { it.copy(mode = AppMode.YGGDRASIL, yggState = ComponentState.ERROR, yggError = message) }
            repository.log(LogComponent.YGGSTACK, LogLevel.ERROR, message)
            return Result.failure(e)
        }
        updateRuntime {
            it.copy(
                mode = AppMode.YGGDRASIL,
                yggState = ComponentState.STARTING,
                yggError = "",
                mihomoState = ComponentState.STARTING,
                mihomoError = "",
                startedAt = System.currentTimeMillis(),
                activeForwardPorts = emptyMap(),
            )
        }
        repository.log(
            LogComponent.YGGSTACK,
            LogLevel.INFO,
            "Запуск Yggstack (пиров: ${state.yggConfig.peers.count { it.enabled }})",
        )
        val info = startBridge(state.yggConfig)
        if (info.isFailure) {
            val message = info.exceptionOrNull()?.message ?: "Не удалось запустить Yggstack"
            updateRuntime { it.copy(yggState = ComponentState.ERROR, yggError = message, mihomoState = ComponentState.ERROR) }
            repository.log(LogComponent.YGGSTACK, LogLevel.ERROR, message)
            return Result.failure(info.exceptionOrNull() ?: IllegalStateException(message))
        }
        updateRuntime { it.copy(yggState = ComponentState.RUNNING, yggError = "") }
        startManualForwards()
        repository.log(
            LogComponent.YGGSTACK,
            LogLevel.SUCCESS,
            "Yggstack запущен. Адрес: ${repository.current().yggConfig.address.ifBlank { "не получен" }}",
        )

        // Occupy VPN channel with a minimal Mihomo TUN so Yggstack sockets are
        // protected and the session behaves like a real VPN (user-requested).
        val file = runCatching { mihomo.writeRuntime(buildDirectRuntimeYaml()) }.getOrElse { e ->
            val message = "Не удалось подготовить конфигурацию Mihomo: ${e.message}"
            updateRuntime { it.copy(mihomoState = ComponentState.ERROR, mihomoError = message) }
            repository.log(LogComponent.MIHOMO, LogLevel.ERROR, message)
            return Result.failure(e)
        }
        updateRuntime { it.copy(runtimeConfigPath = file.absolutePath) }
        return mihomo.start(tunProvider, protect).fold(
            onSuccess = {
                updateRuntime { it.copy(mihomoState = ComponentState.RUNNING, mihomoError = "") }
                repository.log(LogComponent.MIHOMO, LogLevel.SUCCESS, "Mihomo запущен (режим Yggdrasil, VPN-канал активен)")
                Result.success(Unit)
            },
            onFailure = { error ->
                val message = error.message ?: "Ошибка запуска Mihomo"
                updateRuntime { it.copy(mihomoState = ComponentState.ERROR, mihomoError = message) }
                repository.log(LogComponent.MIHOMO, LogLevel.ERROR, message)
                Result.failure(error)
            },
        )
    }

    private suspend fun startCombined(
        tunProvider: () -> TunLease,
        protect: (Int) -> Boolean,
    ): Result<Unit> {
        val state = repository.current()
        val profile = state.profiles.selected(state.settings.selectedProfileId)
            ?: return failCombined("Не выбран Clash-профиль для режима через Yggdrasil")
        if (profile.originalConfig.isBlank()) {
            return failCombined("Профиль «${profile.name}» пуст. Обновите подписку.")
        }
        val activeBindings = state.bindings.filter { it.profileId == profile.id && it.enabled }
        if (activeBindings.isEmpty()) {
            return failCombined(
                "В профиле «${profile.name}» нет включённых привязок к Yggdrasil endpoint. " +
                    "Создайте привязку в разделе «Маршруты».",
            )
        }
        if (!state.yggConfig.socksEnabled || state.yggConfig.socksPort !in 1..65535) {
            return failCombined(
                "Для режима «Clash через Yggdrasil» включите локальный SOCKS5 " +
                    "в настройках Yggdrasil: через него работают локальные пробросы.",
            )
        }
        val missingEndpoint = activeBindings.firstOrNull { binding ->
            state.endpoints.none { it.id == binding.endpointId && it.enabled }
        }
        if (missingEndpoint != null) {
            return failCombined(
                "Для прокси «${missingEndpoint.proxyName}» endpoint удалён или отключён. " +
                    "Исправьте привязку перед запуском.",
            )
        }
        ensureIdentity().getOrElse { e ->
            return failCombined("Yggdrasil: ${e.message}")
        }
        updateRuntime {
            it.copy(
                mode = AppMode.CLASH_VIA_YGG,
                yggState = ComponentState.STARTING,
                mihomoState = ComponentState.STOPPED,
                yggError = "",
                mihomoError = "",
                startedAt = System.currentTimeMillis(),
                activeForwardPorts = emptyMap(),
            )
        }
        repository.log(LogComponent.APP, LogLevel.INFO, "Запуск режима Clash Meta через Yggdrasil")

        val bridgeResult = startBridge(state.yggConfig)
        if (bridgeResult.isFailure) {
            val message = bridgeResult.exceptionOrNull()?.message ?: "Не удалось запустить Yggstack"
            updateRuntime { it.copy(yggState = ComponentState.ERROR, yggError = message) }
            repository.log(LogComponent.YGGSTACK, LogLevel.ERROR, message)
            return Result.failure(bridgeResult.exceptionOrNull()!!)
        }
        updateRuntime { it.copy(yggState = ComponentState.RUNNING, yggError = "") }
        repository.log(LogComponent.YGGSTACK, LogLevel.SUCCESS, "Yggstack готов, создаю локальные пробросы")

        try {
            val prepared = prepareEndpointsAndForwards()
            val updatedState = repository.current()
            val result = RuntimeConfigGenerator.generate(
                profile = profile,
                bindings = updatedState.bindings,
                endpoints = updatedState.endpoints,
                localPorts = prepared,
            )
            val issueBindings = result.issues.map { issue ->
                issue.bindingId to issue.status
            }.toMap()
            if (issueBindings.isNotEmpty()) {
                repository.mutate { s ->
                    s.copy(
                        bindings = s.bindings.map { b ->
                            val status = issueBindings[b.id]
                            if (status != null) b.copy(mappingStatus = status) else b
                        },
                    )
                }
                val message = result.issues.joinToString("; ") { it.message }
                throw RuntimeConfigException(message)
            }
            result.warnings.forEach {
                repository.log(LogComponent.SUBSCRIPTION, LogLevel.WARN, it)
            }
            repository.mutate { s ->
                s.copy(
                    bindings = s.bindings.map { b ->
                        if (b.profileId == profile.id && b.enabled) {
                            b.copy(mappingStatus = MappingStatus.OK)
                        } else {
                            b
                        }
                    },
                )
            }
            val routingMode = updatedState.settings.routingMode
            val file = mihomo.writeRuntime(
                result.yaml,
                routingMode = if (routingMode == RoutingMode.GLOBAL) "global" else "rule",
            )
            updateRuntime {
                it.copy(
                    runtimeConfigPath = file.absolutePath,
                    mihomoState = ComponentState.STARTING,
                    activeForwardPorts = prepared,
                )
            }
            repository.log(
                LogComponent.MIHOMO,
                LogLevel.INFO,
                "Runtime-конфигурация подготовлена: изменено прокси ${result.modifiedProxies}, " +
                    "локальных пробросов ${prepared.size}",
            )
            return mihomo.start(tunProvider, protect).fold(
                onSuccess = {
                    updateRuntime { it.copy(mihomoState = ComponentState.RUNNING, mihomoError = "") }
                    repository.log(LogComponent.MIHOMO, LogLevel.SUCCESS, "Mihomo запущен через Yggdrasil")
                    Result.success(Unit)
                },
                onFailure = { error ->
                    // Keep Yggstack and verified forwards alive for
                    // diagnostics, but make it explicit that the VPN core is
                    // not running. Never fall back to the public address.
                    val message = error.message ?: "Ошибка запуска Mihomo"
                    updateRuntime { it.copy(mihomoState = ComponentState.ERROR, mihomoError = message) }
                    repository.log(LogComponent.MIHOMO, LogLevel.ERROR, message)
                    repository.log(
                        LogComponent.APP,
                        LogLevel.WARN,
                        "Yggstack и пробросы оставлены запущенными для диагностики. " +
                            "Переключения на исходный публичный адрес не выполнено.",
                    )
                    Result.failure(error)
                },
            )
        } catch (e: Exception) {
            val message = e.message ?: "Не удалось создать пробросы"
            forwards.stopAll()
            bridge.stop()
            repository.log(LogComponent.PORT_FORWARD, LogLevel.ERROR, message)
            updateRuntime {
                it.copy(
                    yggState = ComponentState.ERROR,
                    mihomoState = ComponentState.ERROR,
                    yggError = message,
                    mihomoError = "Mihomo не запущен: локальные пробросы не готовы",
                    activeForwardPorts = emptyMap(),
                )
            }
            return Result.failure(e)
        }
    }

    /**
     * One local listener per unique (endpoint, remote port). Several proxies
     * that resolve to the same Ygg host and the same subscription port share
     * the same forward. Result is keyed by binding id.
     */
    private suspend fun prepareEndpointsAndForwards(): Map<String, Int> {
        val state = repository.current()
        val profileId = state.settings.selectedProfileId
        val profile = state.profiles.selected(profileId)
            ?: throw RuntimeConfigException("Не выбран Clash-профиль")
        val activeBindings = state.bindings.filter { it.profileId == profileId && it.enabled }
        val result = mutableMapOf<String, Int>()
        val forwardByTarget = mutableMapOf<String, Int>() // dedupe key -> local port
        val dialer = bridgeDialer()

        for (binding in activeBindings) {
            val endpoint = repository.current().endpoints.firstOrNull { it.id == binding.endpointId }
                ?: throw RuntimeConfigException("Endpoint для прокси «${binding.proxyName}» не найден")
            if (!endpoint.enabled) {
                throw RuntimeConfigException("Endpoint «${endpoint.name}» отключён")
            }
            if (endpoint.transport != Transport.TCP) {
                throw RuntimeConfigException(
                    "Endpoint «${endpoint.name}» использует UDP. В MVP поддержан только TCP-проброс.",
                )
            }
            if (!Validation.isYggdrasilIpv6(endpoint.yggIpv6)) {
                throw RuntimeConfigException(
                    "Endpoint «${endpoint.name}»: адрес ${endpoint.yggIpv6} не является Yggdrasil IPv6 (200::/7)",
                )
            }

            val remotePort = resolveRemotePort(endpoint, binding, profile)
            if (!Validation.isValidPort(remotePort)) {
                throw RuntimeConfigException(
                    "Для прокси «${binding.proxyName}» не определён порт удалённого inbound. " +
                        "Проверьте порт прокси в подписке.",
                )
            }

            val dedupeKey = "${endpoint.id}|${endpoint.yggIpv6.lowercase()}|$remotePort|${endpoint.transport}"
            val existing = forwardByTarget[dedupeKey]
            if (existing != null) {
                result[binding.id] = existing
                continue
            }

            var localPort = endpoint.localPort.takeIf { it in 1024..65535 && isPortFree(it) && endpoint.remotePort == remotePort }
            if (localPort == null) {
                localPort = PortAllocator.findFreePort()
                    ?: throw RuntimeConfigException("Не удалось назначить локальный порт для «${endpoint.name}»")
            }
            val forwardKey = "binding:${binding.id}:${endpoint.id}:$remotePort"
            val started = forwards.start(
                key = forwardKey,
                preferredPort = localPort,
                remoteHost = endpoint.yggIpv6,
                remotePort = remotePort,
                dialer = dialer,
            ).getOrElse { e ->
                throw RuntimeConfigException(
                    "Проброс для «${binding.proxyName}» → «${endpoint.name}»: ${e.message}",
                )
            }
            if (!forwards.awaitListening(started)) {
                forwards.stop(forwardKey)
                throw RuntimeConfigException(
                    "Локальный порт 127.0.0.1:$started для «${binding.proxyName}» не принимает соединения",
                )
            }
            // Keep legacy localPort on endpoint only when it's a single fixed-port endpoint.
            if (endpoint.remotePort == remotePort) {
                repository.mutate { s ->
                    s.copy(
                        endpoints = s.endpoints.map { ep ->
                            if (ep.id == endpoint.id) ep.copy(localPort = started) else ep
                        },
                    )
                }
            }
            forwardByTarget[dedupeKey] = started
            result[binding.id] = started
            repository.log(
                LogComponent.PORT_FORWARD,
                LogLevel.SUCCESS,
                "Проброс «${binding.proxyName}»: 127.0.0.1:$started → [${endpoint.yggIpv6}]:$remotePort (через Ygg)",
            )
        }
        return result
    }

    private fun resolveRemotePort(
        endpoint: YggEndpoint,
        binding: ProxyBinding,
        profile: ClashProfile,
    ): Int {
        if (endpoint.remotePort in 1..65535) return endpoint.remotePort
        if (binding.originalPort in 1..65535) return binding.originalPort
        val proxy = profile.proxies.firstOrNull { it.stableKey == binding.proxyStableKey }
        return proxy?.port ?: 0
    }

    private suspend fun startManualForwards() {
        val state = repository.current()
        state.manualForwards.filter { it.enabled }.forEach { forward ->
            val port = PortAllocator.findFreePort(forward.localPort) ?: return@forEach
            val isYgg = Validation.isYggdrasilIpv6(forward.remoteAddress)
            val dialer = if (isYgg) bridgeDialer() else DirectDialer()
            forwards.start(
                key = manualKey(forward.id),
                preferredPort = port,
                remoteHost = forward.remoteAddress,
                remotePort = forward.remotePort,
                dialer = dialer,
            ).onSuccess { actual ->
                repository.mutate { s ->
                    s.copy(
                        manualForwards = s.manualForwards.map {
                            if (it.id == forward.id) it.copy(localPort = actual) else it
                        },
                    )
                }
            }.onFailure { e ->
                repository.log(
                    LogComponent.PORT_FORWARD,
                    LogLevel.ERROR,
                    "Ручной проброс «${forward.name}»: ${e.message}",
                )
            }
        }
    }

    suspend fun stop(): Result<Unit> = mutex.withLock {
        _busy.value = true
        recoveryAttempts = 0
        try {
            repository.log(LogComponent.APP, LogLevel.INFO, "Остановка компонентов")
            // Reverse order: Mihomo -> forwards -> Yggstack.
            mihomo.stop()
            forwards.stopAll()
            bridge.stop()
            updateRuntime {
                it.copy(
                    yggState = ComponentState.STOPPED,
                    mihomoState = ComponentState.STOPPED,
                    yggError = "",
                    mihomoError = "",
                    activeForwardPorts = emptyMap(),
                    startedAt = 0L,
                )
            }
            repository.log(LogComponent.APP, LogLevel.SUCCESS, "Все компоненты остановлены, локальные порты освобождены")
            Result.success(Unit)
        } finally {
            _busy.value = false
        }
    }

    /**
     * Synchronous emergency teardown for [android.app.Service.onDestroy] and
     * process shutdown. It is safe to call at any time; the suspend [stop]
     * adds state persistence and logging on top.
     */
    fun releaseResources() {
        runCatching { mihomo.stop() }
        runCatching { forwards.stopAll() }
        runCatching { bridge.stop() }
    }

    suspend fun startManualForward(id: String): Result<Int> = mutex.withLock {
        val forward = repository.current().manualForwards.firstOrNull { it.id == id }
            ?: return Result.failure(IllegalArgumentException("Проброс не найден"))
        if (!Validation.isValidPort(forward.remotePort)) {
            return Result.failure(IllegalArgumentException("Некорректный удалённый порт"))
        }
        if (!Validation.isValidHost(forward.remoteAddress)) {
            return Result.failure(IllegalArgumentException("Некорректный адрес назначения"))
        }
        val isYgg = Validation.isYggdrasilIpv6(forward.remoteAddress)
        if (isYgg && !bridge.isRunning()) {
            return Result.failure(IllegalStateException("Для Yggdrasil-адреса сначала запустите Yggstack"))
        }
        val dialer = if (isYgg) bridgeDialer() else DirectDialer()
        val localPort = PortAllocator.findFreePort(forward.localPort)
            ?: return Result.failure(IllegalStateException("Нет свободного локального порта"))
        forwards.start(
            manualKey(forward.id),
            localPort,
            forward.remoteAddress,
            forward.remotePort,
            dialer,
        ).map { actual ->
            repository.mutate { s ->
                s.copy(
                    manualForwards = s.manualForwards.map {
                        if (it.id == id) it.copy(localPort = actual, enabled = true) else it
                    },
                )
            }
            repository.log(
                LogComponent.PORT_FORWARD,
                LogLevel.SUCCESS,
                "Ручной проброс «${forward.name}»: 127.0.0.1:$actual → " +
                    "[${forward.remoteAddress}]:${forward.remotePort}",
            )
            actual
        }
    }

    suspend fun stopManualForward(id: String): Unit {
        forwards.stop(manualKey(id))
        repository.mutate { s ->
            s.copy(
                manualForwards = s.manualForwards.map { forward: com.example.vpnygg.data.ManualForward ->
                    if (forward.id == id) forward.copy(enabled = false) else forward
                },
            )
        }
    }

    suspend fun checkEndpoint(endpoint: YggEndpoint): CheckResult = withContext(Dispatchers.IO) {
        if (!Validation.isYggdrasilIpv6(endpoint.yggIpv6)) {
            return@withContext CheckResult(
                CheckState.FAILED,
                "Адрес endpoint не является Yggdrasil IPv6 (200::/7)",
            )
        }

        val port = resolveEndpointCheckPort(endpoint)
        if (port == null) {
            return@withContext CheckResult(
                CheckState.WARNING,
                "Не задан порт для проверки. Укажите порт в привязанном прокси подписки " +
                    "(или запустите совместный режим — порт берётся из подписки автоматически).",
            )
        }

        if (!bridge.isRunning()) {
            return@withContext CheckResult(
                CheckState.WARNING,
                "Yggstack не запущен. Запустите режим «Только Ygg» или «Совместный», " +
                    "затем повторите проверку — прямой доступ к Ygg IPv6 без Yggstack невозможен.",
                "Цель проверки: [${endpoint.yggIpv6}]:$port",
            )
        }

        val dialer = bridgeDialer()
        val started = System.currentTimeMillis()
        repeat(2) {
            try {
                dialer.connect(endpoint.yggIpv6, port, 4_000).use {
                    return@withContext CheckResult(
                        CheckState.OK,
                        "TCP-соединение установлено за ${System.currentTimeMillis() - started} мс",
                        "[${endpoint.yggIpv6}]:$port",
                    )
                }
            } catch (e: Exception) {
                if (it == 1) {
                    return@withContext CheckResult(
                        CheckState.FAILED,
                        "Удалённый endpoint недоступен: ${e.message ?: e.javaClass.simpleName}",
                        "[${endpoint.yggIpv6}]:$port",
                    )
                }
            }
        }
        CheckResult(CheckState.FAILED, "Удалённый endpoint недоступен", "[${endpoint.yggIpv6}]:$port")
    }

    private fun resolveEndpointCheckPort(endpoint: YggEndpoint): Int? {
        if (endpoint.remotePort in 1..65535) return endpoint.remotePort
        val state = repository.current()
        val binding = state.bindings.firstOrNull { it.endpointId == endpoint.id && it.enabled }
            ?: state.bindings.firstOrNull { it.endpointId == endpoint.id }
            ?: return null
        if (binding.originalPort in 1..65535) return binding.originalPort
        val profile = state.profiles.firstOrNull { it.id == binding.profileId } ?: return null
        val proxy = profile.proxies.firstOrNull { it.stableKey == binding.proxyStableKey }
        return proxy?.port?.takeIf { it in 1..65535 }
    }

    fun localPortCheck(port: Int): CheckResult {
        if (port !in 1..65535) return CheckResult(CheckState.IDLE, "Порт не назначен")
        return if (forwards.isListening(port)) {
            CheckResult(CheckState.OK, "127.0.0.1:$port принимает соединения")
        } else {
            CheckResult(CheckState.FAILED, "127.0.0.1:$port не отвечает")
        }
    }

    private suspend fun startBridge(config: YggConfig): Result<YggstackInfo> {
        val privateKey = secretCipher.decrypt(config.privateKeyEncrypted)
        if (privateKey.length != 128) {
            return Result.failure(
                IllegalStateException("Приватный ключ Yggdrasil недоступен или повреждён. Сгенерируйте новый ключ."),
            )
        }
        val result = withContext(Dispatchers.IO) { bridge.start(config, privateKey) }
        result.onSuccess { info ->
            if (!info.address.isNullOrBlank()) {
                repository.mutate { s ->
                    s.copy(
                        yggConfig = s.yggConfig.copy(
                            address = info.address,
                            publicKey = info.publicKey ?: s.yggConfig.publicKey,
                        ),
                    )
                }
            }
        }
        return result
    }

    fun bridgeDialer(): Dialer {
        val config = repository.current().yggConfig
        return Socks5Dialer("127.0.0.1", config.socksPort)
    }

    fun isYggstackAvailable(): Boolean = bridge.isAvailable

    private suspend fun failCombined(message: String): Result<Unit> {
        updateRuntime {
            it.copy(
                mode = AppMode.CLASH_VIA_YGG,
                mihomoState = ComponentState.ERROR,
                yggState = ComponentState.STOPPED,
                mihomoError = message,
                yggError = "",
                activeForwardPorts = emptyMap(),
            )
        }
        repository.log(LogComponent.APP, LogLevel.ERROR, message)
        return Result.failure(IllegalStateException(message))
    }

    private suspend fun updateRuntime(transform: (RuntimeSnapshot) -> RuntimeSnapshot) {
        repository.mutate { it.copy(runtime = transform(it.runtime)) }
    }

    private fun isPortFree(port: Int): Boolean = PortAllocator.findFreePort(port) == port

    fun onNetworkChanged() {
        val runtime = repository.current().runtime
        if (runtime.startedAt == 0L || runtime.mode == AppMode.CLASH) return
        scope.launch {
            recoverAfterNetworkChange()
        }
    }

    /**
     * Recovers the combined session after a Wi-Fi/cellular handover.
     *
     * Restarting the whole native engine on every radio event used to be both
     * slow and counterproductive: Yggdrasil then starts a fresh exponential
     * peer backoff, which is exactly the 5-10 minute gap without VPN. If the
     * engine is still alive we only reset that backoff via retryPeersNow();
     * local forwards and Mihomo/TUN keep working, so traffic resumes at once.
     */
    private suspend fun recoverAfterNetworkChange() {
        val state = repository.current()
        if (state.runtime.startedAt == 0L || state.runtime.mode == AppMode.CLASH) return
        if (!state.settings.autoReconnect) {
            repository.log(
                LogComponent.YGGSTACK,
                LogLevel.WARN,
                "Смена сети: автореконнект отключён, восстановление пропущено",
            )
            return
        }
        if (!bridge.isRunning()) {
            repository.log(
                LogComponent.YGGSTACK,
                LogLevel.WARN,
                "Смена сети: Yggstack недоступен, перезапуск",
            )
            restartBridge("Смена сети: перезапуск Yggstack")
            return
        }

        repository.log(
            LogComponent.YGGSTACK,
            LogLevel.INFO,
            "Смена сети: сброс backoff пиров Yggdrasil",
        )
        var requested = false
        repeat(3) { attempt ->
            if (bridge.retryPeersNow()) requested = true
            if (attempt < 2) delay(1_500)
        }
        updateRuntime { it.copy(yggState = ComponentState.RUNNING, yggError = "") }
        if (requested) {
            repository.log(
                LogComponent.YGGSTACK,
                LogLevel.SUCCESS,
                "Смена сети: пиры Yggdrasil переподключены",
            )
        } else {
            repository.log(
                LogComponent.YGGSTACK,
                LogLevel.WARN,
                "Смена сети: не удалось опросить пиры, перезапуск Yggstack",
            )
            restartBridge("Смена сети: перезапуск Yggstack")
        }
    }

    private suspend fun restartBridge(reason: String) {
        // Serialize with start/stop to avoid racing with session teardown/start.
        mutex.withLock {
            val state = repository.current()
            val runtime = state.runtime
            if (runtime.startedAt == 0L || runtime.mode == AppMode.CLASH) return
            if (_busy.value) return
            _busy.value = true
            try {
                updateRuntime { it.copy(yggState = ComponentState.RECONNECTING, yggError = "") }
                repository.log(LogComponent.YGGSTACK, LogLevel.INFO, reason)
                runCatching { bridge.stop() }

                val started = startBridge(state.yggConfig)
                if (started.isFailure) {
                    val message = started.exceptionOrNull()?.message ?: "Не удалось перезапустить Yggstack"
                    updateRuntime { it.copy(yggState = ComponentState.ERROR, yggError = message) }
                    repository.log(LogComponent.YGGSTACK, LogLevel.ERROR, message)
                    // One network event is not enough during a long handover.
                    // Retry a few times while the session is active instead of
                    // leaving the user without VPN until they toggle it manually.
                    if (recoveryAttempts < 3) {
                        recoveryAttempts++
                        val delayMs = 3_000L * recoveryAttempts
                        scope.launch {
                            delay(delayMs)
                            val current = repository.current().runtime
                            if (current.startedAt != 0L && current.mode != AppMode.CLASH) {
                                restartBridge("$reason: повторная попытка")
                            }
                        }
                    } else {
                        repository.log(
                            LogComponent.YGGSTACK,
                            LogLevel.ERROR,
                            "Смена сети: повторные попытки исчерпаны, остановите и включите сеанс вручную",
                        )
                    }
                    return
                }
                // A fresh native engine also has a backoff; kick it immediately.
                repeat(2) {
                    bridge.retryPeersNow()
                    delay(1_000)
                }
                recoveryAttempts = 0
                updateRuntime { it.copy(yggState = ComponentState.RUNNING, yggError = "") }
                repository.log(LogComponent.YGGSTACK, LogLevel.SUCCESS, "Yggstack переподключён")
            } finally {
                _busy.value = false
            }
        }
    }

    fun runtimeDiagnostics(): DiagnosticsSnapshot = repository.current().diagnostics

    private fun endpointKey(id: String): String = "endpoint:$id"
    private fun manualKey(id: String): String = "manual:$id"

    /**
     * Minimal config used to own the Android TUN in Ygg-only mode.
     *
     * The TUN still captures app traffic (the VPN channel is occupied on
     * purpose) and routes it DIRECT. DNS must stay enabled with real IPs:
     *  - `redir-host` (not `fake-ip`) because Yggstack resolves peer
     *    hostnames itself and must receive real addresses it can dial;
     *  - disabling DNS made mihomo hijack queries to 172.19.0.2 but never
     *    answer them, which broke app DNS and Yggstack peer reconnects;
     *  - IPv6 is off because most mobile networks have no working IPv6, and
     *    AAAA-first attempts only add timeouts.
     *
     * The nameservers are taken from the underlying network first: public
     * resolvers are often blocked by mobile ISPs, and this config must keep
     * DNS working for both apps and Yggstack peer reconnect resolution.
     */
    private fun buildDirectRuntimeYaml(): String {
        val nameservers = activeDnsServers()
        return buildString {
            appendLine("mixed-port: 0")
            appendLine("allow-lan: false")
            appendLine("mode: rule")
            appendLine("log-level: info")
            appendLine("ipv6: false")
            appendLine("proxies: []")
            appendLine("proxy-groups:")
            appendLine("  - name: GLOBAL")
            appendLine("    type: select")
            appendLine("    proxies:")
            appendLine("      - DIRECT")
            appendLine("rules:")
            appendLine("  - MATCH,DIRECT")
            appendLine("dns:")
            appendLine("  enable: true")
            appendLine("  ipv6: false")
            appendLine("  enhanced-mode: redir-host")
            appendLine("  nameserver:")
            nameservers.forEach { appendLine("    - $it") }
            appendLine("  fallback:")
            appendLine("    - 1.0.0.1")
            appendLine("    - 8.8.4.4")
        }
    }

    private fun activeDnsServers(): List<String> {
        val fromSystem = runCatching {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager
                ?: return@runCatching emptyList()
            val network = manager.activeNetwork ?: return@runCatching emptyList()
            manager.getLinkProperties(network)?.dnsServers
                ?.mapNotNull { it.hostAddress }
                ?.filter { address -> address.contains('.') && !address.contains(':') }
                .orEmpty()
        }.getOrDefault(emptyList())
        return (fromSystem + listOf("1.1.1.1", "8.8.8.8", "77.88.8.8"))
            .filter { it.isNotBlank() }
            .distinct()
            .take(4)
    }
}

private fun List<ClashProfile>.selected(id: String): ClashProfile? =
    firstOrNull { it.id == id } ?: firstOrNull()
