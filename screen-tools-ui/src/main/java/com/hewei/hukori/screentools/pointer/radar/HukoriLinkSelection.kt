package com.hewei.hukori.screentools.pointer.radar

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.hewei.hukori.screentools.HukoriScreenToolSession
import com.hewei.hukori.screentools.R
import com.hewei.hukori.screentools.databinding.HukoriToolsActivityLinkSelectionBinding
import com.hewei.hukori.screentools.databinding.HukoriToolsItemLinkSelectionBinding
import com.hewei.hukori.screentools.lifecycle.HukoriCleanup
import com.hewei.hukori.screentools.search.HukoriToolIcons
import com.hewei.hukori.screentools.ui.HukoriToolPalette
import com.hewei.hukori.screentools.ui.HukoriToolPopup
import com.hewei.hukori.screentools.utils.HukoriToolGlass
import com.hewei.hukori.screentools.utils.HukoriPanelBlur
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** GestureEVO LinkSelectionActivity, owned by the selected Hukori window/session. */
internal class HukoriLinkSelection(
    private val host: HukoriScreenToolSession,
    links: List<LinkRegion>,
    private val dismissed: () -> Unit,
) : AutoCloseable {
    private val links = links.distinctBy { it.url }.also { require(it.size in 1..256) }
    private val job = SupervisorJob(host.scope.coroutineContext[Job])
    private val scope = CoroutineScope(host.scope.coroutineContext + job)
    private val icons = HukoriToolIcons(host.worker, scope)
    private val binding = HukoriToolsActivityLinkSelectionBinding.inflate(LayoutInflater.from(host.context))
    private val glass = HukoriToolGlass()
    private val blur = HukoriPanelBlur(host.windows, binding.root) { if (active) applyAppearance() }
    private val selected = LinkedHashSet<String>()
    private data class Prediction(val label: String, val packageName: String)
    private val predictions = HashMap<String, Prediction>()
    private val adapter = Adapter()
    private var popup: HukoriToolPopup? = null
    private var active = true
    private var started = false
    private var disposed = false
    private var notified = false
    private val opened = LinkedHashMap<String, JSONObject>()
    private var opening: Job? = null
    private var copying: Job? = null

    fun start() {
        check(active && !started); started = true
        binding.linkList.layoutManager = LinearLayoutManager(host.context)
        binding.linkList.adapter = adapter
        binding.countBadge.text = host.context.getString(R.string.hukori_tools_link_radar_selection_count, links.size)
        binding.selectAllText.setOnClickListener {
            if (active && opening?.isActive != true) {
                if (selected.size == links.size) selected.clear() else selected.addAll(links.map { it.url })
                adapter.notifyDataSetChanged(); updateButtons()
            }
        }
        binding.confirmButton.setOnClickListener {
            open(if (selected.isEmpty()) links else links.filter { it.url in selected })
        }
        binding.scrim.setOnClickListener { close() }
        updateButtons()
        val owner = HukoriToolPopup(host.overlays, binding.root, -1, -1, true)
        popup = owner
        owner.setOnDismissRequestedListener { deactivate() }
        owner.setOnDismissListener { popup = null; dispose(); notifyDismissed() }
        try {
            owner.showCentered(0f, 0)
            applyAppearance()
            scope.launch {
                for ((index, link) in links.withIndex()) {
                    try {
                        // Preview stays local; resolving short links belongs to an explicit open.
                        val target = host.worker.call("linkPreview", payload(link))
                        ensureActive()
                        if (!active) return@launch
                        predictions[link.url] = Prediction(target.optString("label").ifBlank {
                            host.context.getString(R.string.hukori_tools_link_radar_choose_app)
                        }, target.optString("package"))
                        adapter.notifyItemChanged(index)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Throwable) { android.util.Log.w("HukoriScreenTools", "Link preview unavailable", error) }
                }
            }
        } catch (error: Throwable) {
            try { close() } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            throw error
        }
    }

    private fun payload(link: LinkRegion) = JSONObject().put("text", link.sourceText)
        .put("url", link.url).put("sourcePackage", link.sourcePackage)

    private fun applyAppearance() {
        val wantsBackground = host.preferences.optBoolean("key_screen_content_background_blur", false)
        val wantsCard = host.preferences.optBoolean("key_screen_content_card_background_blur", false)
        if (wantsBackground || wantsCard) blur.prepare()
        val background = wantsBackground && blur.available
        val card = wantsCard && blur.available
        glass.applyCardStyle(binding.sheetCard, HukoriToolPalette(host.context).surfaceContainerColor, card,
            backgroundBlurEnabled = background, blurRegion = glass.usesCardRegionBlur(background, card))
        binding.sheetCard.strokeWidth = 0
        binding.scrim.setBackgroundColor(if (background) 0x66000000 else 0x99000000.toInt())
        blur.progress(if (wantsBackground) 1f else 0f)
    }

    private fun updateButtons() {
        binding.selectAllText.setText(if (selected.size == links.size)
            R.string.hukori_tools_link_radar_selection_deselect_all else R.string.hukori_tools_link_radar_selection_select_all)
        binding.confirmButton.text = if (selected.isEmpty()) host.context.getString(R.string.hukori_tools_link_radar_selection_open_all)
            else host.context.getString(R.string.hukori_tools_link_radar_selection_open_selected, selected.size)
    }

    private fun copy(link: LinkRegion) {
        if (!active || copying?.isActive == true || opening?.isActive == true) return
        copying = scope.launch {
            try {
                host.worker.call("copyText", JSONObject().put("text", link.url))
                ensureActive()
                if (active) host.notice(host.context.getString(R.string.hukori_tools_link_radar_selection_copied))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { if (active) host.error(error.message ?: "链接复制失败") }
        }
    }

    private fun open(items: List<LinkRegion>) {
        if (!active || opening?.isActive == true) return
        binding.confirmButton.isEnabled = false
        opening = scope.launch {
            try {
                val pending = items.filter { it.url !in opened }
                for ((index, link) in pending.withIndex()) {
                    ensureActive()
                    val route = host.worker.call("routeLink", payload(link))
                    val accepted = host.windows.external { host.worker.launch(host.context, route.put("kind", "routedLink")) }
                    check(accepted) { "目标应用没有接受链接打开请求" }
                    opened[link.url] = JSONObject().put("url", route.getString("url")).put("sourcePackage", link.sourcePackage)
                    ensureActive()
                    route.optString("ruleId").takeIf { it.isNotBlank() }?.let { id ->
                        try { host.worker.call("linkHit", JSONObject().put("id", id)) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Throwable) { android.util.Log.w("HukoriScreenTools", "Link hit record failed", error) }
                    }
                    // Original business pacing between launches; no state re-read or polling.
                    if (index != pending.lastIndex) delay(100)
                }
                val result = JSONObject().put("operation", "link").put("links", JSONArray(opened.values.toList())).put("launchAccepted", true)
                if (opened.size == 1) result.put("url", opened.values.single().getString("url"))
                close()
                host.finished(result)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { if (active) host.error(
                if (opened.isEmpty()) error.message ?: "链接打开失败"
                else "已打开 ${opened.size} 个链接；${error.message ?: "其余链接未完成"}。再次打开不会重复已接受的请求。") }
            finally { if (active) binding.confirmButton.isEnabled = true }
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
            HukoriToolsItemLinkSelectionBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        override fun getItemCount() = links.size
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val link = links[position]; val row = holder.binding; val prediction = predictions[link.url]
            row.urlText.text = link.url
            row.targetLabel.text = prediction?.label ?: host.context.getString(R.string.hukori_tools_link_radar_open_link)
            icons.bindApplication(row.targetIcon, prediction?.packageName.orEmpty())
            row.radio.isChecked = link.url in selected
            row.itemCard.strokeWidth = if (row.radio.isChecked) (1.5f * host.context.resources.displayMetrics.density).toInt() else 0
            row.itemCard.setCardBackgroundColor(MaterialColors.getColor(row.itemCard,
                if (row.radio.isChecked) com.google.android.material.R.attr.colorSecondaryContainer
                else com.google.android.material.R.attr.colorSurfaceVariant))
            row.itemCard.setOnClickListener { open(listOf(link)) }
            row.itemCard.setOnLongClickListener { copy(link); true }
            row.radio.setOnClickListener {
                if (active && opening?.isActive != true) {
                    if (!selected.add(link.url)) selected.remove(link.url)
                    notifyItemChanged(position); updateButtons()
                } else row.radio.isChecked = link.url in selected
            }
        }
        override fun onViewRecycled(holder: Holder) { icons.release(holder.binding.targetIcon); super.onViewRecycled(holder) }
        inner class Holder(val binding: HukoriToolsItemLinkSelectionBinding) : RecyclerView.ViewHolder(binding.root)
    }
    private fun deactivate() { active = false; job.cancel() }
    private fun dispose() {
        if (disposed) return
        val cleanup = HukoriCleanup()
        cleanup.attempt { binding.linkList.adapter = null }
        cleanup.attempt { icons.close() }
        cleanup.attempt { glass.close() }
        cleanup.attempt { blur.close() }
        cleanup.finish()
        predictions.clear(); selected.clear(); opened.clear(); disposed = true
    }
    private fun notifyDismissed() { if (!notified) { notified = true; dismissed() } }
    override fun close() {
        deactivate()
        val cleanup = HukoriCleanup()
        cleanup.attempt { popup?.close(); popup = null }
        cleanup.attempt { dispose() }
        cleanup.finish(); notifyDismissed()
    }
}
