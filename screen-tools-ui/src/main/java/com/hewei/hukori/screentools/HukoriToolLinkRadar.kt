package com.hewei.hukori.screentools

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.doOnLayout
import com.hewei.hukori.model.ScreenRect
import com.hewei.hukori.model.ScreenSnapshot
import com.hewei.hukori.screentools.inspire.HukoriNodeSelection
import com.hewei.hukori.screentools.link.*
import com.hewei.hukori.screentools.pointer.radar.*
import com.hewei.hukori.screentools.workerclient.HukoriToolPlatformClient
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.json.JSONObject

/** GestureEVO's one-scan selector radar. Selection/source events retire it permanently. */
internal class HukoriToolLinkRadar(private val host: HukoriScreenToolSession, private val platform: HukoriToolPlatformClient) : AutoCloseable {
    private var owner: CoroutineScope? = null
    private var view: LinkRadarView? = null
    private var links = emptyList<LinkRegion>()
    private var hitAreas = emptyList<RadarHitArea>()
    private var pressed = emptyList<LinkRegion>()
    private var choice: HukoriLinkSelection? = null
    fun start(parent: FrameLayout) {
        stop()
        if (!host.preferences.optBoolean("key_screen_content_link_radar") || host.sourcePackage.isBlank()) return
        val scope = CoroutineScope(host.scope.coroutineContext + SupervisorJob(host.scope.coroutineContext[Job]))
        owner = scope
        val layer = LinkRadarView(host.context).also { view = it; it.visibility = View.GONE }
        parent.addView(layer, FrameLayout.LayoutParams(-1, -1))
        scope.launch {
            try {
                platform.watch(host.sourcePackage) { stop() }
                val snapshot = host.nodes()
                if (!snapshot.complete) { stop(); return@launch }
                val patterns = HukoriLinkConfig.read(host.preferences).extracts
                val found = withContext(host.worker.io) { scan(snapshot, patterns, host.sourcePackage) }
                if (owner !== scope) return@launch
                links = found
                hitAreas = found.mapIndexed { index, link -> RadarHitArea(index, link.groupId, link.isPrecise, listOf(link.frameBounds().toRadarBox())) }
                layer.visibility = if (found.isEmpty()) View.GONE else View.VISIBLE
                layer.setLinks(found)
                val groups = found.groupBy { it.groupId }.mapValues { (_, values) -> values.distinctBy { it.url } }
                layer.showActionPrompts(groups, "打开", "选择链接")
                layer.doOnLayout {
                    if (owner !== scope) return@doOnLayout
                    val visible = layer.visibleActionKeys.toList()
                    scope.launch {
                        for (key in visible) {
                            val link = groups[key]?.singleOrNull() ?: continue
                            try {
                                val target = host.worker.call("linkPreview", JSONObject().put("text", link.sourceText)
                                    .put("url", link.url).put("sourcePackage", link.sourcePackage))
                                val pkg = target.optString("package")
                                val icon = if (pkg.isBlank()) null else withContext(host.worker.io) { host.context.packageManager.getApplicationIcon(pkg) }
                                if (owner !== scope) return@launch
                                layer.updateActionPrompt(key, target.optString("label").takeIf { it.isNotBlank() }?.let { "在 $it 中打开" } ?: "选择应用", icon)
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (error: Throwable) { android.util.Log.w("HukoriScreenTools", "Link preview", error) }
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { if (owner === scope) { host.error(error.message ?: "链接识别失败"); stop() } }
        }
    }
    fun stop() {
        owner?.cancel(); owner = null
        platform.unwatch()
        pressed = emptyList(); hitAreas = emptyList(); links = emptyList()
        view?.let { it.clear(); (it.parent as? ViewGroup)?.removeView(it) }; view = null
    }
    private fun hits(x: Float, y: Float) = view?.actionLinksAt(x, y).orEmpty().ifEmpty {
        findRadarTargets(hitAreas, x, y, 0f).map { links[it] }.distinctBy { it.url }
    }
    fun press(x: Float, y: Float): Boolean {
        if (owner == null) return false
        pressed = hits(x,y); view?.highlightLinks(pressed)
        return pressed.isNotEmpty()
    }
    fun cancelPress() { pressed = emptyList(); view?.highlightLinks(emptyList()) }
    fun release(x: Float, y: Float): Boolean {
        if (owner == null) return false
        val selected = pressed.takeIf { it.isNotEmpty() && it == hits(x,y) } ?: run { cancelPress(); return false }
        stop()
        if (selected.size == 1) open(selected.single()) else {
            choice?.close()
            lateinit var panel: HukoriLinkSelection
            panel = HukoriLinkSelection(host, selected) {
                if (choice === panel) choice = null
            }
            choice = panel
            panel.start()
        }
        return true
    }
    private fun open(link: LinkRegion) = host.scope.launch {
        try {
            val route = host.worker.call("routeLink", JSONObject().put("text", link.sourceText).put("url", link.url).put("sourcePackage", link.sourcePackage))
            val accepted = host.windows.external { host.worker.launch(host.context, route.put("kind", "routedLink")) }
            if (accepted) {
                route.optString("ruleId").takeIf { it.isNotBlank() }?.let { host.worker.call("linkHit", JSONObject().put("id", it)) }
                host.finished(JSONObject().put("operation", "link").put("url", route.getString("url")).put("launchAccepted", true))
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Throwable) { host.error(error.message ?: "链接打开失败") }
    }
    override fun close() { stop(); choice?.close(); choice = null }

    companion object {
        /** Only detached values enter this background projection; no native nodes survive. */
        internal fun scan(snapshot: ScreenSnapshot, patterns: List<LinkExtractPattern>, pkg: String): List<LinkRegion> {
            val source = snapshot.windows.filter { it.type == 1 && it.packageName == pkg }
                .maxWithOrNull(compareBy({ it.focused }, { it.active }, { it.layer })) ?: return emptyList()
            val result = ArrayList<LinkRegion>()
            HukoriNodeSelection(snapshot).linkNodes().forEach { (node, text) ->
                if (node.windowId != source.id || node.windowGeneration != source.generation || node.packageName != pkg) return@forEach
                val bounds = node.boundsInScreen ?: return@forEach
                val spans = (node.extras["hukoriToolLinks"] as? JsonArray).orEmpty().mapNotNull { item ->
                    val value = item as? JsonObject ?: return@mapNotNull null
                    val url = value["url"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    val start = value["start"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                    val end = value["end"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                    if (node.text.isNullOrEmpty() || start < 0 || end !in (start + 1)..text.length) null else LinkTextMatch(url, start, end)
                }
                val matches = selectLinkTextMatches(spans, LinkExtractor.findAll(text, patterns))
                for (match in matches) {
                    require(result.size < 256) { "屏幕链接超过预算，请缩小页面内容" }
                    val locations = node.characterBounds.takeUnless { node.text.isNullOrEmpty() }
                    val rects = locations?.let { characters(it, match.start, match.end, node.visibleRegions.ifEmpty { listOf(bounds) }) }
                    // Supported-but-invisible glyphs never become a coarse clickable node box.
                    if (rects?.isEmpty() == true) continue
                    result.add(LinkRegion(match.url, rects ?: listOf(bounds.rect()), locations != null, node.order,
                        match.start, node.packageName, text))
                }
            }
            return result.distinctBy { Triple(it.url, it.rects, it.sourcePackage) }
                .sortedWith(compareBy({ it.rects.first().top }, { it.rects.first().left }, { it.textOffset }))
        }
        private fun ScreenRect.rect() = Rect(left, top, right, bottom)
        private fun characters(values: List<ScreenRect?>, start: Int, end: Int, clips: List<ScreenRect>): List<Rect> {
            val lines = ArrayList<Rect>()
            for (index in start until minOf(end, values.size)) {
                val glyph = values[index] ?: continue
                for (clip in clips) {
                    val visible = glyph.rect()
                    if (visible.isEmpty || !visible.intersect(clip.rect())) continue
                    val last = lines.lastOrNull()
                    if (last != null && minOf(last.bottom, visible.bottom) > maxOf(last.top, visible.top)) last.union(visible)
                    else lines.add(visible)
                }
            }
            return lines
        }
    }
}
