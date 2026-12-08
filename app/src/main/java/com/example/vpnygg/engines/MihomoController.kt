package com.example.vpnygg.engines

import android.content.Context
import android.os.Build
import com.example.vpnygg.data.CoreProxy
import com.example.vpnygg.data.ProxyStatus
import com.example.vpnygg.subscription.SubscriptionParser
import io.github.oviron.libmihomo.Clash
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * A TUN file descriptor produced by [android.net.VpnService.Builder].
 *
 * The native core takes ownership of [fd] once [Clash.startTUN] succeeds.
 * Until then [closeIfOwned] closes it exactly once, avoiding the double-close
 * that makes Android abort the process (fdsan).
 */
class TunLease(
    val fd: Int,
    val address: String,
    val dns: String,
    val mtu: Int,
) {
    private val owned = AtomicBoolean(true)

    fun transferToCore() {
        owned.set(false)
    }

    fun closeIfOwned() {
        if (owned.compareAndSet(true, false) && fd >= 0) {
            runCatching { android.os.ParcelFileDescriptor.adoptFd(fd).close() }
        }
    }
}

/**
 * Owns the embedded Mihomo core.
 *
 * Mihomo is started in two stages:
 *  1. [Clash.quickSetup] applies the generated YAML from `<home>/config.yaml`
 *     and starts mihomo's internal listeners.
 *  2. [Clash.startTUN] attaches the Android VpnService TUN fd and installs the
 *     socket-protect hook used for mihomo's own outbound sockets.
 *
 * The YAML is sanitized before it reaches the core: TUN is disabled (Android
 * owns the interface), LAN listeners are removed and `allow-lan` is forced off.
 * The original subscription file is never rewritten.
 */
class MihomoController(private val context: Context) {
    private val runtimeDir = File(context.filesDir, "runtime").apply { mkdirs() }

    /** Mihomo always reads `<home-dir>/config.yaml`. */
    val runtimeConfigFile: File get() = File(runtimeDir, "config.yaml")

    /**
     * Writes the generated runtime configuration into protected app storage.
     * The original subscription text is never modified or uploaded.
     */
    fun writeRuntime(yaml: String, routingMode: String? = null): File {
        // Fail before touching the previous working runtime file if the new
        // one cannot be parsed. This keeps the last known-good config intact.
        SubscriptionParser.loadYaml(yaml)
        val sanitized = sanitize(yaml, routingMode)
        SubscriptionParser.loadYaml(sanitized)
        val temp = File(runtimeDir, "config.yaml.tmp")
        temp.writeText(sanitized)
        if (!temp.renameTo(runtimeConfigFile)) {
            runtimeConfigFile.writeText(sanitized)
            temp.delete()
        }
        runCatching {
            runtimeConfigFile.setReadable(false, false)
            runtimeConfigFile.setReadable(true, true)
            runtimeConfigFile.setWritable(false, false)
            runtimeConfigFile.setWritable(true, true)
        }
        return runtimeConfigFile
    }

    /**
     * Mihomo must not create its own TUN and must not expose proxy listeners.
     * Android VpnService owns the VPN interface; the app only needs mihomo's
     * outbound proxy engine and TUN packet processing.
     */
    private fun sanitize(yaml: String, routingMode: String? = null): String {
        val root = SubscriptionParser.loadYaml(yaml).toMutableMap()
        val tun = (root["tun"] as? Map<*, *>)?.toMutableMap() ?: mutableMapOf()
        tun["enable"] = false
        root["tun"] = tun
        root["allow-lan"] = false
        if (!routingMode.isNullOrBlank()) {
            root["mode"] = routingMode
        }
        // Inbound proxy listeners are unnecessary for a full-tunnel VPN. Force
        // them to an explicit 0 instead of deleting the keys: mihomo would
        // otherwise re-enable its default listeners (7890/7891) after parsing.
        listOf("port", "socks-port", "mixed-port", "redir-port", "tproxy-port")
            .forEach { root[it] = 0 }
        // Subscriptions may declare custom inbound listeners as well. The VPN
        // only needs outbound proxies and the Android-owned TUN, so drop them
        // and any DNS server listener they may have configured. This keeps the
        // device from exposing an unauthenticated proxy or DNS resolver on the
        // local network.
        root.remove("listeners")
        val dns = (root["dns"] as? Map<*, *>)?.toMutableMap()
        if (dns != null) {
            dns.remove("listen")
            root["dns"] = dns
        }
        // Never expose the RESTful controller or its secret on a VPN tunnel.
        listOf(
            "external-controller",
            "external-controller-tls",
            "external-controller-unix",
            "external-controller-pipe",
            "external-controller-cors",
            "external-ui",
            "secret",
        ).forEach { root.remove(it) }
        return SubscriptionParser.dump(root)
    }

