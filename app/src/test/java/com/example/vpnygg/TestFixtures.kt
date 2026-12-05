package com.example.vpnygg

import com.example.vpnygg.data.ClashProfile
import com.example.vpnygg.data.ProxyBinding
import com.example.vpnygg.data.YggEndpoint
import com.example.vpnygg.subscription.ParsedSubscription
import com.example.vpnygg.subscription.SubscriptionParser

object TestFixtures {
    val sampleYaml = """
        mixed-port: 7890
        allow-lan: false
        proxies:
          - name: "node-a"
            type: vless
            server: 203.0.113.10
            port: 443
            uuid: 11111111-2222-3333-4444-555555555555
            network: tcp
            tls: true
            servername: node.example.com
            flow: xtls-rprx-vision
            client-fingerprint: chrome
            reality-opts:
              public-key: 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
              short-id: 0123456789abcdef
          - name: "node-b"
            type: trojan
            server: b.example.com
            port: 8443
            password: super-secret
          - name: "node-c"
            type: vless
            server: c.example.com
            port: 2053
            uuid: 99999999-8888-7777-6666-555555555555
            tls: true
        proxy-groups:
          - name: PROXY
            type: select
            proxies: [node-a, node-b, node-c]
        rules:
          - MATCH,PROXY
    """.trimIndent()

    fun parsed(): ParsedSubscription = SubscriptionParser.parse(sampleYaml)

    fun profile(): ClashProfile = ClashProfile(
        id = "profile-1",
        name = "Test profile",
        originalConfig = sampleYaml,
        proxies = parsed().proxies,
    )

    fun endpoint(
        id: String = "endpoint-1",
        transport: com.example.vpnygg.data.Transport = com.example.vpnygg.data.Transport.TCP,
    ): YggEndpoint = YggEndpoint(
        id = id,
        name = "Test endpoint",
        yggIpv6 = "200:aaaa:bbbb::1",
        remotePort = 8443,
        transport = transport,
    )

    fun binding(
        proxyIndex: Int = 0,
        endpointId: String = "endpoint-1",
        id: String = "binding-1",
    ): ProxyBinding {
        val proxy = parsed().proxies[proxyIndex]
        return ProxyBinding(
            id = id,
            profileId = "profile-1",
            proxyStableKey = proxy.stableKey,
            proxyName = proxy.name,
            proxyFingerprint = proxy.fingerprint,
            endpointId = endpointId,
            originalServer = proxy.server,
            originalPort = proxy.port,
        )
    }
}
