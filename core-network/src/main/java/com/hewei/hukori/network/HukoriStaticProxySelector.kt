package com.hewei.hukori.network

import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.Locale
import java.util.regex.Pattern

/** An immutable per-Network proxy snapshot. No JVM properties or global selector are changed.
 * Exclusions follow AOSP Proxy / libcore DefaultProxySelector: leading OR trailing wildcard,
 * case-insensitive hosts, and the platform loopback defaults only for a non-empty mask. */
internal class HukoriStaticProxySelector(private val proxy: Proxy, exclusions: List<String>) : ProxySelector() {
    private val exclusions: Pattern? = exclusions.joinToString("|").let { configured ->
        if (configured.isEmpty()) null else {
            val masks = configured + "|localhost|127.*|[::1]|0.0.0.0|[::0]"
            Pattern.compile(masks.split('|').filter { it.isNotEmpty() }.joinToString("|") { mask ->
                val lower = mask.lowercase(Locale.ROOT)
                when {
                    lower.startsWith('*') -> ".*" + Pattern.quote(lower.substring(1))
                    lower.endsWith('*') -> Pattern.quote(lower.dropLast(1)) + ".*"
                    else -> Pattern.quote(lower)
                }
            })
        }
    }
    override fun select(uri: URI): List<Proxy> {
        require(uri.scheme in setOf("http", "https") && uri.host != null) { "HTTP 代理目标无效" }
        val excluded = exclusions?.matcher(uri.host.lowercase(Locale.ROOT))?.matches() == true
        return listOf(if (excluded) Proxy.NO_PROXY else proxy)
    }
    override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) {
        // A proxy failure never appends an implicit direct route.
    }
}
