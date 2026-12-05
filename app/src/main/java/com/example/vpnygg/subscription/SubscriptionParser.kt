package com.example.vpnygg.subscription

import com.example.vpnygg.data.ProxyInfo
import com.example.vpnygg.util.Hashing
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.representer.Representer

class SubscriptionParseException(message: String) : Exception(message)

data class ParsedSubscription(
    val proxies: List<ProxyInfo>,
    val warnings: List<String> = emptyList(),
    val hasExternalProviders: Boolean = false,
)

object SubscriptionParser {
    private const val MAX_CONFIG_CHARS = 8 * 1024 * 1024
    private const val MIN_ENCODED_LINK_LIST_CHARS = 64

    private val PROXY_LINK_PREFIXES = listOf(
        "vless://",
        "vmess://",
        "trojan://",
        "ss://",
        "ssr://",
        "hysteria://",
        "hysteria2://",
        "hy2://",
        "tuic://",
        "wireguard://",
    )

    fun loadYaml(text: String): Map<String, Any?> {
        if (text.isBlank()) throw SubscriptionParseException("Подписка вернула пустой ответ")
        if (text.length > MAX_CONFIG_CHARS) {
            throw SubscriptionParseException("Конфигурация слишком большая (более 8 МБ)")
        }
        val clean = text.removePrefix("\uFEFF")
        if (clean.trimStart().startsWith("<")) {
            throw SubscriptionParseException(
                "Сервер вернул HTML вместо YAML. Проверьте ссылку подписки и её токен.",
            )
        }
        return try {
            val options = LoaderOptions().apply {
                isAllowDuplicateKeys = false
                codePointLimit = MAX_CONFIG_CHARS
                maxAliasesForCollections = 64
                nestingDepthLimit = 100
            }
            val yaml = Yaml(SafeConstructor(options))
            when (val loaded = yaml.load<Any?>(clean)) {
                is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    loaded.entries.associate { (key, value) -> key.toString() to value }
                }
                null -> throw SubscriptionParseException("Файл подписки пуст или не является YAML")
                else -> {
                    val hint = if (loaded is String && looksLikeProxyLinkText(loaded)) {
                        " Похоже, сервер вернул список прокси-ссылок вместо Clash YAML: " +
                            "панель подписки выбрала формат для другого клиента."
                    } else {
                        ""
                    }
                    throw SubscriptionParseException(
                        "Ожидался YAML-объект с ключом proxies, получен " +
                            "${loaded::class.simpleName}.$hint",
                    )
                }
            }
        } catch (e: SubscriptionParseException) {
            throw e
        } catch (e: Exception) {
            throw SubscriptionParseException("Не удалось разобрать YAML: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    /**
     * True when [text] looks like a raw list of proxy URIs (possibly Base64
     * encoded), which some panels return when they do not recognize the
     * client. Used only to make the parse error actionable.
     */
    private fun looksLikeProxyLinkText(text: String): Boolean {
        val trimmed = text.trim()
        if (PROXY_LINK_PREFIXES.any { trimmed.startsWith(it, ignoreCase = true) }) return true
        if (trimmed.length < MIN_ENCODED_LINK_LIST_CHARS) return false
        if (trimmed.any { it == ':' || it == '{' || it == '[' }) return false
        return trimmed.all { ch ->
            ch.isLetterOrDigit() || ch == '+' || ch == '/' || ch == '=' ||
                ch == '-' || ch == '_' || ch.isWhitespace()
        }
    }

    fun parse(text: String): ParsedSubscription {        val root = loadYaml(text)
        val warnings = mutableListOf<String>()
        val providers = root["proxy-providers"]
        val hasProviders = providers is Map<*, *> && providers.isNotEmpty()
        if (hasProviders) {
            warnings += "Подписка содержит proxy-providers. Прямое подключение через Yggdrasil " +
                "для таких профилей недоступно: преобразование внешних провайдеров небезопасно."
        }
        if (root.containsKey("rule-providers")) {
            warnings += "Профиль использует rule-providers — они сохраняются без изменений."
        }

        val rawProxies = root["proxies"]
            ?: throw SubscriptionParseException(
                if (hasProviders) {
                    "В подписке нет явного списка proxies, только внешние proxy-providers. " +
                        "Такой формат не поддерживается в MVP."
                } else {
                    "В конфигурации отсутствует обязательный список proxies"
                },
            )
        if (rawProxies !is List<*>) {
            throw SubscriptionParseException("Поле proxies должно быть списком")
        }
        if (rawProxies.isEmpty()) {
            throw SubscriptionParseException(
                if (hasProviders) {
                    "В подписке нет явного списка proxies, только внешние proxy-providers. " +
                        "Такой формат не поддерживается в MVP."
                } else {
                    "Список proxies пуст"
                },
            )
        }

        val result = mutableListOf<ProxyInfo>()
        val duplicates = mutableSetOf<String>()
        rawProxies.forEachIndexed { index, item ->
            if (item !is Map<*, *>) {
                throw SubscriptionParseException("Прокси #${index + 1}: ожидался объект")
            }
            val name = item["name"]?.toString()?.trim().orEmpty()
            val type = item["type"]?.toString()?.trim().orEmpty()
            val server = item["server"]?.toString()?.trim().orEmpty()
            val port = when (val rawPort = item["port"]) {
                is Number -> rawPort.toInt()
                is String -> rawPort.toIntOrNull() ?: 0
                else -> 0
            }
            if (name.isBlank()) {
                throw SubscriptionParseException("Прокси #${index + 1}: отсутствует имя")
            }
            if (type.isBlank()) {
                throw SubscriptionParseException("Прокси «$name»: отсутствует тип")
            }
            if (server.isBlank()) {
                throw SubscriptionParseException("Прокси «$name»: отсутствует адрес сервера")
            }
            if (port !in 1..65535) {
                throw SubscriptionParseException("Прокси «$name»: некорректный порт")
            }
            val stable = stableKey(type, name)
            if (!duplicates.add(stable)) {
                warnings += "Найдены прокси с одинаковым именем и типом: «$name». " +
                    "Привязки к ним будут помечены для ручной проверки."
            }
            val secretPart = (item["uuid"] ?: item["password"] ?: item["cipher"] ?: "").toString()
            val tls = item["tls"] == true ||
                type.lowercase() in setOf("hysteria", "hysteria2", "tuic", "anytls")
            val network = item["network"]?.toString().orEmpty()
            val sni = (item["servername"] ?: item["sni"] ?: item["server-name"] ?: "").toString()
            result += ProxyInfo(
                name = name,
                type = type,
                server = server,
                port = port,
                stableKey = stable,
                fingerprint = fingerprint(stable, server, port, network, tls, sni, secretPart),
                network = network,
                tls = tls,
                sni = sni,
                udp = item["udp"] == true,
                index = index,
            )
        }
        return ParsedSubscription(result, warnings.distinct(), hasProviders)
    }

    fun stableKey(type: String, name: String): String =
        Hashing.sha256(type.lowercase(), name.trim())

    fun fingerprint(
        stableKey: String,
        server: String,
        port: Int,
        network: String,
        tls: Boolean,
        sni: String,
        secret: String,
    ): String = Hashing.sha256(
        stableKey,
        server,
        port.toString(),
        network,
        tls.toString(),
        sni,
        Hashing.sha256(secret),
    ).take(32)

    fun dump(root: Map<String, Any?>): String {
        val options = DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            isPrettyFlow = false
            indent = 2
            indicatorIndent = 0
            width = 4096
            lineBreak = DumperOptions.LineBreak.UNIX
        }
        return Yaml(Representer(options), options).dump(root)
    }
}
