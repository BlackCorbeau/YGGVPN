package com.example.vpnygg.util

import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object TextFormat {
    fun time(ts: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ts))

    fun dateTime(ts: Long): String =
        if (ts <= 0L) "никогда" else SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(ts))

    fun bytes(value: Long): String {
        if (value < 1024) return "$value Б"
        val units = arrayOf("КБ", "МБ", "ГБ", "ТБ")
        var amount = value.toDouble()
        var unit = -1
        while (amount >= 1024 && unit < units.lastIndex) {
            amount /= 1024
            unit++
        }
        return "%.1f %s".format(amount, units[unit])
    }

    fun maskSecret(value: String, visible: Int = 4): String {
        if (value.isBlank()) return ""
        if (value.length <= visible) return "•".repeat(value.length)
        return "•".repeat((value.length - visible).coerceAtMost(20)) + value.takeLast(visible)
    }

    fun maskUrl(url: String): String {
        if (url.isBlank()) return ""
        return try {
            val parsed = java.net.URI(url)
            val query = parsed.query
            if (query.isNullOrBlank()) {
                url
            } else {
                url.substringBefore("?") + "?•••"
            }
        } catch (_: Exception) {
            url.substringBefore("?").take(48)
        }
    }

    fun shortAddress(address: String, keep: Int = 10): String {
        if (address.length <= keep * 2 + 3) return address
        return address.take(keep) + "…" + address.takeLast(keep)
    }

    fun duration(startedAt: Long): String {
        if (startedAt <= 0L) return "—"
        val seconds = ((System.currentTimeMillis() - startedAt) / 1000).coerceAtLeast(0)
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}

object Validation {
    private val hostnameRegex = Regex("^[a-zA-Z0-9]([a-zA-Z0-9._-]*[a-zA-Z0-9])?$")

    fun isYggdrasilIpv6(input: String): Boolean {
        val host = input.trim().removePrefix("[").removeSuffix("]")
        if (!host.contains(':')) return false
        return try {
            val address = InetAddress.getByName(host)
            if (address !is Inet6Address) return false
            val bytes = address.address
            // Yggdrasil uses 200::/7; deployed addresses start with 0x02 or 0x03.
            (bytes[0].toInt() and 0xFE) == 0x02
        } catch (_: UnknownHostException) {
            false
        }
    }

    fun normalizeYggdrasilIpv6(input: String): String =
        input.trim().removePrefix("[").removeSuffix("]")

    fun isValidPort(port: Int): Boolean = port in 1..65535

    fun isValidLocalPort(port: Int): Boolean = port in 1024..65535

    fun isValidHost(input: String): Boolean {
        val host = input.trim().removePrefix("[").removeSuffix("]")
        if (host.isBlank()) return false
        if (host.contains(':')) return isYggdrasilIpv6(host)
        return hostnameRegex.matches(host)
    }

    fun isValidPeerUri(input: String): Boolean {
        val value = input.trim()
        if (value.isBlank()) return false
        if (value.startsWith("tcp://") || value.startsWith("tls://") ||
            value.startsWith("quic://") || value.startsWith("ws://") ||
            value.startsWith("wss://")
        ) {
            return parsePeerHostPort(value.substringAfter("://")) != null
        }
        return parsePeerHostPort(value) != null
    }

    fun normalizePeerUri(input: String): String {
        val value = input.trim()
        return if (value.contains("://")) value else "tcp://$value"
    }

    fun parsePeerHostPort(value: String): Pair<String, Int>? {
        val withoutPath = value.substringBefore('/').substringBefore('?')
        val host: String
        val portText: String
        if (withoutPath.startsWith("[")) {
            val end = withoutPath.indexOf(']')
            if (end <= 0 || end + 2 > withoutPath.length) return null
            host = withoutPath.substring(1, end)
            portText = withoutPath.substring(end + 2)
        } else {
            val index = withoutPath.lastIndexOf(':')
            if (index <= 0) return null
            host = withoutPath.substring(0, index)
            portText = withoutPath.substring(index + 1)
        }
        if (host.isBlank()) return null
        val port = portText.toIntOrNull() ?: return null
        if (!isValidPort(port)) return null
        return host to port
    }
}
