package com.hewei.hukori.screentools.worker

import android.content.Context
import com.hewei.hukori.screentools.link.*
import com.hewei.hukori.screentools.utils.UrlDetector
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** The only short-link network path; user action plus an enabled resolving rule is required. */
internal class HukoriToolLinks(private val context: Context, private val repository: HukoriToolRepository) {
    private val resolved = LinkedHashMap<String, String>()
    fun route(input: JSONObject, control: HukoriToolCancellation): JSONObject {
        val prefs = repository.preferences()
        val config = HukoriLinkConfig.read(prefs)
        val text = input.getString("text").also { require(it.length <= 65_536) }
        val raw = input.optString("url").ifBlank { LinkExtractor.extract(text, config.extracts).orEmpty() }
        require(raw.isNotBlank() && raw.length <= 8192) { "未找到可打开的链接" }
        val url = UrlDetector.normalizeForOpening(raw) ?: raw
        val preview = input.optBoolean("preview")
        val result = if (input.optBoolean("bypassRules")) LinkDispatchResult.SystemDefault(url) else
            LinkDispatcher.routeWithRules(url, config.rules, config.exempts, input.optString("sourcePackage"), text,
                resolver = { if (preview) null else resolve(it, control) }, check = control::ensureActive)
        val rule = (result as? LinkDispatchResult.Routed)?.rule
        val destination = when (result) {
            is LinkDispatchResult.Routed -> result.url
            is LinkDispatchResult.Exempted -> result.url
            is LinkDispatchResult.SystemDefault -> result.url
            LinkDispatchResult.NoRule -> url
            LinkDispatchResult.Failed -> error("链接分发规则形成循环或输出无效")
        }
        return JSONObject().put("url", destination).put("package", rule?.targetPackage.orEmpty())
            .put("activity", rule?.component.orEmpty()).put("excludeFromRecents", rule?.excludeFromRecents ?: false)
            .put("freeform", prefs.optBoolean("key_link_open_in_small_window"))
            .put("ruleId", rule?.id.orEmpty())
    }
    private fun resolve(url: String, control: HukoriToolCancellation): String? {
        synchronized(resolved) { resolved[url] }?.let { return it }
        var current = url
        val visited = HashSet<String>()
        repeat(6) {
            control.ensureActive()
            if (!visited.add(current)) return null
            val source = try { URL(current) } catch (_: Exception) { return null }
            if (source.protocol !in setOf("http", "https")) return null
            val connection = (source.openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"; instanceFollowRedirects = false
                connectTimeout = 5000; readTimeout = 5000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            control.attach(connection::disconnect)
            try {
                control.ensureActive()
                when (connection.responseCode) {
                    301, 302, 303, 307, 308 -> {
                        val location = connection.getHeaderField("Location") ?: return null
                        require(location.length <= 8192)
                        val next = URL(source, location)
                        if (next.protocol !in setOf("http", "https")) return null
                        current = next.toString()
                    }
                    in 200..299 -> return current.takeIf { it != url }?.also { destination ->
                        synchronized(resolved) { if (resolved.size >= 64) resolved.remove(resolved.keys.first()); resolved[url] = destination }
                    }
                    else -> return null
                }
            } catch (error: Exception) { control.ensureActive(); return null }
            finally { control.detach(); connection.disconnect() }
        }
        return null
    }
    fun hit(id: String) {
        if (id.isBlank()) return
        repository.updatePreference(HukoriLinkConfig.KEY) { old ->
            val value = if (old == null) LinkConfigBackup() else HukoriLinkConfig.decode(old as String)
            HukoriLinkConfig.encode(value.copy(rules = value.rules.map {
                if (it.id == id) it.copy(hitCount = (it.hitCount.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), lastHitAt = System.currentTimeMillis()) else it
            }))
        }
    }
}
