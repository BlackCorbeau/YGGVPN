package com.example.vpnygg.data

import kotlinx.serialization.Serializable

@Serializable
enum class AppMode {
    CLASH,
    YGGDRASIL,
    CLASH_VIA_YGG,
}

@Serializable
enum class RoutingMode {
    RULE,
    GLOBAL,
}

@Serializable
enum class ComponentState {
    STOPPED,
    STARTING,
    RUNNING,
    RECONNECTING,
    ERROR,
}

@Serializable
enum class Transport {
    TCP,
    UDP,
}

@Serializable
enum class MappingStatus {
    OK,
    NEEDS_REVIEW,
    MISSING_PROXY,
    DISABLED,
    ENDPOINT_MISSING,
}

@Serializable
enum class LogLevel {
    DEBUG,
    INFO,
    WARN,
    ERROR,
    SUCCESS,
}

@Serializable
enum class LogComponent {
    APP,
    MIHOMO,
    YGGSTACK,
    SUBSCRIPTION,
    PORT_FORWARD,
    DIAGNOSTICS,
    SECURITY,
}

@Serializable
data class Peer(
    val id: String,
    val uri: String,
    val label: String = "",
    val enabled: Boolean = true,
)

@Serializable
data class YggConfig(
    val id: String = "default",
    val name: String = "Основная конфигурация",
    val privateKeyEncrypted: String = "",
    val publicKey: String = "",
    val address: String = "",
    val peers: List<Peer> = emptyList(),
    val dnsServer: String = "dns.r3v.dev:53",
    val socksEnabled: Boolean = true,
    val socksPort: Int = 1080,
    val httpEnabled: Boolean = false,
    val httpPort: Int = 8080,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

@Serializable
data class ProxyInfo(
    val name: String,
    val type: String,
    val server: String,
    val port: Int,
    val stableKey: String,
    val fingerprint: String,
    val uuid: String = "",
    val network: String = "",
    val tls: Boolean = false,
    val sni: String = "",
    val udp: Boolean = false,
    val index: Int = 0,
)

/** A proxy exposed by the running Mihomo core via `getProxies`. */
@Serializable
data class CoreProxy(
    val name: String,
    val type: String = "",
    val now: String = "",
    val all: List<String> = emptyList(),
    val delayMs: Int = -1,
    val group: String = "",
)

/** The concrete proxy currently used by Mihomo, with its measured latency. */
@Serializable
data class ProxyStatus(
    val name: String = "",
    val group: String = "",
    val type: String = "",
    val delayMs: Int = -1,
    val checkedAt: Long = 0L,
    val source: String = "",
)

@Serializable
data class ClashProfile(
    val id: String,
    val name: String,
    val urlEncrypted: String = "",
    val originalConfig: String = "",
    val format: String = "clash-yaml",
    val proxies: List<ProxyInfo> = emptyList(),
    val lastUpdate: Long = 0L,
    val lastError: String = "",
    val warnings: List<String> = emptyList(),
    val autoUpdateHours: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
)

@Serializable
data class YggEndpoint(
    val id: String,
    val name: String,
    val yggIpv6: String,
    /** Legacy/manual port. 0 means "use the bound proxy's original port" (default). */
    val remotePort: Int = 0,
    val transport: Transport = Transport.TCP,
    val localIp: String = "127.0.0.1",
    /** Legacy field; active ports are tracked per binding in RuntimeSnapshot. */
    val localPort: Int = 0,
    val enabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
)

@Serializable
data class ProxyBinding(
    val id: String,
    val profileId: String,
    val proxyStableKey: String,
    val proxyName: String,
    val proxyFingerprint: String,
    val endpointId: String,
    val enabled: Boolean = true,
    val mappingStatus: MappingStatus = MappingStatus.OK,
    val originalServer: String = "",
    val originalPort: Int = 0,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
)

@Serializable
data class ManualForward(
    val id: String,
    val name: String,
    val localPort: Int = 0,
    val remoteAddress: String,
    val remotePort: Int,
    val transport: Transport = Transport.TCP,
    val enabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
)

@Serializable
data class LogEntry(
    val id: String,
    val timestamp: Long = System.currentTimeMillis(),
    val component: LogComponent,
    val level: LogLevel,
    val message: String,
)

@Serializable
data class RuntimeSnapshot(
    val mode: AppMode = AppMode.CLASH,
    val yggState: ComponentState = ComponentState.STOPPED,
    val mihomoState: ComponentState = ComponentState.STOPPED,
    val yggError: String = "",
    val mihomoError: String = "",
    /** Local loopback ports keyed by binding id (combined mode) or endpoint/manual key. */
    val activeForwardPorts: Map<String, Int> = emptyMap(),
    val startedAt: Long = 0L,
    val lastHealthCheck: Long = 0L,
    val remoteReachable: Boolean? = null,
    val localPortsListening: Boolean? = null,
    val runtimeConfigPath: String = "",
    val selectedProxy: ProxyStatus = ProxyStatus(),
    val uptimeRefreshedAt: Long = 0L,
    val yggPeersUp: Int = 0,
    val yggPeersTotal: Int = 0,
    val yggPeerLatencyMs: Int = -1,
)

@Serializable
data class DiagnosticsSnapshot(
    val yggstackRunning: CheckResult = CheckResult.idle("Yggstack не запущен"),
    val networkAvailable: CheckResult = CheckResult.idle("Проверка не выполнялась"),
    val yggAddress: CheckResult = CheckResult.idle("Yggdrasil IPv6 не получен"),
    val remoteEndpoint: CheckResult = CheckResult.idle("Проверка не выполнялась"),
    val localMapping: CheckResult = CheckResult.idle("Проброс не создан"),
    val localPort: CheckResult = CheckResult.idle("Проверка не выполнялась"),
    val runtimeConfig: CheckResult = CheckResult.idle("Runtime-конфигурация не подготовлена"),
    val mihomoRunning: CheckResult = CheckResult.idle("Mihomo не запущен"),
    val checkedAt: Long = 0L,
)

@Serializable
data class CheckResult(
    val state: CheckState = CheckState.IDLE,
    val message: String = "",
    val details: String = "",
) {
    companion object {
        fun idle(message: String) = CheckResult(CheckState.IDLE, message)
    }
}

@Serializable
enum class CheckState {
    IDLE,
    RUNNING,
    OK,
    WARNING,
    FAILED,
}

@Serializable
data class AppSettings(
    val mode: AppMode = AppMode.CLASH,
    val routingMode: RoutingMode = RoutingMode.RULE,
    val selectedProfileId: String = "",
    val selectedEndpointId: String = "",
    val notificationsEnabled: Boolean = true,
    val autoReconnect: Boolean = true,
    val logLevel: String = "info",
    val onboardingComplete: Boolean = false,
)

@Serializable
data class AppState(
    val version: Int = 1,
    val yggConfig: YggConfig = YggConfig(),
    val profiles: List<ClashProfile> = emptyList(),
    val endpoints: List<YggEndpoint> = emptyList(),
    val bindings: List<ProxyBinding> = emptyList(),
    val manualForwards: List<ManualForward> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val runtime: RuntimeSnapshot = RuntimeSnapshot(),
    val diagnostics: DiagnosticsSnapshot = DiagnosticsSnapshot(),
    val logs: List<LogEntry> = emptyList(),
)
