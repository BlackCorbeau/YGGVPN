package com.example.vpnygg

import com.example.vpnygg.subscription.RuntimeConfigException
import com.example.vpnygg.subscription.RuntimeConfigGenerator
import com.example.vpnygg.subscription.SubscriptionParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeConfigGeneratorTest {
    @Test
    fun replacesOnlyBoundProxyAndKeepsEverythingElse() {
        val result = RuntimeConfigGenerator.generate(
            profile = TestFixtures.profile(),
            bindings = listOf(TestFixtures.binding(proxyIndex = 0)),
            endpoints = listOf(TestFixtures.endpoint()),
            localPorts = mapOf("binding-1" to 23456),
        )
        val root = SubscriptionParser.loadYaml(result.yaml)
        @Suppress("UNCHECKED_CAST")
        val proxies = root["proxies"] as List<Map<String, Any?>>
        val first = proxies[0]
        assertEquals("127.0.0.1", first["server"])
        assertEquals(23456, (first["port"] as Number).toInt())
        assertEquals("node.example.com", first["servername"])
        assertEquals("11111111-2222-3333-4444-555555555555", first["uuid"])
        assertEquals("xtls-rprx-vision", first["flow"])
        assertEquals("chrome", first["client-fingerprint"])
        val reality = first["reality-opts"] as Map<*, *>
        assertEquals(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            reality["public-key"],
        )
        assertEquals("0123456789abcdef", reality["short-id"])

        val second = proxies[1]
        assertEquals("b.example.com", second["server"])
        assertEquals(8443, (second["port"] as Number).toInt())
        assertEquals("super-secret", second["password"])

        assertEquals(1, result.modifiedProxies)
        assertTrue(result.issues.isEmpty())
    }

    @Test
    fun derivesSniFromOriginalHostBeforeAddressReplacement() {
        val result = RuntimeConfigGenerator.generate(
            profile = TestFixtures.profile(),
            bindings = listOf(TestFixtures.binding(proxyIndex = 2)),
            endpoints = listOf(TestFixtures.endpoint()),
            localPorts = mapOf("binding-1" to 25000),
        )
        val root = SubscriptionParser.loadYaml(result.yaml)
        @Suppress("UNCHECKED_CAST")
        val proxies = root["proxies"] as List<Map<String, Any?>>
        val third = proxies[2]
        assertEquals("127.0.0.1", third["server"])
        assertEquals(25000, (third["port"] as Number).toInt())
        assertEquals("c.example.com", third["servername"])
    }

    @Test
    fun doesNotInjectSniForIpLiteralWithoutTlsName() {
        val yaml = """
            proxies:
              - name: ip-only
                type: vless
                server: 198.51.100.7
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
                tls: true
        """.trimIndent()
        val parsed = SubscriptionParser.parse(yaml)
        val profile = TestFixtures.profile().copy(id = "ip-profile", originalConfig = yaml, proxies = parsed.proxies)
        val binding = TestFixtures.binding(id = "ip-binding").copy(
            profileId = "ip-profile",
            proxyStableKey = parsed.proxies[0].stableKey,
            proxyName = parsed.proxies[0].name,
        )
        val result = RuntimeConfigGenerator.generate(
            profile = profile,
            bindings = listOf(binding),
            endpoints = listOf(TestFixtures.endpoint()),
            localPorts = mapOf("ip-binding" to 26000),
        )
        val root = SubscriptionParser.loadYaml(result.yaml)
        @Suppress("UNCHECKED_CAST")
        val proxy = (root["proxies"] as List<Map<String, Any?>>)[0]
        assertEquals("127.0.0.1", proxy["server"])
        assertTrue(proxy["servername"] == null)
    }

    @Test
    fun differentBindingsGetDifferentLocalPorts() {
        val result = RuntimeConfigGenerator.generate(
            profile = TestFixtures.profile(),
            bindings = listOf(
                TestFixtures.binding(proxyIndex = 0, id = "b1"),
                TestFixtures.binding(proxyIndex = 2, id = "b2"),
            ),
            endpoints = listOf(TestFixtures.endpoint()),
            localPorts = mapOf("b1" to 27001, "b2" to 27002),
        )
        val root = SubscriptionParser.loadYaml(result.yaml)
        @Suppress("UNCHECKED_CAST")
        val proxies = root["proxies"] as List<Map<String, Any?>>
        assertEquals(27001, (proxies[0]["port"] as Number).toInt())
        assertEquals(27002, (proxies[2]["port"] as Number).toInt())
        assertEquals("127.0.0.1", proxies[0]["server"])
        assertEquals("127.0.0.1", proxies[2]["server"])
        // original servers preserved as SNI
        assertEquals("node.example.com", proxies[0]["servername"])
        assertEquals("c.example.com", proxies[2]["servername"])
    }

    @Test
    fun severalProxiesCanShareOneEndpointPort() {
        val result = RuntimeConfigGenerator.generate(
            profile = TestFixtures.profile(),
            bindings = listOf(
                TestFixtures.binding(proxyIndex = 0, id = "b1"),
                TestFixtures.binding(proxyIndex = 2, id = "b2"),
            ),
            endpoints = listOf(TestFixtures.endpoint()),
            localPorts = mapOf("b1" to 27000, "b2" to 27000),
        )
        val root = SubscriptionParser.loadYaml(result.yaml)
        @Suppress("UNCHECKED_CAST")
        val proxies = root["proxies"] as List<Map<String, Any?>>
        assertEquals(27000, (proxies[0]["port"] as Number).toInt())
        assertEquals(27000, (proxies[2]["port"] as Number).toInt())
        assertEquals(2, result.modifiedProxies)
    }

    @Test
    fun rejectsUdpEndpointInMvp() {
        val error = assertThrows(RuntimeConfigException::class.java) {
            RuntimeConfigGenerator.generate(
                profile = TestFixtures.profile(),
                bindings = listOf(TestFixtures.binding()),
                endpoints = listOf(TestFixtures.endpoint(transport = com.example.vpnygg.data.Transport.UDP)),
                localPorts = mapOf("binding-1" to 28000),
            )
        }
        assertTrue(error.message.orEmpty().contains("UDP"))
    }

    @Test
    fun reportsMissingProxyInsteadOfSilentlyRebinding() {
        val result = RuntimeConfigGenerator.generate(
            profile = TestFixtures.profile(),
            bindings = listOf(
                TestFixtures.binding().copy(proxyStableKey = "does-not-exist", proxyName = "removed"),
            ),
            endpoints = listOf(TestFixtures.endpoint()),
            localPorts = mapOf("binding-1" to 29000),
        )
        assertEquals(0, result.modifiedProxies)
        assertEquals(1, result.issues.size)
        assertEquals(com.example.vpnygg.data.MappingStatus.MISSING_PROXY, result.issues[0].status)
    }

    @Test
    fun rejectsProxyProviderProfiles() {
        val yaml = """
            proxy-providers:
              p:
                type: http
                url: https://example.com/p.yaml
            proxies: []
        """.trimIndent()
        val profile = TestFixtures.profile().copy(originalConfig = yaml)
        assertThrows(RuntimeConfigException::class.java) {
            RuntimeConfigGenerator.generate(
                profile = profile,
                bindings = listOf(TestFixtures.binding()),
                endpoints = listOf(TestFixtures.endpoint()),
                localPorts = mapOf("binding-1" to 21000),
            )
        }
    }
}
