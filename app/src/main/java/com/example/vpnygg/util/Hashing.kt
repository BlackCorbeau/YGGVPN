package com.example.vpnygg.util

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

object Ids {
    fun newId(prefix: String = "id"): String =
        "$prefix-${UUID.randomUUID().toString().take(8)}"

    fun newToken(): String = UUID.randomUUID().toString()
}

object Hashing {
    fun sha256(vararg parts: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEach { part ->
            digest.update(part.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun randomHex(bytes: Int): String {
        val data = ByteArray(bytes)
        SecureRandom().nextBytes(data)
        return data.joinToString("") { "%02x".format(it) }
    }
}
