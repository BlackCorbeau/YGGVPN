package com.example.vpnygg.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.vpnygg.VPNYGGApplication
import com.example.vpnygg.data.AppMode
import com.example.vpnygg.data.AppState
import com.example.vpnygg.data.ComponentState
import com.example.vpnygg.data.LogComponent
import com.example.vpnygg.data.LogLevel
import com.example.vpnygg.data.ManualForward
import com.example.vpnygg.data.MappingStatus
import com.example.vpnygg.data.Peer
import com.example.vpnygg.data.CoreProxy
import com.example.vpnygg.data.ProxyBinding
import com.example.vpnygg.data.ProxyInfo
import com.example.vpnygg.data.ProxyStatus
import com.example.vpnygg.data.Transport
import com.example.vpnygg.data.YggEndpoint
import com.example.vpnygg.runtime.ReportExporter
import com.example.vpnygg.service.VpnSessionService
import com.example.vpnygg.util.Ids
import com.example.vpnygg.util.Validation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Single source of truth for the Compose UI. All long-running work is
 * delegated to the managers in [VPNYGGApplication]; this class only validates
 * user input, persists state and reports messages.
 */
class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as VPNYGGApplication
    private val repository = app.repository

    val state: StateFlow<AppState> = repository.state
    val busy: StateFlow<Boolean> = app.orchestrator.busy

    val mihomoCoreAvailable: Boolean get() = app.mihomo.isNativeCoreBundled()
    val mihomoAvailabilityError: String get() = app.mihomo.availabilityError()
    val yggstackAvailable: Boolean get() = app.bridge.isAvailable
    val yggstackAvailabilityError: String get() = app.bridge.availabilityError

    private val _messages = MutableSharedFlow<String>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _proxyList = MutableStateFlow<List<CoreProxy>>(emptyList())
    val proxyList: StateFlow<List<CoreProxy>> = _proxyList
    private val _proxyListLoading = MutableStateFlow(false)
    val proxyListLoading: StateFlow<Boolean> = _proxyListLoading

    // ---------------------------------------------------------------------
    // Session lifecycle
    // ---------------------------------------------------------------------

    fun startSession() {
        val current = repository.current()
        val profile = current.profiles.firstOrNull { it.id == current.settings.selectedProfileId }
            ?: current.profiles.firstOrNull()
        when (current.settings.mode) {
            AppMode.CLASH -> if (profile == null) {
                emit("Сначала добавьте Clash-подписку")
                return
            }
            AppMode.YGGDRASIL -> Unit
            AppMode.CLASH_VIA_YGG -> {
                if (profile == null) {
                    emit("Сначала добавьте Clash-подписку")
                    return
                }
                val bindings = current.bindings.filter { it.profileId == profile.id && it.enabled }
                if (bindings.isEmpty()) {
                    emit("Нет активных привязок к Yggdrasil endpoint. Откройте раздел «Маршруты».")
                    return
                }
            }
        }
        // All modes run as a VPN session so the app can occupy the VPN channel
        // and protect Yggstack/Mihomo sockets from routing loops when TUN is up.
        app.requestVpnConsent(app) { granted ->
            if (granted) {
                launchSessionService()
            } else {
                emit("Без разрешения системы на VPN подключение невозможно")
            }
        }
    }

    private fun launchSessionService() {
        runCatching { VpnSessionService.start(app) }
            .onSuccess { scheduleAutoRefresh() }
            .onFailure { emit("Не удалось запустить foreground service: ${it.message}") }
    }

    private fun scheduleAutoRefresh() {
        viewModelScope.launch {
            // The foreground service starts engines async; poll until status is useful.
            repeat(8) { attempt ->
                delay(if (attempt == 0) 1500 else 2000)
                val s = repository.current().runtime
                if (s.startedAt == 0L) return@launch
                refreshStatusInternal(showMessage = false)
                val after = repository.current().runtime
                val hasDelay = after.selectedProxy.delayMs > 0
                val hasProxy = after.selectedProxy.name.isNotBlank() &&
                    !after.selectedProxy.name.equals("DIRECT", true)
                if (hasDelay && hasProxy) return@launch
            }
        }
    }

    fun stopSession() {
        runCatching { VpnSessionService.stop(app) }
            .onFailure { emit("Не удалось остановить сессию: ${it.message}") }
    }

    fun refreshUptime() {
        launchOp {
            repository.mutate {
                it.copy(runtime = it.runtime.copy(uptimeRefreshedAt = System.currentTimeMillis()))
            }
        }
    }

    /** Starts Yggstack alone, switching the saved mode to «Yggdrasil». */
    fun startYggdrasilOnly() {
        if (repository.current().runtime.startedAt != 0L) return
        launchOp {
            repository.mutate { it.copy(settings = it.settings.copy(mode = AppMode.YGGDRASIL)) }
            runCatching { VpnSessionService.start(app) }
                .onSuccess { scheduleAutoRefresh() }
                .onFailure { emit("Не удалось запустить foreground service: ${it.message}") }
        }
    }

    fun setMode(mode: AppMode) {
        if (repository.current().runtime.startedAt != 0L) {
            emit("Сначала остановите активную сессию, затем смените режим")
            return
        }
        launchOp {
            repository.mutate { it.copy(settings = it.settings.copy(mode = mode)) }
        }
    }

    fun setRoutingMode(mode: com.example.vpnygg.data.RoutingMode) {
        launchOp {
            repository.mutate { it.copy(settings = it.settings.copy(routingMode = mode)) }
            val current = repository.current()
            val running = current.runtime.startedAt != 0L
            val appMode = current.settings.mode
            if (running && (appMode == AppMode.CLASH || appMode == AppMode.CLASH_VIA_YGG)) {
                emit("Режим маршрутизации сохранён. Перезапустите сессию, чтобы применить.")
            }
        }
    }

    /**
     * The animated button on a mode tab starts that exact mode. If another
     * session is active the user must stop it first: switching engines under a
     * live TUN would leave stale forwards or a phantom VPN interface.
     */
    fun startMode(mode: AppMode) {
        val current = repository.current()
        if (current.runtime.startedAt != 0L) {
            if (current.settings.mode == mode) {
                startSession()
            } else {
                emit("Остановите текущую сессию, чтобы запустить другой режим")
            }
            return
        }
        launchOp {
            repository.mutate { it.copy(settings = it.settings.copy(mode = mode)) }
            startSession()
        }
    }

    /**
     * Hiddify/Clash Meta-style refresh: re-reads uptime, asks the running core
     * which proxy is selected, measures its delay and refreshes diagnostics.
     * The Uptime label itself keeps ticking every second in the UI.
     */
    fun refreshStatus() {
        launchOp {
            refreshStatusInternal(showMessage = true)
        }
    }

    private suspend fun refreshStatusInternal(showMessage: Boolean) {
        val started = repository.current().runtime.startedAt
        val before = repository.current()
        val selected = before.profiles.firstOrNull { it.id == before.settings.selectedProfileId }
            ?: before.profiles.firstOrNull()
        val coreRunning = started != 0L && before.runtime.mihomoState == ComponentState.RUNNING

        val fallbackProxies = selected?.proxies.orEmpty().filter {
            !it.name.equals("DIRECT", true) && !it.name.equals("REJECT", true)
        }
        val fallback = ProxyStatus(
            name = fallbackProxies.firstOrNull()?.name.orEmpty(),
            type = fallbackProxies.firstOrNull()?.type.orEmpty(),
            source = "profile",
        )
        var status = if (coreRunning) {
            app.mihomo.queryProxyStatus().getOrElse {
                if (showMessage) emit("Mihomo: ${it.message ?: "не удалось получить прокси"}")
                ProxyStatus(source = "error")
            }
        } else {
            fallback
        }
        // GLOBAL often points to DIRECT even when the rules use a real
        // subscription proxy. Show the concrete node, not DIRECT.
        if (status.name.isBlank() || status.name.equals("DIRECT", true) ||
            status.name.equals("REJECT", true) || status.name.equals("REJECT-DROP", true)
        ) {
            if (fallback.name.isNotBlank()) {
                status = fallback.copy(group = status.group, source = "profile")
            }
        }

        var measured = status.delayMs
        if (coreRunning && status.name.isNotBlank()) {
            val candidates = listOf(status.name) + fallbackProxies.map { it.name }.distinct()
            for (name in candidates) {
                val value = app.mihomo.testDelay(name).getOrDefault(-1)
                if (value > 0) {
                    if (name != status.name) status = status.copy(name = name, source = "mihomo")
                    measured = value
                    break
                }
            }
        }

        val yggStats = readYggPeerStats()
        repository.mutate { state ->
            state.copy(
                runtime = state.runtime.copy(
                    selectedProxy = status.copy(delayMs = measured, checkedAt = System.currentTimeMillis()),
                    uptimeRefreshedAt = System.currentTimeMillis(),
                    lastHealthCheck = System.currentTimeMillis(),
                    yggPeersUp = yggStats.up,
                    yggPeersTotal = yggStats.total,
                    yggPeerLatencyMs = yggStats.latencyMs,
                ),
            )
        }
        app.diagnostics.run()
        if (showMessage) {
            val label = if (measured > 0) "${status.name} — $measured мс" else status.name.ifBlank { "нет данных" }
            emit("Обновлено: $label")
        }
    }

    fun refreshProxyList() {
        launchOp {
            _proxyListLoading.value = true
            try {
                val current = repository.current()
                val selected = current.profiles.firstOrNull { it.id == current.settings.selectedProfileId }
                    ?: current.profiles.firstOrNull()
                val coreRunning = current.runtime.startedAt != 0L && current.runtime.mihomoState == ComponentState.RUNNING
                val fromCore = if (coreRunning) app.mihomo.queryAllProxies().getOrNull().orEmpty() else emptyList()
                _proxyList.value = if (fromCore.isNotEmpty()) {
                    fromCore
                } else {
                    selected?.proxies.orEmpty()
                        .filter { !it.name.equals("DIRECT", true) && !it.name.equals("REJECT", true) }
                        .map { CoreProxy(name = it.name, type = it.type, delayMs = -1, group = "") }
                }
            } finally {
                _proxyListLoading.value = false
            }
        }
    }

    fun testProxyDelay(name: String) {
        launchOp {
            if (!app.mihomo.isReady()) {
                emit("Запустите режим с Mihomo, чтобы проверить пинг")
                return@launchOp
            }
            val ms = app.mihomo.testDelay(name).getOrDefault(-1)
            _proxyList.value = _proxyList.value.map { if (it.name == name) it.copy(delayMs = ms) else it }
            if (ms <= 0) emit("Не удалось проверить задержку: $name")
        }
    }

    fun selectProfile(id: String) {
        if (repository.current().runtime.startedAt != 0L) {
            emit("Остановите сессию, чтобы сменить профиль")
            return
        }
        launchOp {
            repository.mutate { it.copy(settings = it.settings.copy(selectedProfileId = id)) }
        }
    }

    fun selectEndpoint(id: String) {
        launchOp {
            repository.mutate { it.copy(settings = it.settings.copy(selectedEndpointId = id)) }
        }
    }

    // ---------------------------------------------------------------------
    // Subscriptions
    // ---------------------------------------------------------------------

    fun addSubscription(name: String, url: String) {
        launchOp {
            app.subscriptions.add(name, url)
                .onSuccess { emit("Подписка «${it.name}» добавлена: ${it.proxies.size} прокси") }
                .onFailure { emit(it.message ?: "Не удалось добавить подписку") }
        }
    }

    fun refreshSubscription(id: String) {
        launchOp {
            app.subscriptions.refresh(id)
                .onSuccess {
                    val review = repository.current().bindings.count {
                        it.profileId == id && it.mappingStatus == MappingStatus.NEEDS_REVIEW
                    }
                    emit(
                        "Подписка обновлена: ${it.proxies.size} прокси" +
                            if (review > 0) ", требуют проверки: $review" else "",
                    )
                }
                .onFailure { emit(it.message ?: "Не удалось обновить подписку") }
        }
    }

    fun renameSubscription(id: String, name: String) {
        launchOp {
            app.subscriptions.rename(id, name)
                .onSuccess { emit("Профиль переименован") }
                .onFailure { emit(it.message ?: "Не удалось переименовать профиль") }
        }
    }

    fun deleteSubscription(id: String) {
        launchOp {
            app.subscriptions.delete(id)
            emit("Профиль удалён")
        }
    }

    // ---------------------------------------------------------------------
    // Yggdrasil identity, peers and settings
    // ---------------------------------------------------------------------

    fun regenerateIdentity() {
        launchOp {
            app.orchestrator.regenerateIdentity()
                .onSuccess { emit("Создан новый ключ Yggdrasil. Адрес изменился.") }
                .onFailure { emit(it.message ?: "Не удалось создать ключ") }
        }
    }

    fun ensureIdentity() {
        launchOp {
            app.orchestrator.ensureIdentity()
                .onFailure { emit(it.message ?: "Не удалось подготовить ключ") }
        }
    }

    fun addPeer(uri: String, label: String) {
        val raw = uri.trim()
        if (!Validation.isValidPeerUri(raw)) {
            emit("Некорректный адрес пира. Пример: tcp://host:port или [IPv6]:port")
            return
        }
        val normalized = Validation.normalizePeerUri(raw)
        launchOp {
            val current = repository.current()
            if (current.yggConfig.peers.any { it.uri == normalized }) {
                emit("Такой пир уже добавлен")
                return@launchOp
            }
            val peer = Peer(id = Ids.newId("peer"), uri = normalized, label = label.trim())
            repository.mutate {
                it.copy(
                    yggConfig = it.yggConfig.copy(
                        peers = it.yggConfig.peers + peer,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
            repository.log(
                LogComponent.YGGSTACK,
                LogLevel.INFO,
                "Добавлен Yggdrasil-пир ${label.ifBlank { normalized.substringBefore('?') }}",
            )
            emit("Пир добавлен")
        }
    }

    fun updatePeer(id: String, uri: String, label: String) {
        val raw = uri.trim()
        if (!Validation.isValidPeerUri(raw)) {
            emit("Некорректный адрес пира")
            return
        }
        val normalized = Validation.normalizePeerUri(raw)
        launchOp {
            repository.mutate {
                it.copy(
                    yggConfig = it.yggConfig.copy(
                        peers = it.yggConfig.peers.map { peer ->
                            if (peer.id == id) peer.copy(uri = normalized, label = label.trim()) else peer
                        },
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
            emit("Пир обновлён")
        }
    }

    fun togglePeer(id: String) {
        launchOp {
            repository.mutate {
                it.copy(
                    yggConfig = it.yggConfig.copy(
                        peers = it.yggConfig.peers.map { peer ->
                            if (peer.id == id) peer.copy(enabled = !peer.enabled) else peer
                        },
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    fun deletePeer(id: String) {
        launchOp {
            repository.mutate {
                it.copy(
                    yggConfig = it.yggConfig.copy(
                        peers = it.yggConfig.peers.filterNot { it.id == id },
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
            emit("Пир удалён")
        }
    }

    fun updateYggSettings(
        dnsServer: String,
        socksEnabled: Boolean,
        socksPortText: String,
        httpEnabled: Boolean,
        httpPortText: String,
    ) {
        val socksPort = socksPortText.toIntOrNull()
        val httpPort = httpPortText.toIntOrNull()
        if (socksEnabled && (socksPort == null || socksPort !in 1024..65535)) {
            emit("SOCKS5-порт должен быть в диапазоне 1024–65535")
            return
        }
        if (httpEnabled && (httpPort == null || httpPort !in 1024..65535)) {
            emit("HTTP-порт должен быть в диапазоне 1024–65535")
            return
        }
        if (socksEnabled && httpEnabled && socksPort == httpPort) {
            emit("SOCKS5 и HTTP не могут использовать один порт")
            return
        }
        launchOp {
            repository.mutate {
                it.copy(
                    yggConfig = it.yggConfig.copy(
                        dnsServer = dnsServer.trim(),
                        socksEnabled = socksEnabled,
                        socksPort = socksPort ?: it.yggConfig.socksPort,
                        httpEnabled = httpEnabled,
                        httpPort = httpPort ?: it.yggConfig.httpPort,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
            emit("Настройки Yggdrasil сохранены")
        }
    }

    // ---------------------------------------------------------------------
    // Endpoints
    // ---------------------------------------------------------------------

    fun addEndpoint(name: String, ipv6: String, portText: String, transport: Transport) {
        val cleanName = name.trim()
        val address = Validation.normalizeYggdrasilIpv6(ipv6)
        val port = portText.trim().takeIf { it.isNotBlank() }?.toIntOrNull()
        when {
            cleanName.isBlank() -> {
                emit("Укажите имя endpoint")
                return
            }
            !Validation.isYggdrasilIpv6(address) -> {
                emit("Адрес должен быть Yggdrasil IPv6 (диапазон 200::/7)")
                return
            }
            port != null && port !in 1..65535 -> {
                emit("Порт должен быть в диапазоне 1–65535 (или оставьте пустым — будет взят из подписки)")
                return
            }
        }
        launchOp {
            val endpoint = YggEndpoint(
                id = Ids.newId("endpoint"),
                name = cleanName,
                yggIpv6 = address,
                remotePort = port ?: 0,
                transport = transport,
            )
            repository.mutate {
                it.copy(
                    endpoints = it.endpoints + endpoint,
                    settings = it.settings.copy(
                        selectedEndpointId = it.settings.selectedEndpointId.ifBlank { endpoint.id },
                    ),
                )
            }
            val portLabel = if (endpoint.remotePort > 0) ":${endpoint.remotePort}" else " (порт из подписки)"
            repository.log(
                LogComponent.APP,
                LogLevel.INFO,
                "Создан endpoint «${endpoint.name}»: [$address]$portLabel",
            )
            emit("Endpoint создан")
        }
    }

    fun updateEndpoint(id: String, name: String, ipv6: String, portText: String) {
        val address = Validation.normalizeYggdrasilIpv6(ipv6)
        val port = portText.trim().takeIf { it.isNotBlank() }?.toIntOrNull()
        if (name.isBlank()) {
            emit("Укажите имя endpoint")
            return
        }
        if (!Validation.isYggdrasilIpv6(address)) {
            emit("Адрес должен быть Yggdrasil IPv6")
            return
        }
        if (port != null && port !in 1..65535) {
            emit("Порт должен быть в диапазоне 1–65535 (или оставьте пустым — будет взят из подписки)")
            return
        }
        launchOp {
            repository.mutate {
                it.copy(
                    endpoints = it.endpoints.map { endpoint ->
                        if (endpoint.id == id) {
                            endpoint.copy(name = name.trim(), yggIpv6 = address, remotePort = port ?: 0)
                        } else {
                            endpoint
                        }
                    },
                )
            }
            emit("Endpoint обновлён")
        }
    }

    fun toggleEndpoint(id: String) {
        launchOp {
            repository.mutate {
                it.copy(
                    endpoints = it.endpoints.map { endpoint ->
                        if (endpoint.id == id) endpoint.copy(enabled = !endpoint.enabled) else endpoint
                    },
                )
            }
        }
    }

    fun deleteEndpoint(id: String) {
        launchOp {
            repository.mutate { state ->
                state.copy(
                    endpoints = state.endpoints.filterNot { it.id == id },
                    bindings = state.bindings.map { binding ->
                        if (binding.endpointId == id) {
                            binding.copy(
                                mappingStatus = MappingStatus.ENDPOINT_MISSING,
                                note = "Endpoint удалён",
                            )
                        } else {
                            binding
                        }
                    },
                    settings = state.settings.copy(
                        selectedEndpointId = if (state.settings.selectedEndpointId == id) {
                            state.endpoints.firstOrNull { it.id != id }?.id.orEmpty()
                        } else {
                            state.settings.selectedEndpointId
                        },
                    ),
                )
            }
            emit("Endpoint удалён")
        }
    }

    fun testEndpoint(id: String) {
        launchOp {
            val endpoint = repository.current().endpoints.firstOrNull { it.id == id }
            if (endpoint == null) {
                emit("Endpoint не найден")
                return@launchOp
            }
            val result = app.orchestrator.checkEndpoint(endpoint)
            emit(result.message)
        }
    }

    // ---------------------------------------------------------------------
    // Proxy bindings
    // ---------------------------------------------------------------------

    fun addBinding(profileId: String, proxy: ProxyInfo, endpointId: String) {
        launchOp {
            val current = repository.current()
            val endpoint = current.endpoints.firstOrNull { it.id == endpointId }
            if (endpoint == null) {
                emit("Endpoint не найден")
                return@launchOp
            }
            if (!endpoint.enabled) {
                emit("Endpoint отключён")
                return@launchOp
            }
            val duplicate = current.bindings.any {
                it.profileId == profileId && it.proxyStableKey == proxy.stableKey
            }
            if (duplicate) {
                emit("Этот прокси уже привязан к endpoint")
                return@launchOp
            }
            val binding = ProxyBinding(
                id = Ids.newId("binding"),
                profileId = profileId,
                proxyStableKey = proxy.stableKey,
                proxyName = proxy.name,
                proxyFingerprint = proxy.fingerprint,
                endpointId = endpointId,
                originalServer = proxy.server,
                originalPort = proxy.port,
            )
            repository.mutate { it.copy(bindings = it.bindings + binding) }
            repository.log(
                LogComponent.APP,
                LogLevel.SUCCESS,
                "Прокси «${proxy.name}» привязан к endpoint «${endpoint.name}»",
            )
            emit("Привязка создана")
        }
    }

    fun toggleBinding(id: String) {
        launchOp {
            repository.mutate {
                it.copy(
                    bindings = it.bindings.map { binding ->
                        if (binding.id == id) {
                            val enabled = !binding.enabled
                            binding.copy(
                                enabled = enabled,
                                mappingStatus = when {
                                    !enabled -> MappingStatus.DISABLED
                                    binding.mappingStatus == MappingStatus.DISABLED -> MappingStatus.OK
                                    else -> binding.mappingStatus
                                },
                            )
                        } else {
                            binding
                        }
                    },
                )
            }
        }
    }

    fun deleteBinding(id: String) {
        launchOp {
            repository.mutate { it.copy(bindings = it.bindings.filterNot { binding -> binding.id == id }) }
            emit("Привязка удалена")
        }
    }

    fun bindAllProxies(profileId: String, endpointId: String, rebindExisting: Boolean = false) {
        launchOp {
            val current = repository.current()
            val profile = current.profiles.firstOrNull { it.id == profileId }
            if (profile == null) {
                emit("Профиль не найден")
                return@launchOp
            }
            val endpoint = current.endpoints.firstOrNull { it.id == endpointId }
            if (endpoint == null) {
                emit("Endpoint не найден")
                return@launchOp
            }
            if (!endpoint.enabled) {
                emit("Endpoint отключён")
                return@launchOp
            }
            if (profile.proxies.isEmpty()) {
                emit("В профиле нет прокси")
                return@launchOp
            }

            var created = 0
            var rebound = 0
            var skipped = 0
            val now = System.currentTimeMillis()
            repository.mutate { state ->
                val existingByKey = state.bindings
                    .filter { it.profileId == profileId }
                    .associateBy { it.proxyStableKey }
                    .toMutableMap()
                val newBindings = mutableListOf<ProxyBinding>()
                val updated = state.bindings.map { binding ->
                    if (binding.profileId != profileId) return@map binding
                    val proxy = profile.proxies.firstOrNull { it.stableKey == binding.proxyStableKey }
                        ?: return@map binding
                    when {
                        binding.endpointId == endpointId -> {
                            skipped++
                            binding
                        }
                        rebindExisting -> {
                            rebound++
                            binding.copy(
                                endpointId = endpointId,
                                proxyName = proxy.name,
                                proxyFingerprint = proxy.fingerprint,
                                originalServer = proxy.server,
                                originalPort = proxy.port,
                                mappingStatus = if (binding.enabled) MappingStatus.OK else MappingStatus.DISABLED,
                                note = "",
                            )
                        }
                        else -> {
                            skipped++
                            binding
                        }
                    }
                }.toMutableList()

                profile.proxies.forEach { proxy ->
                    val existing = existingByKey[proxy.stableKey]
                    if (existing != null) return@forEach
                    if (proxy.port !in 1..65535) {
                        skipped++
                        return@forEach
                    }
                    newBindings += ProxyBinding(
                        id = Ids.newId("binding"),
                        profileId = profileId,
                        proxyStableKey = proxy.stableKey,
                        proxyName = proxy.name,
                        proxyFingerprint = proxy.fingerprint,
                        endpointId = endpointId,
                        originalServer = proxy.server,
                        originalPort = proxy.port,
                        mappingStatus = MappingStatus.OK,
                        note = "",
                        createdAt = now,
                    )
                    created++
                }
                state.copy(bindings = updated + newBindings)
            }

            val parts = buildList {
                if (created > 0) add("создано: $created")
                if (rebound > 0) add("перепривязано: $rebound")
                if (skipped > 0) add("пропущено: $skipped")
            }
            val summary = parts.joinToString(", ").ifBlank { "нет изменений" }
            repository.log(
                LogComponent.APP,
                LogLevel.SUCCESS,
                "Массовая привязка профиля «${profile.name}» к «${endpoint.name}»: $summary",
            )
            emit("Привязка завершена: $summary")
        }
    }

    // ---------------------------------------------------------------------
    // Manual port forwards
    // ---------------------------------------------------------------------

    fun addManualForward(name: String, localPortText: String, remoteAddress: String, remotePortText: String) {
        val cleanName = name.trim()
        val address = remoteAddress.trim().let { value ->
            if (value.contains(':')) Validation.normalizeYggdrasilIpv6(value) else value
        }
        val remotePort = remotePortText.toIntOrNull()
        val localPort = localPortText.trim().let { if (it.isEmpty()) 0 else it.toIntOrNull() }
        when {
            cleanName.isBlank() -> {
                emit("Укажите имя проброса")
                return
            }
            !Validation.isValidHost(address) -> {
                emit("Некорректный удалённый адрес")
                return
            }
            remotePort == null || remotePort !in 1..65535 -> {
                emit("Некорректный удалённый порт")
                return
            }
            localPort == null || (localPort != 0 && localPort !in 1024..65535) -> {
                emit("Локальный порт должен быть пустым или в диапазоне 1024–65535")
                return
            }
        }
        launchOp {
            val forward = ManualForward(
                id = Ids.newId("forward"),
                name = cleanName,
                localPort = localPort ?: 0,
                remoteAddress = address,
                remotePort = remotePort!!,
                enabled = false,
            )
            repository.mutate { it.copy(manualForwards = it.manualForwards + forward) }
            emit("Проброс создан. Запустите его кнопкой «Запустить».")
        }
    }

    fun startManualForward(id: String) {
        launchOp {
            app.orchestrator.startManualForward(id)
                .onSuccess { emit("Проброс слушает 127.0.0.1:$it") }
                .onFailure { emit(it.message ?: "Не удалось создать проброс") }
        }
    }

    fun stopManualForward(id: String) {
        launchOp {
            app.orchestrator.stopManualForward(id)
            emit("Проброс остановлен")
        }
    }

    fun deleteManualForward(id: String) {
        launchOp {
            runCatching { app.orchestrator.stopManualForward(id) }
            repository.mutate { it.copy(manualForwards = it.manualForwards.filterNot { f -> f.id == id }) }
            emit("Проброс удалён")
        }
    }

    // ---------------------------------------------------------------------
    // Diagnostics and data management
    // ---------------------------------------------------------------------

    fun runDiagnostics() {
        launchOp {
            app.diagnostics.run()
            emit("Диагностика завершена")
        }
    }

    fun buildReport(): String = ReportExporter.build(repository.current())

    fun clearLogs() {
        launchOp {
            repository.clearLogs()
            emit("Журнал очищен")
        }
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        launchOp {
            repository.mutate { it.copy(settings = it.settings.copy(notificationsEnabled = enabled)) }
        }
    }

    fun setAutoReconnect(enabled: Boolean) {
        launchOp {
            repository.mutate { it.copy(settings = it.settings.copy(autoReconnect = enabled)) }
        }
    }

    fun reportMessage(message: String) = emit(message)

    fun requestNotificationPermission() {
        app.requestNotificationPermission(app) { granted ->
            emit(
                if (granted) {
                    "Разрешение на уведомления получено"
                } else {
                    "Уведомления не разрешены — включите их в настройках приложения"
                },
            )
        }
    }

    fun requestVpnPermission() {
        app.requestVpnConsent(app) { granted ->
            emit(if (granted) "VPN-разрешение получено" else "VPN-разрешение не получено")
        }
    }

    fun completeOnboarding(onDone: () -> Unit) {
        launchOp {
            repository.mutate { it.copy(settings = it.settings.copy(onboardingComplete = true)) }
            onDone()
        }
    }

    fun wipeAll() {
        launchOp {
            runCatching { app.orchestrator.stop() }
            app.mihomo.clearRuntime()
            repository.wipe()
            app.secretCipher.deleteKey()
            app.orchestrator.ensureIdentity()
                .onSuccess { emit("Все данные удалены, создан новый ключ Yggdrasil") }
                .onFailure { emit("Данные удалены, но ключ не создан: ${it.message}") }
        }
    }

    private fun emit(message: String) {
        _messages.tryEmit(message)
    }

    private data class YggPeerStats(val up: Int, val total: Int, val latencyMs: Int)

    private suspend fun readYggPeerStats(): YggPeerStats = withContext(Dispatchers.IO) {
        if (!app.bridge.isRunning()) return@withContext YggPeerStats(0, 0, -1)
        runCatching {
            val raw = app.bridge.getPeersJson()
            val arr = Json.parseToJsonElement(raw).jsonArray
            val total = arr.size
            var up = 0
            var bestLatencyMs = Int.MAX_VALUE
            arr.forEach { el ->
                val obj = runCatching { el.jsonObject }.getOrNull() ?: return@forEach
                val isUp = obj["Up"]?.jsonPrimitive?.booleanOrNull == true ||
                    obj["up"]?.jsonPrimitive?.booleanOrNull == true ||
                    obj["connected"]?.jsonPrimitive?.booleanOrNull == true
                if (isUp) up++
                val latency = parsePeerLatencyMs(obj)
                if (isUp && latency > 0 && latency < bestLatencyMs) bestLatencyMs = latency
            }
            YggPeerStats(up, total, if (bestLatencyMs == Int.MAX_VALUE) -1 else bestLatencyMs)
        }.getOrDefault(YggPeerStats(0, 0, -1))
    }

    private fun parsePeerLatencyMs(obj: kotlinx.serialization.json.JsonObject): Int {
        // Common field names across yggdrasil/yggstack builds.
        val keys = listOf("latency_ms", "latencyMs", "latency", "rtt", "rtt_ms", "response_ms", "ping")
        for (key in keys) {
            val prim = obj[key]?.jsonPrimitive ?: continue
            val asLong = prim.longOrNull
            if (asLong != null) {
                // Heuristic: values > 100000 are likely microseconds/nanoseconds.
                val ms = when {
                    asLong in 1..100_000L -> asLong.toInt()
                    asLong in 100_001..100_000_000L -> (asLong / 1000L).toInt() // microseconds
                    asLong > 100_000_000L -> (asLong / 1_000_000L).toInt() // nanoseconds
                    else -> -1
                }
                if (ms > 0) return ms
            }
            val asDouble = prim.contentOrNull?.toDoubleOrNull() ?: continue
            if (asDouble > 0) {
                // If it's a small decimal (seconds) treat as seconds; otherwise ms.
                val ms = if (asDouble < 1000.0 && key.contains("latency", true) && asDouble < 10.0) {
                    (asDouble * 1000.0).toInt()
                } else {
                    asDouble.toInt()
                }
                if (ms > 0) return ms
            }
        }
        return -1
    }

    private fun launchOp(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: Exception) {
                emit(e.message ?: "Неизвестная ошибка")
            }
        }
    }
}