    fun runtimeConfigPath(): String =
        if (runtimeConfigFile.exists()) runtimeConfigFile.absolutePath else ""

    fun clearRuntime() {
        runCatching { runtimeConfigFile.delete() }
        runCatching { File(runtimeDir, "config.yaml.tmp").delete() }
        runCatching { File(runtimeDir, "mihomo-runtime.yaml").delete() }
    }

    fun isNativeCoreBundled(): Boolean {
        val dir = File(context.applicationInfo.nativeLibraryDir)
        return File(dir, "libclash.so").exists() && File(dir, "libmihomo-jni.so").exists()
    }

    fun availabilityError(): String =
        if (isNativeCoreBundled()) {
            "Ядро Mihomo встроено, но не загрузилось. Проверьте ABI устройства (нужен arm64-v8a)."
        } else {
            "Ядро Mihomo не встроено в этот APK. Добавьте app/libs/libmihomo-android.aar."
        }

    /**
     * Applies the runtime config and attaches [tunProvider]'s TUN fd.
     *
     * [protect] must call `VpnService.protect(fd)` so mihomo's proxy sockets
     * bypass the VPN interface. It is safe to call from native worker threads.
     */
    fun start(
        tunProvider: () -> TunLease,
        protect: (Int) -> Boolean,
    ): Result<Unit> {
        if (!isNativeCoreBundled()) {
            return Result.failure(IllegalStateException(availabilityError()))
        }
        if (!runtimeConfigFile.exists()) {
            return Result.failure(IllegalStateException("Runtime-конфигурация Mihomo не подготовлена"))
        }
        return try {
            Clash.load(context.applicationInfo.nativeLibraryDir)
            Clash.assertReady()

            val home = runtimeDir.absolutePath
            val initParams = buildJsonObject {
                put("home-dir", home)
                put("version", Build.VERSION.SDK_INT)
            }.toString()
            val setupParams = """{"selected-map":{}}"""
            val setupError = awaitQuickSetup(initParams, setupParams)
            if (setupError.isNotEmpty()) {
                return Result.failure(IllegalStateException("Mihomo: $setupError"))
            }

            val lease = tunProvider()
            try {
                Clash.startTUN(
                    fd = lease.fd,
                    protect = { fd -> protect(fd) },
                    resolverProcess = { _, _, _, _ -> "" },
                    device = "vpnygg0",
                    stack = "mixed",
                    address = lease.address,
                    dns = lease.dns,
                    mtu = lease.mtu,
                )
                lease.transferToCore()
            } catch (t: Throwable) {
                lease.closeIfOwned()
                throw t
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(friendly(t), t))
        }
    }

    fun stop() {
        if (!Clash.isLoaded()) return
        runCatching { Clash.stopTun() }
    }

    // ---------------------------------------------------------------------
    // Runtime proxy actions (work only after quickSetup/start)
    // ---------------------------------------------------------------------

    fun isReady(): Boolean = Clash.isLoaded()

    suspend fun queryProxyStatus(): Result<ProxyStatus> = runCatching {
        require(isReady()) { "Mihomo не запущен" }
        val raw = invokeAction(buildAction("getProxies"))
        val envelope = parseEnvelope(raw)
        if (envelope.code != 0) error(envelope.errorMessage.ifBlank { "Не удалось получить прокси" })
        val payload = envelope.dataAsObject()
        val proxies = payload["proxies"]?.jsonObject ?: error("Ответ Mihomo не содержит proxies")
        resolveProxyStatus(proxies)
    }

    suspend fun testDelay(proxyName: String): Result<Int> = runCatching {
        require(isReady()) { "Mihomo не запущен" }
        val data = buildJsonObject {
            put("proxy-name", proxyName)
            put("test-url", "https://www.gstatic.com/generate_204")
            put("timeout", 5000)
        }.toString()
        val raw = invokeAction(buildAction("testDelay", JsonPrimitive(data)))
        val envelope = parseEnvelope(raw)
        if (envelope.code != 0) error(envelope.errorMessage.ifBlank { "Тест задержки не выполнен" })
        envelope.dataAsInt() ?: error("Mihomo не вернул задержку")
    }

    suspend fun changeProxy(group: String, proxyName: String): Result<Unit> = runCatching {
        require(isReady()) { "Mihomo не запущен" }
        val data = buildJsonObject {
            put("group-name", group)
            put("proxy-name", proxyName)
        }.toString()
        val raw = invokeAction(buildAction("changeProxy", JsonPrimitive(data)))
        val envelope = parseEnvelope(raw)
        if (envelope.code != 0) error(envelope.errorMessage.ifBlank { "Не удалось переключить прокси" })
    }

