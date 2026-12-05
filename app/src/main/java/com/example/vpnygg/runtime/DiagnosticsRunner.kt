package com.example.vpnygg.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.vpnygg.data.AppRepository
import com.example.vpnygg.data.AppState
import com.example.vpnygg.data.CheckResult
import com.example.vpnygg.data.CheckState
import com.example.vpnygg.data.DiagnosticsSnapshot
import com.example.vpnygg.data.LogComponent
import com.example.vpnygg.data.LogLevel
import com.example.vpnygg.data.YggEndpoint
import com.example.vpnygg.engines.YggstackClient
import com.example.vpnygg.net.PortForwardManager
import com.example.vpnygg.subscription.SubscriptionParser
import com.example.vpnygg.util.TextFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DiagnosticsRunner(
    private val context: Context,
    private val repository: AppRepository,
    private val orchestrator: RuntimeOrchestrator,
    private val bridge: YggstackClient,
    private val forwards: PortForwardManager,
) {
    suspend fun run(): DiagnosticsSnapshot = withContext(Dispatchers.IO) {
        val state = repository.current()
        val endpoint = selectedEndpoint(state)
        val runtime = state.runtime

        val network = checkNetwork()
        val ygg = when {
            !bridge.isAvailable -> CheckResult(CheckState.WARNING, bridge.availabilityError)
            bridge.isRunning() -> CheckResult(CheckState.OK, "Yggstack запущен")
            runtime.yggState == com.example.vpnygg.data.ComponentState.ERROR ->
                CheckResult(CheckState.FAILED, runtime.yggError.ifBlank { "Yggstack в состоянии ошибки" })
            else -> CheckResult(CheckState.IDLE, "Yggstack не запущен")
        }
        val address = if (state.yggConfig.address.isNotBlank()) {
            CheckResult(CheckState.OK, state.yggConfig.address, "Собственный Yggdrasil IPv6")
        } else {
            CheckResult(CheckState.WARNING, "Yggdrasil IPv6 ещё не получен")
        }
        val remote = if (endpoint == null) {
            CheckResult(CheckState.IDLE, "Нет endpoint для проверки")
        } else {
            orchestrator.checkEndpoint(endpoint)
        }
        val endpointBindings = endpoint?.let { ep ->
            state.bindings.filter { it.endpointId == ep.id && it.enabled }
        }.orEmpty()
        val mappedPorts = endpointBindings.mapNotNull { b -> runtime.activeForwardPorts[b.id]?.let { b to it } }
        val mapping = when {
            endpoint == null -> CheckResult(CheckState.IDLE, "Проброс не создан")
            mappedPorts.isNotEmpty() -> CheckResult(
                CheckState.OK,
                "Активных пробросов: ${mappedPorts.size}",
                mappedPorts.joinToString(", ") { (b, p) -> "${b.proxyName}=127.0.0.1:$p" },
            )
            endpoint.localPort in 1..65535 -> CheckResult(
                CheckState.OK,
                "Проброс назначен",
                "127.0.0.1:${endpoint.localPort} → [${endpoint.yggIpv6}]",
            )
            else -> CheckResult(
                CheckState.WARNING,
                "Локальный порт не назначен (создаётся при запуске совместного режима)",
            )
        }

        val localPort = when {
            mappedPorts.isNotEmpty() -> {
                val listening = mappedPorts.count { (_, p) -> forwards.isListening(p) }
                if (listening == mappedPorts.size) {
                    CheckResult(CheckState.OK, "Все локальные порты принимают соединения ($listening)")
                } else {
                    CheckResult(CheckState.FAILED, "Принимают соединения $listening из ${mappedPorts.size}")
                }
            }
            endpoint != null && endpoint.localPort in 1..65535 -> orchestrator.localPortCheck(endpoint.localPort)
            else -> CheckResult(CheckState.IDLE, "Проверка не выполнялась")
        }

        val runtimeCheck = if (runtime.runtimeConfigPath.isBlank()) {
            CheckResult(CheckState.IDLE, "Runtime-конфигурация не подготовлена")
        } else {
            val file = File(runtime.runtimeConfigPath)
            if (!file.exists()) {
                CheckResult(CheckState.FAILED, "Файл runtime-конфигурации отсутствует")
            } else {
                try {
                    val parsed = SubscriptionParser.parse(file.readText())
                    CheckResult(
                        CheckState.OK,
                        "Runtime-конфигурация подготовлена",
                        "Прокси: ${parsed.proxies.size}, файл: ${file.name}",
                    )
                } catch (e: Exception) {
                    CheckResult(CheckState.FAILED, "Ошибка runtime-конфигурации: ${e.message}")
                }
            }
        }

        val mihomo = when (runtime.mihomoState) {
            com.example.vpnygg.data.ComponentState.RUNNING ->
                CheckResult(CheckState.OK, "Mihomo запущен")
            com.example.vpnygg.data.ComponentState.ERROR ->
                CheckResult(CheckState.FAILED, runtime.mihomoError.ifBlank { "Ошибка Mihomo" })
            else -> CheckResult(CheckState.IDLE, "Mihomo не запущен")
        }

        val snapshot = DiagnosticsSnapshot(
            yggstackRunning = ygg,
            networkAvailable = network,
            yggAddress = address,
            remoteEndpoint = remote,
            localMapping = mapping,
            localPort = localPort,
            runtimeConfig = runtimeCheck,
            mihomoRunning = mihomo,
            checkedAt = System.currentTimeMillis(),
        )
        repository.mutate { it.copy(diagnostics = snapshot) }
        repository.log(LogComponent.DIAGNOSTICS, LogLevel.INFO, "Диагностика завершена")
        snapshot
    }

    private fun selectedEndpoint(state: AppState): YggEndpoint? {
        state.endpoints.firstOrNull { it.id == state.settings.selectedEndpointId }?.let { return it }
        val binding = state.bindings.firstOrNull {
            it.enabled && it.profileId == state.settings.selectedProfileId
        }
        return state.endpoints.firstOrNull { it.id == binding?.endpointId }
            ?: state.endpoints.firstOrNull { it.enabled }
    }

    private fun checkNetwork(): CheckResult {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return CheckResult(CheckState.FAILED, "ConnectivityManager недоступен")
        val network = manager.activeNetwork
            ?: return CheckResult(CheckState.FAILED, "Нет активного сетевого интерфейса")
        val capabilities = manager.getNetworkCapabilities(network)
            ?: return CheckResult(CheckState.WARNING, "Не удалось получить параметры сети")
        val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val transport = when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "мобильная сеть"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "другая сеть"
        }
        return if (validated) {
            CheckResult(CheckState.OK, "Сеть доступна: $transport")
        } else {
            CheckResult(CheckState.WARNING, "Сеть подключена ($transport), но без проверки интернета")
        }
    }
}

