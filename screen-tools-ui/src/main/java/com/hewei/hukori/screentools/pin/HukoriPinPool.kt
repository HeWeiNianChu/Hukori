package com.hewei.hukori.screentools.pin

import android.animation.Animator
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.animation.addListener
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.datepicker.HukoriDatePickerContent
import com.google.android.material.timepicker.HukoriTimePickerContent
import com.hewei.hukori.screentools.R
import com.hewei.hukori.screentools.databinding.HukoriToolsPinPoolFloatingViewBinding
import com.hewei.hukori.screentools.databinding.HukoriToolsPinPoolItemBinding
import com.hewei.hukori.screentools.inspire.ManagedBitmap
import com.hewei.hukori.screentools.lifecycle.HukoriCleanup
import com.hewei.hukori.screentools.ui.ActionTextMenuItem
import com.hewei.hukori.screentools.ui.HukoriActionTextMenuPopup
import com.hewei.hukori.screentools.ui.HukoriToolDialog
import com.hewei.hukori.screentools.ui.HukoriToolPalette
import com.hewei.hukori.screentools.ui.HukoriToolPopup
import com.hewei.hukori.screentools.utils.HukoriToolGlass
import com.hewei.hukori.screentools.utils.HukoriPanelBlur
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.text.DateFormat
import java.util.Calendar
import java.util.TimeZone

