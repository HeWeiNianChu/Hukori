package com.hewei.hukori.screentools.search

import com.hewei.hukori.screentools.R
import com.hewei.hukori.screentools.gesture.ui.RoundImageTextView
import com.hewei.hukori.screentools.inspire.ManagedBitmap
import com.hewei.hukori.screentools.search.config.IconType
import com.hewei.hukori.screentools.search.config.SearchEngine
import com.hewei.hukori.screentools.workerclient.HukoriToolGateway
import com.hewei.hukori.screentools.utils.icon.setAppIcon
import kotlinx.coroutines.*
import org.json.JSONObject

/** One bounded request stream per visible owner; no icon IO or URI decoding in a system window. */
internal class HukoriToolIcons(private val worker: HukoriToolGateway, private val scope: CoroutineScope) : AutoCloseable {
    private class Entry(val view: RoundImageTextView, val operation: String, val input: JSONObject) {
        var image: ManagedBitmap? = null
    }
    private val entries = LinkedHashMap<RoundImageTextView, Entry>()
    private val pending = LinkedHashMap<RoundImageTextView, Entry>()
    private var runner: Job? = null
    private var closed = false
    fun bind(view: RoundImageTextView, engine: SearchEngine, badge: Boolean) {
        release(view)
        if (closed) return
        view.setText(engine.textIcon?.takeIf { it.isNotBlank() } ?: engine.name.orEmpty().take(2))
        view.setBadge(if (badge && engine.supportsImageShare()) R.drawable.hukori_tools_baseline_image_24 else null)
        val request = when {
            engine.iconType == IconType.TEXT -> return
            engine.iconType == IconType.URI && !engine.icon.isNullOrBlank() -> "engineIcon" to JSONObject().put("uri", engine.icon)
            !engine.targetPackage.isNullOrBlank() -> "appIcon" to JSONObject().put("package", engine.targetPackage)
            else -> return
        }
        enqueue(view, request.first, request.second)
    }
    fun bindApplication(view: RoundImageTextView, packageName: String,
                        placeholder: Int = R.drawable.hukori_tools_ic_baseline_insert_link_24) {
        release(view)
        if (closed) return
        view.setBadge(null); view.setAppIcon(null, placeholder)
        if (packageName.isNotBlank()) enqueue(view, "appIcon", JSONObject().put("package", packageName))
    }
    private fun enqueue(view: RoundImageTextView, operation: String, input: JSONObject) {
        check(entries.size < 256) { "图标视图超过预算" }
        val entry = Entry(view, operation, input)
        entries[view] = entry; pending[view] = entry
        if (runner?.isActive == true) return
        runner = scope.launch {
            while (!closed && pending.isNotEmpty()) {
                val selected = pending.entries.first().value
                pending.remove(selected.view)
                var image: ManagedBitmap? = null
                try {
                    image = worker.image(selected.operation, selected.input)
                    ensureActive()
                    if (!closed && entries[selected.view] === selected) {
                        selected.view.setImage(image.requireBitmap())
                        selected.image = image; image = null
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Throwable) { android.util.Log.w("HukoriScreenTools", "Icon unavailable", error) }
                finally { image?.close() }
            }
        }
    }
    fun release(view: RoundImageTextView) {
        pending.remove(view)
        entries.remove(view)?.let { view.setImage(null); it.image?.close(); it.image = null }
    }
    override fun close() {
        closed = true; runner?.cancel(); pending.clear()
        entries.keys.toList().forEach(::release)
    }
}