object ReportExporter {
    fun build(state: AppState): String {
        val time = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date())
        val sb = StringBuilder()
        sb.appendLine("VPNYGG — диагностический отчёт")
        sb.appendLine("Сформирован: $time")
        sb.appendLine("Режим: ${state.settings.mode}")
        sb.appendLine("Mihomo: ${state.runtime.mihomoState}")
        sb.appendLine("Yggstack: ${state.runtime.yggState}")
        sb.appendLine("Yggdrasil IPv6: ${state.yggConfig.address.ifBlank { "не получен" }}")
        sb.appendLine("Yggdrasil public key: ${state.yggConfig.publicKey.ifBlank { "нет" }}")
        sb.appendLine("Пиров: ${state.yggConfig.peers.size}")
        state.yggConfig.peers.forEach {
            sb.appendLine("  - ${it.label.ifBlank { it.uri }} (${if (it.enabled) "вкл" else "выкл"})")
        }
        sb.appendLine("Профили:")
        state.profiles.forEach {
            sb.appendLine(
                "  - ${it.name}: прокси ${it.proxies.size}, обновлён " +
                    "${TextFormat.dateTime(it.lastUpdate)}, URL ${TextFormat.maskUrl("")}",
            )
        }
        sb.appendLine("Endpoints:")
        state.endpoints.forEach {
            val portLabel = if (it.remotePort in 1..65535) ":${it.remotePort}" else " (порт из подписки)"
            sb.appendLine(
                "  - ${it.name}: [${it.yggIpv6}]$portLabel ${it.transport}, " +
                    "локально 127.0.0.1:${it.localPort}, ${if (it.enabled) "вкл" else "выкл"}",
            )
        }
        sb.appendLine("Привязки:")
        state.bindings.forEach {
            sb.appendLine("  - ${it.proxyName} → ${it.endpointId}, статус ${it.mappingStatus}")
        }
        sb.appendLine("Диагностика:")
        state.diagnostics.let {
            sb.appendLine("  Yggstack: ${it.yggstackRunning.state} ${it.yggstackRunning.message}")
            sb.appendLine("  Сеть: ${it.networkAvailable.state} ${it.networkAvailable.message}")
            sb.appendLine("  Endpoint: ${it.remoteEndpoint.state} ${it.remoteEndpoint.message}")
            sb.appendLine("  Проброс: ${it.localMapping.state} ${it.localMapping.message}")
            sb.appendLine("  Порт: ${it.localPort.state} ${it.localPort.message}")
            sb.appendLine("  Runtime: ${it.runtimeConfig.state} ${it.runtimeConfig.message}")
            sb.appendLine("  Mihomo: ${it.mihomoRunning.state} ${it.mihomoRunning.message}")
        }
        sb.appendLine()
        sb.appendLine("Журнал (секреты отфильтрованы):")
        val sanitizer = com.example.vpnygg.data.LogSanitizer()
        state.logs.takeLast(150).forEach {
            sb.appendLine(
                "${TextFormat.dateTime(it.timestamp)} [${it.level}] [${it.component}] " +
                    sanitizer.sanitize(it.message),
            )
        }
        return sb.toString()
    }
}
