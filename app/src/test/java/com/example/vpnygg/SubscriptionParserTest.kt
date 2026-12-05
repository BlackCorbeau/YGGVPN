package com.example.vpnygg

import com.example.vpnygg.subscription.SubscriptionParseException
import com.example.vpnygg.subscription.SubscriptionParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionParserTest {
    @Test
    fun parsesProxiesAndPreservesMetadata() {
        val parsed = SubscriptionParser.parse(TestFixtures.sampleYaml)
        assertEquals(3, parsed.proxies.size)
        assertEquals("node-a", parsed.proxies[0].name)
        assertEquals("vless", parsed.proxies[0].type)
        assertEquals("203.0.113.10", parsed.proxies[0].server)
        assertEquals(443, parsed.proxies[0].port)
        assertEquals("node.example.com", parsed.proxies[0].sni)
        assertTrue(parsed.proxies[0].tls)
        assertEquals("node-b", parsed.proxies[1].name)
        assertEquals(8443, parsed.proxies[1].port)
        assertFalse(parsed.proxies[1].tls)
        assertTrue(parsed.warnings.isEmpty())
    }

    @Test
    fun stableKeyIsIndependentOfPosition() {
        val first = SubscriptionParser.stableKey("vless", "node-a")
        val second = SubscriptionParser.stableKey("vless", "node-a")
        val other = SubscriptionParser.stableKey("vless", "node-b")
        assertEquals(first, second)
        assertTrue(first != other)
    }

    @Test
    fun duplicateNamesAreReported() {
        val yaml = """
            proxies:
              - {name: same, type: vless, server: a.example, port: 443}
              - {name: same, type: vless, server: b.example, port: 443}
        """.trimIndent()
        val parsed = SubscriptionParser.parse(yaml)
        assertEquals(2, parsed.proxies.size)
        assertTrue(parsed.warnings.any { it.contains("одинаковым именем") })
    }

    @Test
    fun rejectsHtmlResponse() {
        assertThrows(SubscriptionParseException::class.java) {
            SubscriptionParser.parse("<!DOCTYPE html><html><body>Login</body></html>")
        }
    }

    @Test
    fun reportsBase64LinkListWithActionableHint() {
        val encoded = "dmxlc3M6Ly9leGFtcGxlLmNvbTo0NDM=".repeat(4)
        val error = assertThrows(SubscriptionParseException::class.java) {
            SubscriptionParser.parse(encoded)
        }
        assertTrue(
            error.message.orEmpty().contains("список прокси-ссылок"),
        )
    }

    @Test
    fun rejectsProxyProviders() {
        val yaml = """
            proxy-providers:
              provider-1:
                type: http
                url: https://example.com/providers.yaml
            proxies: []
        """.trimIndent()
        val error = assertThrows(SubscriptionParseException::class.java) {
            SubscriptionParser.parse(yaml)
        }
        assertTrue(error.message.orEmpty().contains("proxy-providers"))
    }

    @Test
    fun rejectsMissingNameOrInvalidPort() {
        val yaml = """
            proxies:
              - {name: broken, type: vless, server: a.example, port: 0}
        """.trimIndent()
        assertThrows(SubscriptionParseException::class.java) {
            SubscriptionParser.parse(yaml)
        }
    }

    @Test
    fun roundTripDumpKeepsRealityOptions() {
        val root = SubscriptionParser.loadYaml(TestFixtures.sampleYaml)
        val dumped = SubscriptionParser.dump(root)
        val reloaded = SubscriptionParser.loadYaml(dumped)
        val proxies = reloaded["proxies"] as List<*>
        val first = proxies[0] as Map<*, *>
        val reality = first["reality-opts"] as Map<*, *>
        assertEquals("0123456789abcdef", reality["short-id"])
        assertEquals("xtls-rprx-vision", first["flow"])
        assertEquals(
            "11111111-2222-3333-4444-555555555555",
            first["uuid"],
        )
    }
}
