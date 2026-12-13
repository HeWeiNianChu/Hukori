package com.hewei.hukori.screentools

import android.content.ComponentName
import android.graphics.drawable.Drawable
import com.hewei.hukori.screentools.pin.HukoriPinShareTarget
import com.hewei.hukori.screentools.pin.HukoriPinShareTargets
import com.hewei.hukori.screentools.search.config.*
import com.hewei.hukori.screentools.ui.HukoriToolChoice
import com.hewei.hukori.screentools.workerclient.HukoriToolPlatformClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Actual launch acceptance is separate from target-app completion and optional input. */
internal class HukoriToolLaunch(private val host: HukoriScreenToolSession, private val platform: HukoriToolPlatformClient) {
    suspend fun launch(kind: String, text: String, image: JSONObject?, forceChooser: Boolean, engine: SearchEngine?): Boolean {
        if (kind in setOf("search", "translate")) {
            val key = if (kind == "search") "search" else "translation"
            if (host.preferences.optString("key_${key}_app").isBlank() && host.preferences.optString("key_${key}_link").isBlank()) {
                if (kind == "search") {
                    val tag = host.preferences.optString("key_default_engine_tag")
                    val selected = SearchEngine.toModelList(host.preferences.optString("search_engines", "[]"))?.find { it.tag == tag }
                    if (selected != null) return launch("engine", text, image, forceChooser, selected)
                }
                host.settings(kind); return false
            }
        }
        var rule = ""
        val input = if (kind == "link") {
            host.worker.call("routeLink", JSONObject().put("text", text).put("sourcePackage", host.data.sourcePackage)
                .put("bypassRules", forceChooser)).also { rule = it.optString("ruleId"); it.put("kind", "routedLink") }
        } else JSONObject().put("kind", kind).put("text", text).put("forceChooser", forceChooser && kind != "engine")
        image?.let { input.put("imageId", it.getString("imageId")) }
        var mode = SearchContentMode.TEXT
        if (kind == "engine") {
            val selected = requireNotNull(engine)
            mode = selected.resolveContentMode(text.isNotBlank(), image != null)
            if (mode == SearchContentMode.ASK) mode = when (HukoriToolChoice.select(host.context, host.overlays, "搜索内容", listOf("文字", "图片"))) {
                0 -> SearchContentMode.TEXT
                1 -> SearchContentMode.IMAGE
                else -> return false
            }
            check(mode != SearchContentMode.IMAGE || image != null) { "没有可搜索的图片" }
            input.put("engine", selected.toJson()).put("contentMode", mode.name).put("freeform", forceChooser)
        }
        return host.windows.external {
            val accepted = host.worker.launch(host.context, input)
            if (accepted && kind == "engine" && mode == SearchContentMode.TEXT && engine?.engineType in
                setOf(EngineType.JUMP_TO_ACTIVITY, EngineType.EXTERN_JUMP_LINK) && text.isNotBlank()) {
                val selected = requireNotNull(engine)
                val target = requireNotNull(selected.targetPackage?.takeIf { it.isNotBlank() }) { "搜索引擎没有配置自动输入目标" }
                platform.input(JSONObject().put("package", target).put("activity", selected.targetActivity.orEmpty())
                    .put("text", text).put("enter", selected.autoInputEnter))
            }
            if (accepted && rule.isNotEmpty()) try { host.worker.call("linkHit", JSONObject().put("id", rule)) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { android.util.Log.w("HukoriScreenTools", "Link statistics", error) }
            accepted
        }
    }
    suspend fun preview(url: String): Drawable? {
        val value = host.worker.call("linkPreview", JSONObject().put("text", url).put("url", url).put("sourcePackage", host.data.sourcePackage))
        val pkg = value.optString("package").takeIf { it.isNotBlank() } ?: return null
        return withContext(host.worker.io) { host.context.packageManager.getApplicationIcon(pkg) }
    }
    suspend fun shareTargets(pin: JSONObject): HukoriPinShareTargets {
        val pkg = platform.focusedApplication()
        if (pkg.isBlank()) return HukoriPinShareTargets("", null, emptyList())
        val rows = host.worker.call("applications", JSONObject().put("package", pkg)
            .put("kind", if (pin.getString("type") == "IMAGE") "shareImage" else "shareText")).getJSONArray("items")
        return withContext(host.worker.io) {
            val pm = host.context.packageManager
            fun icon(component: ComponentName?): Drawable? = try {
                if (component != null) pm.getActivityIcon(component) else pm.getApplicationIcon(pkg)
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) { null }
            HukoriPinShareTargets(pkg, icon(null), List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val component = ComponentName(row.getString("package"), row.getString("activity"))
                HukoriPinShareTarget(component, row.getString("label"), icon(component))
            })
        }
    }
}
