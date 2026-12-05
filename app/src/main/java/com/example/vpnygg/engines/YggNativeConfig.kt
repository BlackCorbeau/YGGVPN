package com.example.vpnygg.engines

import com.example.vpnygg.data.YggConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Builds the JSON document expected by the Yggstack gomobile bridge.
 *
 * The main process builds it (it owns the encrypted identity and the config
 * editor) and sends it to the `:ygg` process, which never touches app state.
 */
object YggNativeConfig {
    fun build(config: YggConfig, privateKeyHex: String): String {
        require(privateKeyHex.length == 128) {
            "Приватный ключ Yggdrasil имеет неверный формат: ожидается 128 hex-символов"
        }
        val peers = config.peers.filter { it.enabled }.map { it.uri }.distinct()
        val json: JsonObject = buildJsonObject {
            put("PrivateKey", privateKeyHex)
            put("Certificate", JsonNull)
            put("Peers", JsonArray(peers.map { JsonPrimitive(it) }))
            put("InterfacePeers", JsonObject(emptyMap()))
            put("Listen", JsonArray(emptyList()))
            put("AdminListen", "none")
            put("MulticastInterfaces", JsonArray(emptyList()))
            put("AllowedPublicKeys", JsonArray(emptyList()))
            put("GroupPassword", "")
            put("IfName", "auto")
            put("IfMTU", 65535)
            put("NodeInfoPrivacy", false)
            put("NodeInfo", JsonNull)
        }
        return Json.encodeToString(JsonObject.serializer(), json)
    }

    fun socksAddress(config: YggConfig): String =
        if (config.socksEnabled && config.socksPort in 1..65535) {
            "127.0.0.1:${config.socksPort}"
        } else {
            ""
        }

    fun httpAddress(config: YggConfig): String =
        if (config.httpEnabled && config.httpPort in 1..65535) {
            "127.0.0.1:${config.httpPort}"
        } else {
            ""
        }

    fun dnsServer(config: YggConfig): String =
        if (config.dnsServer.isBlank()) "" else config.dnsServer
}
