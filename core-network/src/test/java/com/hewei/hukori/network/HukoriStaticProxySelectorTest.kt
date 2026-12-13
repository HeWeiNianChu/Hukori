package com.hewei.hukori.network

import java.net.*
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class HukoriStaticProxySelectorTest {
    private val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.invalid", 8080))
    @Test fun exactAndLeadingOrTrailingMasksFollowPlatformHostSemantics() {
        val selector = HukoriStaticProxySelector(proxy, listOf("EXACT.example", "*.lan", "internal*", "literal.x*y"))
        for (host in listOf("exact.example", "a.lan", "INTERNAL-host", "localhost", "127.4.3.2", "[::1]"))
            assertEquals(host, listOf(Proxy.NO_PROXY), selector.select(URI("https://$host/path")))
        for (host in listOf("lan", "notexact.example", "a.lan.attacker.example", "literal.xzy"))
            assertEquals(host, listOf(proxy), selector.select(URI("http://$host/")))
    }
    @Test fun emptyExclusionsDoNotInventLoopbackBypass() {
        val selector = HukoriStaticProxySelector(proxy, emptyList())
        assertEquals(listOf(proxy), selector.select(URI("http://localhost/")))
        assertEquals(listOf(proxy), selector.select(URI("https://[::1]/")))
    }
    @Test fun failureNeverAddsAnUnrequestedDirectRouteOrChangesGlobalSelector() {
        val before=ProxySelector.getDefault()
        val selector=HukoriStaticProxySelector(proxy,listOf("*.lan"))
        val uri=URI("https://outside.example/")
        selector.connectFailed(uri,proxy.address(),IOException("fixture"))
        assertEquals(listOf(proxy),selector.select(uri));assertSame(before,ProxySelector.getDefault())
    }
}