    suspend fun queryAllProxies(): Result<List<CoreProxy>> = runCatching {
        require(isReady()) { "Mihomo не запущен" }
        val raw = invokeAction(buildAction("getProxies"))
        val envelope = parseEnvelope(raw)
        if (envelope.code != 0) error(envelope.errorMessage.ifBlank { "Не удалось получить прокси" })
        val payload = envelope.dataAsObject()
        val proxies = payload["proxies"]?.jsonObject ?: error("Ответ Mihomo не содержит proxies")
        val entries = proxies.mapValues { (_, value) -> runCatching { value.jsonObject }.getOrNull() }

        fun isGroup(obj: JsonObject): Boolean = isSelectorGroup(obj)
        fun isMeta(name: String): Boolean = isMetaProxy(name)

        // Build group membership so we can annotate leaf proxies with their group.
        val leafGroup = linkedMapOf<String, String>() // leafName -> first group name
        entries.forEach { (name, obj) ->
            if (obj == null) return@forEach
            if (isGroup(obj)) {
                val all = (obj["all"] as? JsonArray)?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull
                }.orEmpty()
                all.forEach { child ->
                    if (!leafGroup.containsKey(child)) leafGroup[child] = name
                }
            }
        }

        // Prefer leaf proxies (non-group, non-meta). Keep stable order: groups' all lists first, then rest.
        val ordered = linkedSetOf<String>()
        entries.forEach { (name, obj) ->
            if (obj == null) return@forEach
            if (isGroup(obj)) {
                val all = (obj["all"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                all.forEach { ordered.add(it) }
            }
        }
        entries.keys.forEach { ordered.add(it) }

        ordered.mapNotNull { name ->
            val obj = entries[name] ?: return@mapNotNull null
            if (isGroup(obj)) return@mapNotNull null
            if (isMeta(name)) return@mapNotNull null
            val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            CoreProxy(
                name = name,
                type = type,
                now = "",
                delayMs = extractDelay(obj) ?: -1,
                group = leafGroup[name].orEmpty(),
            )
        }
    }

    private data class Envelope(
        val code: Int,
        val data: JsonElement?,
        val errorMessage: String = "",
    )

    private fun buildAction(method: String, data: JsonElement? = null): String =
        buildJsonObject {
            put("id", method + "-" + System.currentTimeMillis())
            put("method", method)
            if (data != null) put("data", data) else put("data", JsonNull)
        }.toString()

    private fun awaitInvokeAction(actionJson: String): String {
        val latch = CountDownLatch(1)
        val result = AtomicReference("")
        Clash.invokeAction(actionJson) { message ->
            result.set(message ?: "")
            latch.countDown()
        }
        if (!latch.await(ACTION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw IllegalStateException("Mihomo не ответил на запрос за $ACTION_TIMEOUT_SECONDS с")
        }
        return result.get()
    }

    private suspend fun invokeAction(actionJson: String): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { awaitInvokeAction(actionJson) }

    private fun parseEnvelope(raw: String): Envelope {
        if (raw.isBlank()) return Envelope(code = -1, data = null, errorMessage = "Пустой ответ Mihomo")
        val root = runCatching { actionJson.parseToJsonElement(raw).jsonObject }.getOrElse {
            // Some bridges may return plain error text.
            return Envelope(code = -1, data = JsonPrimitive(raw), errorMessage = raw)
        }
        val code = root["code"]?.jsonPrimitive?.intOrNull ?: 0
        val data = root["data"]
        val error = if (code != 0) {
            when (data) {
                is JsonPrimitive -> data.contentOrNull.orEmpty()
                else -> data?.toString().orEmpty()
            }
        } else ""
        return Envelope(code = code, data = data, errorMessage = error)
    }

    private fun Envelope.dataAsObject(): JsonObject {
        val element = data ?: error("Пустой ответ Mihomo")
        return when (element) {
            is JsonObject -> element
            is JsonPrimitive -> {
                val text = element.contentOrNull.orEmpty()
                runCatching { actionJson.parseToJsonElement(text).jsonObject }
                    .getOrElse { error("Некорректный ответ Mihomo") }
            }
            else -> error("Некорректный формат ответа Mihomo")
        }
    }

    private fun Envelope.dataAsInt(): Int? {
        val element = data ?: return null
        return when (element) {
            is JsonPrimitive -> element.intOrNull ?: element.contentOrNull?.toIntOrNull()
            else -> null
        }
    }

    private fun resolveProxyStatus(proxies: JsonObject): ProxyStatus {
        val entries = proxies.mapValues { (_, value) -> runCatching { value.jsonObject }.getOrNull() }

        fun obj(name: String): JsonObject? = entries[name]
        fun nameOf(o: JsonObject): String = o["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        fun typeOf(o: JsonObject?): String = o?.get("type")?.jsonPrimitive?.contentOrNull.orEmpty()
        fun nowOf(o: JsonObject): String = o["now"]?.jsonPrimitive?.contentOrNull.orEmpty()

        // Follow Selector/URLTest/Fallback chain to the leaf proxy node.
        fun resolveLeaf(start: String, limit: Int = 8): String {
            var current = start
            repeat(limit) {
                val node = obj(current) ?: return current
                if (!isSelectorGroup(node)) return current
                val next = nowOf(node)
                if (next.isBlank() || next == current) return current
                current = next
            }
            return current
        }

        val groups = entries.values.filterNotNull().filter { isSelectorGroup(it) }
        val global = obj("GLOBAL")?.takeIf { isSelectorGroup(it) }
        val primary = global ?: groups.firstOrNull()

        // Pick a meaningful selector group for display (prefer one whose leaf is a real proxy).
        val displayGroup = run {
            val candidates = listOfNotNull(global) + groups.filter { it !== global }
            candidates.firstOrNull { g ->
                val leaf = resolveLeaf(nowOf(g))
                leaf.isNotBlank() && leaf != "DIRECT" && leaf != "REJECT" && !isSelectorGroup(obj(leaf) ?: buildJsonObject { })
            } ?: primary
        }

        if (displayGroup != null) {
            val groupName = nameOf(displayGroup).ifBlank { "GLOBAL" }
            val selected = nowOf(displayGroup)
            val leafName = resolveLeaf(selected.ifBlank { groupName })
            val leaf = obj(leafName)
            val delay = extractDelay(leaf) ?: extractDelay(obj(selected)) ?: extractDelay(displayGroup) ?: -1
            val displayName = when {
                leafName.isNotBlank() -> leafName
                selected.isNotBlank() -> selected
                else -> groupName
            }
            return ProxyStatus(
                name = displayName,
                group = groupName,
                type = typeOf(leaf).ifBlank { typeOf(obj(selected)) },
                delayMs = delay,
                checkedAt = System.currentTimeMillis(),
                source = "mihomo",
            )
        }

        val first = entries.entries.firstOrNull { it.value != null && !isMetaProxy(it.key) }
            ?: entries.entries.firstOrNull { it.value != null }
        val o = first?.value
        val name = o?.let { nameOf(it) }?.ifBlank { first?.key.orEmpty() }.orEmpty()
        return ProxyStatus(
            name = name,
            type = typeOf(o),
            delayMs = extractDelay(o) ?: -1,
            checkedAt = System.currentTimeMillis(),
            source = "mihomo",
        )
    }

    private fun isMetaProxy(name: String): Boolean =
        name.equals("DIRECT", true) || name.equals("REJECT", true) ||
            name.equals("REJECT-DROP", true) || name.equals("PASS", true) ||
            name.equals("COMPATIBLE", true) || name.equals("GLOBAL", true)

    private fun isSelectorGroup(obj: JsonObject): Boolean {
        val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return type.equals("Selector", true) || type.equals("URLTest", true) ||
            type.equals("Fallback", true) || type.equals("LoadBalance", true) ||
            (obj["all"] is JsonArray && obj["now"] is JsonPrimitive)
    }

    private fun extractDelay(obj: JsonObject?): Int? {
        if (obj == null) return null
        // Common shapes: history: [{delay: 123, time: "..."}]
        val history = obj["history"] as? JsonArray
        val last = history?.lastOrNull() as? JsonObject
        val historyDelay = last?.get("delay")?.jsonPrimitive?.intOrNull
            ?: last?.get("delay")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        if (historyDelay != null && historyDelay > 0) return historyDelay
        // Some cores expose extra.delayMs or delay
        val direct = obj["delay"]?.jsonPrimitive?.intOrNull
        if (direct != null && direct > 0) return direct
        return null
    }

    companion object {
        private const val QUICK_SETUP_TIMEOUT_SECONDS = 30L
        private const val ACTION_TIMEOUT_SECONDS = 15L
        private val actionJson = Json { ignoreUnknownKeys = true }
    }

    private fun awaitQuickSetup(initParams: String, setupParams: String): String {
        val latch = CountDownLatch(1)
        val result = AtomicReference("")
        Clash.quickSetup(initParams, setupParams) { message ->
            result.set(message ?: "")
            latch.countDown()
        }
        if (!latch.await(QUICK_SETUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw IllegalStateException("Mihomo не применил конфигурацию за $QUICK_SETUP_TIMEOUT_SECONDS с")
        }
        return result.get()
    }

    private fun friendly(error: Throwable): String {
        val message = error.message ?: error.javaClass.simpleName
        return if (message.length > 300) message.take(300) + "…" else message
    }
}