/** GestureEVO PinPoolFloating's layout, modes and complete item menu, hosted by a Hukori session. */
class HukoriPinPool(
    private val host: HukoriPinHost,
    private val triggerSide: String? = null,
    private var pendingScrollItemId: String? = null,
) : AutoCloseable {
    private val context = host.context
    private val job = SupervisorJob(host.scope.coroutineContext[Job])
    private val scope = CoroutineScope(host.scope.coroutineContext + job)
    private val binding = HukoriToolsPinPoolFloatingViewBinding.inflate(LayoutInflater.from(context))
    val view: View get() = binding.root
    private val palette = HukoriToolPalette(context)
    private val glass = HukoriToolGlass()
    private val blur = HukoriPanelBlur(host.windows, view) { if (!closed && !closing) applyDisplayMode() }
    private var blurProgress = 0f
    private val Number.dp: Float get() = toFloat() * context.resources.displayMetrics.density
    private val holders = LinkedHashSet<Holder>()
    private val previewSlots = Semaphore(2)
    private val cache = object : LruCache<String, ManagedBitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ManagedBitmap) = value.requireBitmap().allocationByteCount
        override fun entryRemoved(evicted: Boolean, key: String, old: ManagedBitmap, replacement: ManagedBitmap?) = old.close()
    }
    private var closed = false
    private var closing = false
    private var cleaned = false
    private var notified = false
    private var category = "general"
    private var items: List<JSONObject> = emptyList()
    private var revision = 0L
    private var load: Job? = null
    private var action: Job? = null
    private var candidateJob: Job? = null
    private var reminderEpoch = 0L
    private var changed: AutoCloseable? = null
    private var preferenceChanged: AutoCloseable? = null
    private var animator: AnimatorSet? = null
    private var menu: HukoriActionTextMenuPopup? = null
    private var confirm: HukoriToolDialog? = null
    private var picker: HukoriToolPopup? = null
    private var pickerContent: AutoCloseable? = null
    private var candidate: HukoriToolPopup? = null
    private var dragTargets: HukoriPinDragTargets? = null
    private var dragJob: Job? = null
    private var prepared: Deferred<ClipData>? = null
    private var preparedId: String? = null
    private var dragging = false
    private var dragCancelled = false
    private var repinAfterDrag: JSONObject? = null
    private var dragEpoch = 0L
    private val dragDeadline = Runnable { if (dragging) host.cancelDrag() }
    private val adapter = object : RecyclerView.Adapter<Holder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
            HukoriToolsPinPoolItemBinding.inflate(LayoutInflater.from(context), parent, false)).also { holders.add(it) }
        override fun onBindViewHolder(holder: Holder, position: Int) { holder.bind(items[position]) }
        override fun getItemCount() = items.size
        override fun onViewRecycled(holder: Holder) { holder.clear() }
    }
    private val firstFrame = binding.root.doOnPreDraw { if (!closed && !closing) animate(false) }
    private val backgroundBlur get() = host.glassBlurEnabled
    private val cardBlur get() = host.glassBlurEnabled
    private var candidateBannerHost: FrameLayout? = null
    val isRetired: Boolean get() = closed && cleaned && job.isCompleted && !dragging
    fun whenJobsFinished(block: () -> Unit) { job.invokeOnCompletion { block() } }

    init {
        binding.cardContainer.alpha = 0f
        binding.cardContainer.scaleX = 0.96f; binding.cardContainer.scaleY = 0.96f
        binding.pinRecycler.layoutManager = LinearLayoutManager(context)
        binding.pinRecycler.adapter = adapter
        binding.root.setOnClickListener { requestClose() }
        binding.cardContainer.setOnClickListener { }
        binding.closeButton.setOnClickListener { requestClose() }
        binding.clearButton.setOnClickListener { if (!closing && !closed) confirmClear() }
        binding.categorySwitcher.setOnClickListener {
            if (!closing && !closed) {
                category = if (category == "general") "screen_content" else "general"
                title(); reload()
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }
        title()
    }
    /** Start after the caller has retained the component, including partial subscription failure. */
    fun start() {
        check(!closed && changed == null && preferenceChanged == null)
        applyDisplayMode()
        changed = host.observeTools("pins") { if (!closed && !closing) reload() }
        preferenceChanged = host.observeTools("preferences") {
            if (!closed && !closing) { applyDisplayMode(); adapter.notifyDataSetChanged() }
        }
        reload()
    }
    private fun title() {
        binding.title.setText(if (category == "screen_content") R.string.hukori_tools_pin_pool_category_screen_content else R.string.hukori_tools_pin_pool_title)
    }
    private fun applyDisplayMode() {
        if (backgroundBlur || cardBlur) blur.prepare()
        val background = backgroundBlur && blur.available
        val cardGlass = cardBlur && blur.available
        val requested = host.preferences.optString("key_pin_pool_display_mode", "right_sidebar")
        val mode = if (requested == "follow_trigger") if (triggerSide == "left") "left_sidebar" else "right_sidebar" else requested
        val params = binding.cardContainer.layoutParams as FrameLayout.LayoutParams
        if (mode == "fullscreen") {
            binding.root.setBackgroundColor(glass.glassScrimColor(palette.surfaceContainerHighColor, background))
            params.width = -1; params.height = -1; params.gravity = Gravity.CENTER; params.setMargins(0,0,0,0)
            binding.cardContainer.radius = 0f; binding.cardContainer.strokeWidth = 0
            glass.setCardShadowEnabled(binding.cardContainer, false)
        } else {
            val margin = 16.dp.toInt()
            binding.root.setBackgroundColor(Color.TRANSPARENT)
            val isPortrait = context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            params.width = if (isPortrait) {
                (host.windows.width * 0.68f).toInt().coerceIn(240.dp.toInt(), 360.dp.toInt())
                    .coerceAtMost((host.windows.width - margin * 2).coerceAtLeast(200.dp.toInt()))
            } else {
                (host.windows.width * 0.45f).toInt().coerceIn(280.dp.toInt(), 420.dp.toInt())
            }
            params.height = -1
            val horizontal = if (mode == "left_sidebar") Gravity.START else Gravity.END
            params.gravity = horizontal or Gravity.CENTER_VERTICAL
            params.setMargins(margin,margin,margin,margin)
            binding.cardContainer.radius = 20.dp
            if (isPortrait) {
                params.height = (host.windows.height * 0.7f).toInt(); params.gravity = horizontal or Gravity.BOTTOM
            }
        }
        binding.cardContainer.layoutParams = params
        glass.applyCardStyle(binding.cardContainer, palette.surfaceContainerHighColor, cardGlass,
            blurRegion = glass.usesCardRegionBlur(background,cardGlass), backgroundBlurEnabled = background)
        if (mode != "fullscreen") glass.applyFixedGlassChrome(binding.cardContainer)
        blur.progress(if (backgroundBlur) blurProgress else 0f)
    }
    private fun animate(exit: Boolean) {
        animator?.let { it.removeAllListeners(); it.cancel() }
        val card = binding.cardContainer
        val values = mutableListOf<Animator>(ObjectAnimator.ofFloat(card, View.ALPHA, card.alpha, if (exit) 0f else 1f),
            ObjectAnimator.ofFloat(card, View.SCALE_X, card.scaleX, if (exit) 0.96f else 1f),
            ObjectAnimator.ofFloat(card, View.SCALE_Y, card.scaleY, if (exit) 0.96f else 1f))
        values.add(ValueAnimator.ofFloat(blurProgress, if (exit) 0f else 1f).apply {
            addUpdateListener { if (!closed) { blurProgress = it.animatedValue as Float; blur.progress(if (backgroundBlur) blurProgress else 0f) } }
        })
        animator = AnimatorSet().apply {
            playTogether(values); duration = if (exit) 200L else 260L
            addListener(onEnd = { animator = null; if (exit) close() })
            start()
        }
    }
    private fun requestClose() {
        if (closed || closing) return
        closing = true
        holders.forEach { it.gesture?.close() }
        menu?.close(); closePickers()
        if (dragging) { close(); return }
        animate(true)
    }
    private fun reload() {
        load?.cancel()
        val stamp = ++revision
        load = scope.launch {
            try {
                val result = ArrayList<JSONObject>()
                var offset = 0
                do {
                    val page = host.worker.call("pins", JSONObject().put("offset",offset).put("limit",100)
                        .put("category",category).put("preview",true))
                    ensureActive()
                    if (closed || closing || stamp != revision) return@launch
                    val values = page.getJSONArray("items")
                    for (i in 0 until values.length()) result.add(values.getJSONObject(i))
                    check(result.size <= 1000) { "Pin 池条目超过预算" }
                    val next = if (page.isNull("nextOffset")) null else page.getInt("nextOffset")
                    if (next == null) break
                    check(next > offset && next <= 1000)
                    offset = next
                } while (true) // Finite pages from one user request/change event, not status polling.
                if (!closed && !closing && stamp == revision) update(result)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { if (!closed && !closing) host.error(error.message ?: "读取 Pin 池失败") }
        }
    }
    private fun update(next: List<JSONObject>) {
        items = next
        val retained = next.mapNotNull { it.optString("imageId").takeIf { id -> id.isNotBlank() && id != "null" } }.toSet()
        cache.snapshot().keys.filterNot { key -> key.substringBefore('@') in retained }.forEach(cache::remove)
        adapter.notifyDataSetChanged()
        binding.emptyView.setText(if (category == "screen_content") R.string.hukori_tools_pin_pool_screen_content_empty else R.string.hukori_tools_pin_pool_empty)
        binding.emptyView.visibility = if (next.isEmpty()) View.VISIBLE else View.GONE
        binding.clearButton.isEnabled = next.any { it.getLong("pinnedAt") <= 0 }
        pendingScrollItemId?.let { id ->
            val index = next.indexOfFirst { it.getString("id") == id }
            if (index >= 0) { pendingScrollItemId = null; binding.pinRecycler.smoothScrollToPosition(index) }
        }
    }
    private fun operate(block: suspend () -> Unit) {
        if (closed || closing || action?.isActive == true) return
        action = scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { if (!closed && !closing) host.error(error.message ?: "Pin 操作失败") }
        }
    }
    private suspend fun complete(item: JSONObject) = host.worker.call("pin", JSONObject().put("id",item.getString("id")))
    private fun withPin(item: JSONObject, block: suspend (JSONObject) -> Unit) = operate {
        val current = complete(item)
        if (!closed && !closing) block(current)
    }
    private fun showMenu(anchor: View, actions: List<ActionTextMenuItem>, wide: Boolean = false) {
        if (closed || closing || dragging) return
        menu?.close()
        menu = HukoriActionTextMenuPopup(context, host.overlays,
            minWidth = (if (wide) 180 else 70).dp.toInt(), cardBlurEnabled = cardBlur, backgroundBlurEnabled = backgroundBlur)
        menu!!.show(anchor, actions)
    }
    private fun pinMenu(anchor: View, item: JSONObject) {
        val pinTitle = if (item.getLong("pinnedAt") > 0) R.string.hukori_tools_pin_pool_action_unpin else R.string.hukori_tools_pin_pool_action_pin
        showMenu(anchor, listOf(
            ActionTextMenuItem(context.getString(pinTitle)) { operate { host.worker.call("pinTop", JSONObject().put("id",item.getString("id"))) } },
            ActionTextMenuItem(context.getString(R.string.hukori_tools_pin_pool_action_repin)) { withPin(item) { host.pin(it,true) } },
            ActionTextMenuItem(context.getString(R.string.hukori_tools_pin_pool_action_tokenize)) { withPin(item, ::tokenize) },
            ActionTextMenuItem(context.getString(R.string.hukori_tools_pin_pool_action_copy)) { withPin(item, ::copy) },
            ActionTextMenuItem(context.getString(R.string.hukori_tools_pin_pool_action_share)) { withPin(item) { host.sharePin(it) } },
            ActionTextMenuItem(context.getString(R.string.hukori_tools_pin_pool_action_reminder)) { withPin(item, ::remind) },
            ActionTextMenuItem(context.getString(R.string.hukori_tools_pin_pool_action_delete), destructive = true) {
                operate { host.worker.call("deletePin", JSONObject().put("id",item.getString("id"))) }
            }))
    }
    private suspend fun tokenize(item: JSONObject) {
        if (item.getString("type") == "TEXT") host.tokenize(item.getString("text"),null)
        else host.worker.image("loadImage", JSONObject().put("imageId",item.getString("imageId"))).use { if (!closed) host.tokenize(null,it) }
    }
    private suspend fun copy(item: JSONObject) {
        if (item.getString("type") == "TEXT") host.worker.call("copyText", JSONObject().put("text",item.getString("text")))
        else host.worker.call("copyImage", JSONObject().put("imageId",item.getString("imageId")))
    }
    private fun shareMenu(anchor: View, item: JSONObject) = withPin(item) { pin ->
        val targets = host.shareTargets(pin)
        if (closed || closing || !anchor.isAttachedToWindow) return@withPin
        val pasteIcon = targets.icon ?: ContextCompat.getDrawable(context,R.drawable.hukori_tools_content_paste_go_20px)
        val fallback = ContextCompat.getDrawable(context,R.drawable.hukori_tools_ic_baseline_share_24)
        showMenu(anchor, buildList {
            add(ActionTextMenuItem(context.getString(R.string.hukori_tools_pin_pool_share_paste), icon = pasteIcon) {
                withPin(item) { host.pastePin(it,targets.packageName) }
            })
            targets.targets.forEach { target -> add(ActionTextMenuItem(target.label, icon = target.icon ?: fallback) {
                withPin(item) { host.sharePin(it,target.component) }
            }) }
        }, true)
    }
    private fun confirmClear() {
        confirm?.close()
        val selected = category
        val name = context.getString(if (selected == "screen_content") R.string.hukori_tools_pin_pool_category_screen_content else R.string.hukori_tools_pin_pool_title)
        confirm = HukoriToolDialog.confirm(context,host.overlays,
            context.getString(R.string.hukori_tools_pin_pool_clear_title,name),context.getString(R.string.hukori_tools_pin_pool_clear_message,name),
            context.getString(R.string.hukori_tools_pin_pool_clear_action),context.getString(R.string.hukori_tools_pin_pool_cancel)) {
            operate { host.worker.call("clearPins",JSONObject().put("category",selected)) }
        }
    }
    private suspend fun remind(item: JSONObject) {
        if (!host.canNotify()) { if (!closed) host.settings("notifications"); return }
        if (closed || closing) return
        reminderEpoch++
        val stamp = reminderEpoch
        showDate(item,null)
        candidateJob?.cancel()
        if (!host.preferences.optBoolean("key_pin_pool_local_rule_extraction",false)) return
        candidateJob = scope.launch {
            try {
                val text = if (item.getString("type") == "TEXT") item.getString("text") else
                    host.worker.call("ocr",JSONObject().put("imageId",item.getString("imageId"))).optString("text")
                val result = withContext(host.worker.io) { PinPoolReminderTimeParser.findBest(text) } ?: return@launch
                if (!closed && !closing && reminderEpoch == stamp && picker != null) showCandidate(item,result)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { if (!closed && reminderEpoch == stamp) host.error(error.message ?: "提取提醒时间失败") }
        }
    }
    private fun showDate(item: JSONObject, initial: Long?) {
        closePicker()
        val selected = Calendar.getInstance().apply { timeInMillis = initial ?: System.currentTimeMillis() }
        val date = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear(); set(selected.get(Calendar.YEAR),selected.get(Calendar.MONTH),selected.get(Calendar.DAY_OF_MONTH))
        }.timeInMillis
        val content = HukoriDatePickerContent(context,context.getString(R.string.hukori_tools_pin_pool_reminder_pick_date),date,
            object : HukoriDatePickerContent.Listener {
                override fun selected(utcDate: Long) { if (!closed && !closing) showTime(item,utcDate,initial) }
                override fun cancelled() { closePickers() }
            })
        pickerContent = content
        val bannerSlot = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        candidateBannerHost = bannerSlot
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(bannerSlot)
            addView(content.view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val panel = HukoriToolPopup(host.overlays, container, if (content.isFullscreen) -1 else -2,
            if (content.isFullscreen) -1 else -2, true)
        picker = panel
        panel.setOnDismissRequestedListener { content.close() }
        panel.setOnDismissListener { if (picker === panel) { picker = null; pickerContent = null; candidateBannerHost = null; reminderEpoch++; candidateJob?.cancel(); candidate?.dismiss(); candidate = null } }
        panel.showCentered(marginDp = if (content.isFullscreen) 0 else 16)
    }
    private fun showTime(item: JSONObject, selectedDate: Long, initial: Long?) {
        closePicker()
        val at = Calendar.getInstance().apply { timeInMillis = initial ?: System.currentTimeMillis() }
        val content = HukoriTimePickerContent(context,context.getString(R.string.hukori_tools_pin_pool_reminder_pick_time),
            at.get(Calendar.HOUR_OF_DAY),at.get(Calendar.MINUTE),object : HukoriTimePickerContent.Listener {
                override fun selected(hour: Int, minute: Int) {
                    if (closed || closing) return
                    val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = selectedDate }
                    val target = Calendar.getInstance().apply {
                        clear(); set(utc.get(Calendar.YEAR),utc.get(Calendar.MONTH),utc.get(Calendar.DAY_OF_MONTH),hour,minute)
                    }.timeInMillis
                    if (target <= System.currentTimeMillis()) { host.error(context.getString(R.string.hukori_tools_pin_pool_reminder_time_invalid)); return }
                    closePickers()
                    operate {
                        host.worker.call("pinReminder",JSONObject().put("id",item.getString("id")).put("time",target))
                        if (!closed) host.notice(context.getString(R.string.hukori_tools_pin_pool_reminder_scheduled,formatTime(target)))
                    }
                }
                override fun cancelled() { closePickers() }
            })
        pickerContent = content
        val panel = HukoriToolPopup(host.overlays,content.view,-2,-2,true)
        picker = panel
        panel.setOnDismissRequestedListener { content.close() }
        panel.setOnDismissListener { if (picker === panel) { picker = null; pickerContent = null; reminderEpoch++; candidateJob?.cancel(); candidate?.dismiss(); candidate = null } }
        panel.showCentered()
    }
    private fun showCandidate(item: JSONObject, result: PinPoolReminderTimeCandidate) {
        val hostSlot = candidateBannerHost
        if (hostSlot != null) {
            hostSlot.removeAllViews()
            val card = LayoutInflater.from(context).inflate(R.layout.hukori_tools_pin_pool_reminder_candidate_card, hostSlot, false)
            card.findViewById<TextView>(R.id.reminderCandidateTitle).setText(R.string.hukori_tools_pin_pool_reminder_candidate_title)
            card.findViewById<TextView>(R.id.reminderCandidateTime).text = context.getString(
                R.string.hukori_tools_pin_pool_reminder_candidate_time, formatTime(result.triggerAt), result.matchedText,
            )
            card.setOnClickListener {
                if (!closed && !closing) {
                    hostSlot.removeAllViews()
                    showDate(item, result.triggerAt)
                }
            }
            hostSlot.addView(card)
            return
        }
        candidate?.dismiss()
        val card = LayoutInflater.from(context).inflate(R.layout.hukori_tools_pin_pool_reminder_candidate_card,binding.root,false)
        card.findViewById<TextView>(R.id.reminderCandidateTitle).setText(R.string.hukori_tools_pin_pool_reminder_candidate_title)
        card.findViewById<TextView>(R.id.reminderCandidateTime).text = context.getString(
            R.string.hukori_tools_pin_pool_reminder_candidate_time,formatTime(result.triggerAt),result.matchedText)
        val panel = HukoriToolPopup(host.overlays,card,(host.windows.width * .86f).toInt(),-2,true)
        candidate = panel
        card.setOnClickListener {
            if (!closed && !closing) { panel.dismiss(); showDate(item,result.triggerAt) }
        }
        panel.setOnDismissRequestedListener { card.setOnClickListener(null) }
        panel.setOnDismissListener { if (candidate === panel) candidate = null }
        panel.showCentered(dimAmount = .12f)
    }
    private fun closePicker() {
        // Clear the field first only after cleanup succeeds; an outside dismissal is
        // different from the date -> time transfer and invalidates candidate results.
        val panel = picker
        pickerContent?.close()
        if (panel != null) {
            panel.setOnDismissListener { }
            panel.dismiss()
            if (picker === panel) { picker = null; pickerContent = null }
        }
    }
    private fun closePickers() {
        reminderEpoch++; candidateJob?.cancel()
        val cleanup = HukoriCleanup()
        cleanup.attempt { closePicker() }
        cleanup.attempt { candidate?.dismiss(); candidate = null }
        cleanup.finish()
    }
    private fun formatTime(time: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM,DateFormat.SHORT).format(time)

    private fun prepareDrag(item: JSONObject) {
        if (closed || closing || dragging) return
        prepared?.cancel(); preparedId = item.getString("id")
        prepared = scope.async {
            val pin = complete(item)
            if (pin.getString("type") == "TEXT") host.dragClip(pin.getString("text"),null)
            else host.worker.image("loadImage",JSONObject().put("imageId",pin.getString("imageId"))).use { host.dragClip(null,it) }
        }
    }
    private fun startDrag(source: View, item: JSONObject): Boolean {
        if (closed || closing || dragging || dragJob?.isActive == true) return false
        val stamp = ++dragEpoch
        if (preparedId != item.getString("id") || prepared == null) prepareDrag(item)
        val pending = prepared ?: return false
        dragJob = scope.launch {
            try {
                val clip = pending.await()
                if (closed || closing || stamp != dragEpoch || !source.isAttachedToWindow) return@launch
                dragCancelled = false
                val target = HukoriPinDragTargets(host,host.preferences.optString("key_external_drop_position","bottom"),
                    onCancel = { dragCancelled = true },onRepin = { repinAfterDrag = item },onEnded = {})
                dragTargets = target
                target.show()
                // Starting transfers window/shadow ownership to the host. Do not lose
                // an accepted token merely because this coroutine was cancelled.
                withContext(NonCancellable) {
                    dragging = true
                    val accepted = host.startDrag(source,clip) { ended -> dragEnded(ended) }
                    if (!accepted) { dragging = false; target.close(); dragTargets = null; host.error(context.getString(R.string.hukori_tools_pin_drag_send_failed)) }
                    else if (closed || closing) host.cancelDrag()
                    else if (dragging) { host.panelDragging(true); binding.root.postDelayed(dragDeadline,60_000) }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { if (!closed) host.error(error.message ?: "拖放失败") }
            finally {
                if (!dragging) { dragTargets?.close(); dragTargets = null }
                if (closed) close()
            }
        }
        return true
    }
    private fun gestureEnded() {
        prepared?.cancel(); prepared = null; preparedId = null
        if (!dragging) { dragEpoch++; dragJob?.cancel() }
    }
    private fun dragEnded(accepted: Boolean) {
        if (!dragging) return
        dragging = false; binding.root.removeCallbacks(dragDeadline)
        val target = dragTargets
        target?.close(); dragTargets = null
        host.panelDragging(false)
        val repin = repinAfterDrag; repinAfterDrag = null
        if (closed) { close(); return }
        if (repin != null) withPin(repin) { host.pin(it,true) }
        else if (accepted && !dragCancelled) requestClose()
    }

    private inner class Holder(val row: HukoriToolsPinPoolItemBinding) : RecyclerView.ViewHolder(row.root) {
        var preview: Job? = null
        var image: ManagedBitmap? = null
        var gesture: HukoriLongPressDragDetector? = null
        private var stamp = 0L
        fun clear() {
            stamp++; preview?.cancel(); preview = null
            gesture?.close(); gesture = null
            row.root.setOnTouchListener(null); row.root.setOnClickListener(null)
            row.reminderIcon.setOnClickListener(null); row.previewImage.setImageDrawable(null)
            image?.close(); image = null
            glass.release(row.root)
        }
        fun bind(item: JSONObject) {
            clear()
            val token = stamp
            val hasImage = item.getString("type") == "IMAGE"
            val padding = (if (hasImage) 4 else 12).dp.toInt()
            row.itemContentContainer.setPadding(padding,padding,padding,padding)
            val pinned = item.getLong("pinnedAt") > 0
            val color = if (pinned) ColorUtils.blendARGB(palette.surfaceContainerHighColor,palette.primaryColor,.22f) else palette.surfaceContainerColor
            glass.applyCardStyle(row.root, color, cardBlur && blur.available, blurRegion = false)
            row.root.foreground = if (pinned) GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE; cornerRadius = row.root.radius; setColor(Color.TRANSPARENT); setStroke(4.dp.toInt(),palette.primaryColor)
            } else null
            if (pinned || hasImage) row.root.strokeWidth = 0 else glass.applyGlassEdge(row.root)
            row.previewImage.visibility = if (hasImage) View.VISIBLE else View.GONE
            row.previewText.visibility = if (hasImage) View.GONE else View.VISIBLE
            row.previewText.text = if (hasImage) "" else item.optString("text")
            val time = item.getLong("reminderAt")
            row.reminderIcon.visibility = if (time > System.currentTimeMillis()) View.VISIBLE else View.GONE
            row.reminderIcon.setOnClickListener { if (!closed && !closing) host.notice(context.getString(R.string.hukori_tools_pin_pool_reminder_time_tip,formatTime(time))) }
            row.root.setOnClickListener { if (!closed && !closing && !dragging) pinMenu(row.root,item) }
            gesture = HukoriLongPressDragDetector(row.root,{ prepareDrag(item) },{ startDrag(row.root,item) },
                { shareMenu(row.root,item) },::gestureEnded).also { row.root.setOnTouchListener(it) }
            if (hasImage) {
                val width = minOf(host.windows.width,720.dp.toInt(),4096)
                val height = minOf(host.windows.height,420.dp.toInt(),4096)
                row.previewImage.maxWidth = width; row.previewImage.maxHeight = height
                val id = item.getString("imageId"); val key = "$id@$width:$height"
                image = cache.get(key)?.acquire()
                if (image != null) { row.previewImage.setImageBitmap(image!!.requireBitmap()); return }
                preview = scope.launch {
                    var owned: ManagedBitmap? = null
                    try {
                        previewSlots.withPermit {
                            ensureActive()
                            owned = host.worker.image("loadImage",JSONObject().put("imageId",id).put("maxWidth",width).put("maxHeight",height))
                        }
                        if (!closed && !closing && stamp == token) {
                            val loaded = requireNotNull(owned)
                            cache.put(key,requireNotNull(loaded.acquire()))
                            image = loaded; owned = null
                            row.previewImage.setImageBitmap(loaded.requireBitmap())
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Throwable) { if (!closed && stamp == token) row.previewImage.contentDescription = context.getString(R.string.hukori_tools_pin_pool_image_read_failed) }
                    finally { owned?.close() }
                }
            }
        }
    }
    override fun close() {
        if (cleaned) return
        closed = true; closing = true; revision++; reminderEpoch++; job.cancel()
        val cleanup = HukoriCleanup()
        cleanup.attempt { firstFrame.removeListener() }
        cleanup.attempt { animator?.let { it.removeAllListeners(); it.cancel() }; animator = null }
        cleanup.attempt { changed?.close(); changed = null }
        cleanup.attempt { preferenceChanged?.close(); preferenceChanged = null }
        cleanup.attempt { binding.root.removeCallbacks(dragDeadline) }
        cleanup.attempt { if (dragging) host.cancelDrag() }
        if (dragging) { cleanup.finish(); return }
        cleanup.attempt { menu?.close(); menu = null }
        cleanup.attempt { confirm?.close(); confirm = null }
        cleanup.attempt { closePickers() }
        holders.toList().forEach { holder -> cleanup.attempt { holder.clear(); holders.remove(holder) } }
        cleanup.attempt { cache.evictAll() }
        cleanup.attempt { glass.close() }
        cleanup.attempt { binding.pinRecycler.stopScroll(); binding.pinRecycler.adapter = null; items = emptyList() }
        cleanup.attempt { ViewCompat.setOnApplyWindowInsetsListener(binding.root,null) }
        cleanup.attempt { if (!dragging) { dragTargets?.close(); dragTargets = null; host.panelDragging(false) } }
        cleanup.attempt { blur.close() }
        try { cleanup.finish(); cleaned = !dragging }
        finally { if (!notified) { notified = true; host.poolClosed(this) } }
    }
}
