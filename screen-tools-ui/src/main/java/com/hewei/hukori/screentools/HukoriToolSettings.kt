package com.hewei.hukori.screentools

import android.content.ComponentName
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.Toolbar
import androidx.core.view.isGone
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.hewei.hukori.screentools.search.HukoriToolIcons
import com.hewei.hukori.screentools.search.config.SearchEngine
import com.hewei.hukori.screentools.settings.ui.SettingsNavRow
import com.hewei.hukori.screentools.ui.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** GestureEVO settings contents. Preferences belong to the runtime user, never a node draft. */
internal class HukoriToolSettings(internal val host: HukoriScreenToolSession, private val section: String,
                                  private val retired: () -> Unit) : AutoCloseable {
    val context = host.context
    val inflater = LayoutInflater.from(context)
    private val ui = android.os.Handler(requireNotNull(android.os.Looper.myLooper()))
    private val job = SupervisorJob(host.scope.coroutineContext[Job])
    private val scope = CoroutineScope(host.scope.coroutineContext + job)
    private val pages = LinkedHashSet<Page>()
    private val writes = Mutex()
    private var started = false
    private var closed = false
    private var notified = false
    var preferences = JSONObject(host.preferences.toString())
        private set
    val isRetired: Boolean get() = closed && pages.isEmpty() && job.isCompleted
    init { job.invokeOnCompletion { ui.post(::advance) } }
    fun start() {
        check(!started && !closed); started = true
        when (section) {
            "engines" -> HukoriEngineSettings(this).show()
            "links" -> HukoriLinkSettings(this).show()
            else -> general()
        }
    }
    internal inner class Page(val root: View, private val sheet: Boolean, private val dialog: AlertDialog? = null) : AutoCloseable {
        private val work = SupervisorJob(job)
        val scope = CoroutineScope(this@HukoriToolSettings.scope.coroutineContext + work)
        val icons = HukoriToolIcons(host.worker, scope)
        val disposals = ArrayList<() -> Unit>()
        var back: (() -> Boolean)? = null
        var active = true
            private set
        private var popup: HukoriToolPopup? = null
        private var disposed = false
        val isRetired get() = !active && disposed && popup == null && work.isCompleted
        init { work.invokeOnCompletion { ui.post(::advance) } }
        fun show() {
            check(!closed && pages.add(this))
            val value = HukoriToolPopup(host.overlays, root, -1, if (dialog != null) -2 else -1, true)
            popup = value
            value.setUserDismissInterceptor { back?.invoke() == true }
            value.setOnDismissRequestedListener { deactivate() }
            value.setOnDismissListener {
                popup = null; dispose(); dialog?.dismiss(); advance()
            }
            try { if (sheet) value.showBottomSheet() else value.showCentered(if (dialog == null) 0f else .32f, if (dialog == null) 0 else 16) }
            catch (error: Throwable) { close(); throw error }
        }
        private fun deactivate() { active = false; work.cancel() }
        private fun dispose() {
            if (disposed) return
            val cleanup = com.hewei.hukori.screentools.lifecycle.HukoriCleanup()
            cleanup.attempt { icons.close() }
            disposals.toList().forEach { action -> cleanup.attempt { action(); disposals.remove(action) } }
            cleanup.finish(); disposed = true
        }
        fun launch(block: suspend CoroutineScope.() -> Unit): Job = scope.launch {
            if (!active) return@launch
            try { block() } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) { if (active) host.error(error.message ?: "设置操作失败") }
        }
        fun click(id: Int, action: suspend CoroutineScope.() -> Unit) {
            root.findViewById<View>(id).setOnClickListener { if (active) launch(action) }
        }
        override fun close() {
            deactivate()
            popup?.close(); popup = null
            dispose(); dialog?.dismiss(); advance()
        }
    }
    fun page(layout: Int, title: String? = null, sheet: Boolean = false): Page = page(inflater.inflate(layout, null), title, sheet)
    fun page(root: View, title: String? = null, sheet: Boolean = false): Page {
        root.setBackgroundColor(com.google.android.material.color.MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurface, "tool settings"))
        val page = Page(root, sheet)
        root.findViewById<Toolbar>(R.id.toolbar)?.let {
            if (title != null) it.title = title
            it.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            it.setNavigationOnClickListener { if (page.back?.invoke() != true) page.close() }
        }
        page.show()
        return page
    }
    fun form(title: String, content: View, accept: suspend (Page) -> Unit): Page {
        val dialog = MaterialAlertDialogBuilder(context).setTitle(title).setView(content)
            .setPositiveButton("确定", null).setNegativeButton("取消", null).create()
        dialog.create()
        val panel = requireNotNull(dialog.findViewById<View>(androidx.appcompat.R.id.parentPanel))
        (panel.parent as ViewGroup).removeView(panel)
        val frame = FrameLayout(dialog.context).apply {
            background = dialog.window?.decorView?.background?.constantState?.newDrawable(resources)
            addView(panel, FrameLayout.LayoutParams(-1, -2))
        }
        val page = Page(frame, false, dialog)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { page.close() }
        var saving = false
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!page.active || saving) return@setOnClickListener
            saving = true; it.isEnabled = false
            page.launch { try { accept(page) } finally { saving = false; if (page.active) it.isEnabled = true } }
        }
        page.show()
        return page
    }
    fun text(title: String, initial: String = "", hint: String = "", multiline: Boolean = true, inputType: Int? = null, accept: suspend (String) -> Unit): Page {
        val field = inflater.inflate(R.layout.hukori_tools_search_engine_dialog_edit_text, null) as TextInputLayout
        val input = field.findViewById<TextInputEditText>(R.id.edit_text)
        input.setText(initial); input.hint = hint
        input.filters = arrayOf(android.text.InputFilter.LengthFilter(65_536))
        if (inputType != null) input.inputType = inputType
        if (!multiline) { input.setSingleLine(true); input.minHeight = (48 * context.resources.displayMetrics.density).toInt() }
        return form(title, field) { page ->
            try { accept(input.text.toString()); page.close() }
            catch (error: IllegalArgumentException) { field.error = error.message; input.requestFocus() }
        }
    }
    suspend fun choose(title: String, labels: List<String>): Int? = HukoriToolChoice.select(context, host.overlays, title, labels)
    suspend fun write(key: String, value: Any) = writes.withLock {
        host.worker.call("setPreference", JSONObject().put("key", key).put("value", value))
        preferences.put(key, value)
    }
    suspend fun mutate(operation: String, input: JSONObject) = writes.withLock {
        preferences = host.worker.call(operation, input).getJSONObject("preferences")
    }
    suspend fun refresh() = writes.withLock { preferences = host.worker.preferences() }
    suspend fun copy(text: String) { host.worker.call("copyText", JSONObject().put("text", text)); host.notice("已复制") }
    fun bindSwitch(page: Page, id: Int, key: String, default: Boolean = false, after: (Boolean) -> Unit = {}) {
        val view = page.root.findViewById<CompoundButton>(id)
        view.setOnCheckedChangeListener(null)
        view.isChecked = preferences.optBoolean(key, default)
        after(view.isChecked)
        view.setOnCheckedChangeListener { _, checked ->
            if (page.active) page.launch { write(key, checked); if (page.active) after(checked) }
        }
    }
    fun hide(page: Page, vararg ids: Int) { ids.forEach { page.root.findViewById<View>(it)?.isGone = true } }
    fun hideSwitch(page: Page, vararg ids: Int) { ids.forEach { (page.root.findViewById<View>(it)?.parent as? View)?.isGone = true } }
    private fun general() {
        val page = page(R.layout.hukori_tools_activity_inspire_settings)
        hide(page, R.id.globalPressCard, R.id.PointerCard, R.id.keyboardTypeCard, R.id.accessibilitySettingsCard,
            R.id.default_share_behavior_row, R.id.external_drop_conversion_row, R.id.external_drop_sidebar_max_columns_row,
            R.id.external_drop_sidebar_max_height_row, R.id.external_drop_sidebar_fill_priority_row,
            R.id.notification_listener_white_list_button, R.id.notification_icon_black_list_button)
        hideSwitch(page, R.id.externalDropSwitch, R.id.externalDropEnginesSwitch, R.id.notificationIconSwitch)
        bindSwitch(page, R.id.ocrPrioritySwitch, "inspire_ocr_priority", true)
        bindSwitch(page, R.id.defaultImageTextOverlaySwitch, "key_default_image_text_overlay")
        bindSwitch(page, R.id.screenContentLinkRadarSwitch, "key_screen_content_link_radar")
        bindSwitch(page, R.id.doubleCheckSwitch, "key_inspire_double_check")
        bindSwitch(page, R.id.selectionVibrateSwitch, "key_inspire_selection_vibrate", true)
        bindSwitch(page, R.id.edgeBackSwitch, "key_inspire_edge_back", true)
        bindSwitch(page, R.id.delayRemoveImageSwitch, "key_inspire_delay_remove_image")
        bindSwitch(page, R.id.showEngineSwitch, "key_inspire_show_engine")
        bindSwitch(page, R.id.strongCopySwitch, "key_inspire_strong_copy")
        bindSwitch(page, R.id.pinPoolLocalRuleExtractionSwitch, "key_pin_pool_local_rule_extraction")
        bindSwitch(page, R.id.pinPoolSaveScreenContentSwitch, "key_pin_pool_save_screen_content_images", true) {
            page.root.findViewById<View>(R.id.pin_pool_auto_delete_group).isGone = !it
        }
        bindSwitch(page, R.id.pinPoolAutoCopyClipboardSwitch, "key_pin_pool_auto_copy_image_to_clipboard")
        choicePreference(page, R.id.pin_pool_mode_row, R.id.selected_pin_pool_mode_text, "key_pin_pool_display_mode", "Pin 池展示方式",
            listOf("fullscreen", "left_sidebar", "right_sidebar", "follow_trigger"), listOf("全屏", "左侧栏", "右侧栏", "跟随打开位置"), "right_sidebar")
        choicePreference(page, R.id.external_drop_position_row, R.id.selected_external_drop_position_text, "key_external_drop_position", "外拖浮窗位置",
            listOf("bottom", "left", "right"), listOf("底部", "左侧", "右侧"), "bottom")
        numberPreference(page, R.id.pin_pool_auto_delete_row, R.id.selected_pin_pool_auto_delete_text,
            "key_pin_pool_auto_delete_days", "自动清理天数", 0, 0..30)
        numberPreference(page, R.id.notification_display_time_row, R.id.selected_notification_display_time_text,
            "key_notification_image_display_seconds", "图片通知显示秒数", 6, 1..3600)
        page.click(R.id.notification_permission_button) { host.windows.external { host.worker.launch(context, JSONObject().put("kind", "notifications")) } }
        page.click(R.id.search_engines_row) { HukoriEngineSettings(this@HukoriToolSettings).show() }
        page.click(R.id.link_rules_row) { HukoriLinkSettings(this@HukoriToolSettings).show() }
        targetPreference(page, "translation", "translate", R.id.translation_app_row, R.id.selected_translation_app_text, R.id.clear_translation_app_button)
        targetPreference(page, "search", "search", R.id.search_app_row, R.id.selected_search_app_text, R.id.clear_search_app_button)
        targetPreference(page, "image", "openImage", R.id.image_app_row, R.id.selected_image_app_text, R.id.clear_image_app_button)
        targetPreference(page, "default_share_image", "shareImage", R.id.default_share_image_app_row, R.id.selected_default_share_image_app_text, R.id.clear_default_share_image_app_button)
    }
    private fun choicePreference(page: Page, row: Int, label: Int, key: String, title: String, values: List<String>, labels: List<String>, default: String) {
        val text = page.root.findViewById<TextView>(label)
        fun show() { text.text = labels[values.indexOf(preferences.optString(key, default)).coerceAtLeast(0)] }
        show()
        page.click(row) { choose(title, labels)?.let {
            write(key, values[it]); if (page.active) show()
        } }
    }
    private fun numberPreference(page: Page, row: Int, label: Int, key: String, title: String, default: Int, range: IntRange) {
        val value = page.root.findViewById<TextView>(label)
        value.text = preferences.optInt(key, default).toString()
        page.click(row) {
            text(
                title = title,
                initial = value.text.toString(),
                hint = "请输入 ${range.first}–${range.last} 范围内的整数",
                multiline = false,
                inputType = android.text.InputType.TYPE_CLASS_NUMBER,
            ) {
                val number = requireNotNull(it.trim().toIntOrNull()) { "请输入整数" }
                require(number in range) { "范围为 ${range.first}–${range.last}" }
                write(key, number); if (page.active) value.text = number.toString()
            }
        }
    }
    private fun targetPreference(page: Page, key: String, kind: String, row: Int, label: Int, clear: Int) {
        val appKey = "key_${key}_app"; val linkKey = "key_${key}_link"
        val value = page.root.findViewById<TextView>(label)
        fun update() {
            value.text = preferences.optString(linkKey).ifBlank { preferences.optString(appKey).ifBlank { "未选择" } }
            page.root.findViewById<View>(clear).isGone = preferences.optString(appKey).isBlank() && preferences.optString(linkKey).isBlank()
        }
        update()
        page.click(clear) { write(appKey, ""); if (kind in setOf("search", "translate")) write(linkKey, ""); update() }
        page.click(row) {
            val link = if (kind in setOf("search", "translate")) {
                val selection = choose("打开方式", listOf("选择应用", "填写链接")) ?: return@click
                selection == 1
            } else false
            if (link) text("链接模板", preferences.optString(linkKey), "用 %s 表示编码后的文字，%q 表示原文") {
                require(it.isBlank() || !android.net.Uri.parse(it).scheme.isNullOrBlank()) { "链接必须包含 scheme" }
                write(linkKey, it.trim()); if (it.isNotBlank()) write(appKey, ""); if (page.active) update()
            } else pickApplication(kind, component = true) { selected ->
                write(appKey, ComponentName(selected.getString("package"), selected.getString("activity")).flattenToString())
                if (kind in setOf("search", "translate")) write(linkKey, "")
                if (page.active) update()
            }
        }
    }
    fun pickApplication(kind: String = "application", pkg: String? = null, component: Boolean = false, chosen: suspend (JSONObject) -> Unit) {
        val page = page(R.layout.hukori_tools_app_select_bottomsheet, sheet = true)
        val filters = page.root.findViewById<ChipGroup>(R.id.filterChipGroup)
        filters.isGone = kind == "activity"
        val progress = page.root.findViewById<View>(R.id.hukori_tools_picker_loading)
        val empty = page.root.findViewById<TextView>(R.id.emptyAppList)
        val list = page.root.findViewById<RecyclerView>(R.id.appList)
        list.layoutManager = LinearLayoutManager(context)
        val input = page.root.findViewById<TextInputEditText>(R.id.searchInput)
        val all = ArrayList<JSONObject>()
        var filtered = emptyList<JSONObject>()
        var selecting = false
        var loading = true
        var error: String? = null
        val adapter = object : RecyclerView.Adapter<Holder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(inflater.inflate(R.layout.hukori_tools_app_select_list_item, parent, false))
            override fun getItemCount() = filtered.size
            override fun onBindViewHolder(holder: Holder, position: Int) {
                val item = filtered[position]
                holder.itemView.findViewById<TextView>(R.id.name).text = item.getString("label")
                holder.itemView.findViewById<TextView>(R.id.packageName).text = item.getString("package") +
                    if (component && item.optString("activity").isNotBlank()) "/" + item.getString("activity") else ""
                val icon = holder.itemView.findViewById<com.hewei.hukori.screentools.gesture.ui.RoundImageTextView>(R.id.icon)
                page.icons.bind(icon, SearchEngine().apply { name = item.getString("label"); targetPackage = item.getString("package") }, false)
                holder.itemView.setOnClickListener {
                    if (!page.active || selecting) return@setOnClickListener
                    selecting = true
                    page.launch { try { chosen(item); page.close() } finally { selecting = false } }
                }
            }
            override fun onViewRecycled(holder: Holder) { page.icons.release(holder.itemView.findViewById(R.id.icon)) }
        }
        list.adapter = adapter
        fun filter() {
            val query = input.text.toString().trim()
            val system = filters.checkedChipId == R.id.chipSystem
            filtered = all.filter { (filters.isGone || it.optBoolean("system") == system) &&
                (query.isBlank() || it.getString("label").contains(query, true) || it.getString("package").contains(query, true) || it.optString("activity").contains(query, true)) }
            adapter.notifyDataSetChanged()
            progress.isGone = !loading
            empty.isGone = loading || filtered.isNotEmpty()
            empty.text = error?.let { "$it\n点击重试" } ?: context.getString(R.string.hukori_tools_app_select_empty)
        }
        input.doAfterTextChanged { if (page.active) filter() }
        filters.setOnCheckedStateChangeListener { _, _ -> if (page.active) filter() }
        page.disposals.add { list.adapter = null }
        fun load() = page.launch {
            loading = true; error = null; filter()
            try { val values = applications(kind, pkg); ensureActive(); all.clear(); all.addAll(values) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) { error = failure.message ?: "无法读取应用列表" }
            finally { loading = false; if (page.active) filter() }
        }
        empty.setOnClickListener { if (page.active && error != null && !loading) load() }
        load()
    }
    suspend fun applications(kind: String = "application", pkg: String? = null): List<JSONObject> {
        val query = java.util.UUID.randomUUID().toString()
        val all = ArrayList<JSONObject>()
        var complete = false
        try {
            var offset = 0
            do {
                val result = host.worker.call("applications", JSONObject().put("kind", kind).put("queryId", query).put("offset", offset).apply { pkg?.let { put("package", it) } })
                currentCoroutineContext().ensureActive()
                val rows = result.getJSONArray("items")
                repeat(rows.length()) { all.add(rows.getJSONObject(it)) }
                require(all.size <= 8192) { "应用候选超过预算" }
                val next = if (result.isNull("nextOffset")) -1 else result.getInt("nextOffset")
                check(next == -1 || next > offset) { "应用选择分页未推进" }
                offset = next
            } while (offset >= 0)
            complete = true
            return all
        } finally {
            if (!complete) withContext(NonCancellable) {
                try { host.worker.call("applications", JSONObject().put("queryId", query).put("release", true)) }
                catch (failure: Throwable) { android.util.Log.w("HukoriScreenTools", "Picker cleanup deferred to worker session", failure) }
            }
        }
    }
    class Holder(view: View) : RecyclerView.ViewHolder(view)
    private fun advance() {
        pages.removeAll { it.isRetired }
        if (started && pages.isEmpty() && !closed) { closed = true; job.cancel() }
        if (isRetired && !notified) { notified = true; retired() }
    }
    override fun close() {
        closed = true; job.cancel()
        val cleanup = com.hewei.hukori.screentools.lifecycle.HukoriCleanup()
        pages.toList().asReversed().forEach { cleanup.attempt { it.close() } }
        advance(); cleanup.finish()
    }
}
