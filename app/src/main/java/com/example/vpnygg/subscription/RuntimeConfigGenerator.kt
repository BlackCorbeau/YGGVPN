package com.example.vpnygg.subscription

import com.example.vpnygg.data.ClashProfile
import com.example.vpnygg.data.MappingStatus
import com.example.vpnygg.data.ProxyBinding
import com.example.vpnygg.data.Transport
import com.example.vpnygg.data.YggEndpoint
import com.example.vpnygg.util.Validation

data class RuntimeIssue(
    val bindingId: String,
    val proxyName: String,
    val message: String,
    val status: MappingStatus,
)

data class RuntimeGenerationResult(
    val yaml: String,
    val localPorts: Map<String, Int>,
    val issues: List<RuntimeIssue>,
    val modifiedProxies: Int,
    val warnings: List<String> = emptyList(),
)

class RuntimeConfigException(message: String) : Exception(message)

object RuntimeConfigGenerator {
    fun generate(
        profile: ClashProfile,
        bindings: List<ProxyBinding>,
        endpoints: List<YggEndpoint>,
        localPorts: Map<String, Int>,
    ): RuntimeGenerationResult {
        val root = SubscriptionParser.loadYaml(profile.originalConfig).toMutableMap()
        val providers = root["proxy-providers"]
        if (providers is Map<*, *> && providers.isNotEmpty()) {
            throw RuntimeConfigException(
                "Профиль «${profile.name}» использует внешние proxy-providers. " +
                    "Безопасно заменить адреса прокси в таком профиле невозможно. " +
                    "Используйте подписку с явным списком proxies.",
            )
        }
        val rawProxies = root["proxies"] as? List<*>
            ?: throw RuntimeConfigException("В профиле отсутствует список proxies")
        @Suppress("UNCHECKED_CAST")
        val proxies = rawProxies.mapNotNull { it as? MutableMap<String, Any?> }.toMutableList()
        if (proxies.size != rawProxies.size) {
            throw RuntimeConfigException("Список proxies содержит элементы неизвестного формата")
        }

        val issues = mutableListOf<RuntimeIssue>()
        val warnings = mutableListOf<String>()
        val usedPorts = mutableMapOf<String, Int>()
        var modified = 0
        val touchedProxies = mutableMapOf<String, String>()

        bindings.filter { it.profileId == profile.id }.forEach { binding ->
            if (!binding.enabled) return@forEach
            val endpoint = endpoints.firstOrNull { it.id == binding.endpointId }
            if (endpoint == null) {
                issues += RuntimeIssue(
                    binding.id,
                    binding.proxyName,
                    "Yggdrasil endpoint удалён",
                    MappingStatus.ENDPOINT_MISSING,
                )
                return@forEach
            }
            if (!endpoint.enabled) {
                issues += RuntimeIssue(
                    binding.id,
                    binding.proxyName,
                    "Yggdrasil endpoint отключён",
                    MappingStatus.DISABLED,
                )
                return@forEach
            }
            if (endpoint.transport != Transport.TCP) {
                throw RuntimeConfigException(
                    "Endpoint «${endpoint.name}» использует UDP. В MVP поддержан только TCP-проброс.",
                )
            }
            val matches = proxies.filterIndexed { _, proxy ->
                proxyStableKey(proxy) == binding.proxyStableKey
            }
            if (matches.isEmpty()) {
                issues += RuntimeIssue(
                    binding.id,
                    binding.proxyName,
                    "Прокси не найден в текущей версии подписки. Требуется ручная проверка.",
                    MappingStatus.MISSING_PROXY,
                )
                return@forEach
            }
            if (matches.size > 1) {
                issues += RuntimeIssue(
                    binding.id,
                    binding.proxyName,
                    "Найдено несколько прокси с таким именем и типом. Привязка неоднозначна.",
                    MappingStatus.NEEDS_REVIEW,
                )
                return@forEach
            }
            val proxy = matches.first()
            val previous = touchedProxies[proxyName(proxy)]
            if (previous != null && previous != binding.id) {
                warnings += "Несколько привязок указывают на прокси «${proxyName(proxy)}»; " +
                    "использована последняя."
            }
            val localPort = localPorts[binding.id]
                ?: throw RuntimeConfigException(
                    "Для прокси «${binding.proxyName}» не выделен локальный порт",
                )
            val effectiveSni = effectiveSni(proxy)
            proxy["server"] = endpoint.localIp
            proxy["port"] = localPort
            applySni(proxy, effectiveSni)
            usedPorts[binding.id] = localPort
            touchedProxies[proxyName(proxy)] = binding.id
            modified++
        }

        if (modified == 0 && issues.isEmpty()) {
            throw RuntimeConfigException(
                "Нет активных привязок Yggdrasil для профиля «${profile.name}». " +
                    "Создайте привязку прокси к endpoint.",
            )
        }
        root["proxies"] = proxies
        return RuntimeGenerationResult(
            yaml = SubscriptionParser.dump(root),
            localPorts = usedPorts,
            issues = issues,
            modifiedProxies = modified,
            warnings = warnings,
        )
    }

    private fun proxyStableKey(proxy: Map<String, Any?>): String =
        SubscriptionParser.stableKey(
            proxyString(proxy["type"]),
            proxyString(proxy["name"]),
        )

    private fun proxyName(proxy: Map<String, Any?>): String = proxyString(proxy["name"])

    private fun proxyString(value: Any?): String = value?.toString()?.trim().orEmpty()

    /**
     * Mihomo uses `server` as the default TLS SNI. Once we replace the address
     * with loopback, the effective original host must be kept explicitly.
     */
    private fun effectiveSni(proxy: Map<String, Any?>): String {
        val explicit = proxy["servername"] ?: proxy["sni"] ?: proxy["server-name"]
        if (explicit != null && explicit.toString().isNotBlank()) return explicit.toString()
        return proxyString(proxy["server"])
    }

    private fun applySni(proxy: MutableMap<String, Any?>, effectiveSni: String) {
        if (effectiveSni.isBlank() || isIpLiteral(effectiveSni)) return
        if (proxy["servername"] != null || proxy["sni"] != null || proxy["server-name"] != null) return
        val type = proxyString(proxy["type"]).lowercase()
        val tls = proxy["tls"] == true ||
            type in setOf("hysteria", "hysteria2", "tuic", "anytls")
        if (!tls) return
        when (type) {
            "hysteria", "hysteria2", "tuic" -> proxy["sni"] = effectiveSni
            else -> proxy["servername"] = effectiveSni
        }
    }

    private fun isIpLiteral(value: String): Boolean {
        val host = value.removePrefix("[").removeSuffix("]")
        return Validation.isYggdrasilIpv6(host) ||
            host.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))
    }
}
