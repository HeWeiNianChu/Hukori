package com.hewei.hukori.screentools

import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.widget.Toolbar
import androidx.core.view.isGone
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.hewei.hukori.screentools.gesture.ui.RoundImageTextView
import com.hewei.hukori.screentools.inspire.ManagedBitmap
import com.hewei.hukori.screentools.search.QuickSearchEnginePager
import com.hewei.hukori.screentools.search.config.*
import com.hewei.hukori.screentools.ui.HukoriToolDialog
import com.hewei.hukori.screentools.utils.icon.EditableIconDrawable
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Original engine manager/editor layouts and every engine mode, backed by user-scoped storage. */
internal class HukoriEngineSettings(private val settings: HukoriToolSettings) {
    private val host get() = settings.host
    private val context get() = settings.context
    private fun <T : View> View.item(id: Int): T = findViewById(id)
    private fun names() = listOf("链接搜索", "分享文字", "分享图片", "启动 Activity", "外部链接跳转")
    private fun engines(): List<SearchEngine> = requireNotNull(SearchEngine.toModelList(settings.preferences.optString("search_engines", "[]")))
    private fun command(action: String) = JSONObject().put("action", action)
    fun show() {
        val page = settings.page(R.layout.hukori_tools_activity_search_engine_settings)
        val root = page.root
        settings.hide(page, R.id.functionSettingsCard, R.id.defaultSearchPageCard, R.id.hiddenResultsCard)
        settings.hideSwitch(page, R.id.search_bottom_layout_switch, R.id.result_double_column_switch, R.id.keyboard_follow_animation_switch)
        settings.bindSwitch(page, R.id.engine_label_visbility_switch, "search_engine_show_label", true)
        settings.bindSwitch(page, R.id.image_engine_badge_switch, "search_engine_show_image_badge", true)
        var values = emptyList<SearchEngine>()
        var revision = 0L
        var dragging = false
        val list = root.item<RecyclerView>(R.id.engine_recycler)
        list.layoutManager = LinearLayoutManager(context)
        lateinit var touch: ItemTouchHelper
        lateinit var refresh: () -> Unit
        val adapter = object : RecyclerView.Adapter<HukoriToolSettings.Holder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = HukoriToolSettings.Holder(
                settings.inflater.inflate(R.layout.hukori_tools_search_engine_manage_item, parent, false))
            override fun getItemCount() = values.size
            override fun onBindViewHolder(holder: HukoriToolSettings.Holder, position: Int) {
                val value = values[position]; val view = holder.itemView
                view.item<TextView>(R.id.engine_name).text = value.name
                view.item<TextView>(R.id.engine_type).text = names()[value.engineType.ordinal] +
                    if (value.imageShareEnabled && value.engineType != EngineType.SHARE_IMAGE_TO_APP) " / 图片" else ""
                view.item<View>(R.id.default_badge).isGone = value.tag != settings.preferences.optString("key_default_engine_tag")
                view.item<View>(R.id.hide_badge).isGone = value.showInSearchEngineList
                page.icons.bind(view.item(R.id.engine_icon), value, settings.preferences.optBoolean("search_engine_show_image_badge", true))
                view.setOnClickListener { if (page.active) edit(value) }
                val menu = {
                    page.launch {
                        when (val choice = settings.choose(value.name.orEmpty(), listOf("设为默认", "编辑", if (value.showInSearchEngineList) "隐藏" else "显示", "删除", "上移", "下移"))) {
                            0 -> settings.mutate("engineSettings", command("default").put("id", value.tag))
                            1 -> edit(value)
                            2 -> settings.mutate("engineSettings", command("show").put("id", value.tag).put("enabled", !value.showInSearchEngineList))
                            3 -> {
                                val dialog = HukoriToolDialog.confirm(context, host.overlays, "删除搜索引擎", value.name.orEmpty(), "删除", "取消") {
                                    page.launch { settings.mutate("engineSettings", command("delete").put("ids", JSONArray(listOf(value.tag)))); refresh() }
                                }
                                page.disposals.add { dialog.close() }
                            }
                            4, 5 -> {
                                val order = values.map { it.tag }.toMutableList()
                                val from = order.indexOf(value.tag)
                                val to = from + if (choice == 4) -1 else 1
                                if (from in order.indices && to in order.indices) {
                                    order.add(to, order.removeAt(from))
                                    settings.mutate("engineSettings", command("order").put("ids", JSONArray(order)))
                                }
                            }
                        }
                        refresh()
                    }
                }
                view.setOnLongClickListener { menu(); true }
                view.item<View>(R.id.drag_handle).apply {
                    setOnClickListener { menu() }
                    setOnTouchListener { _, event -> if (event.actionMasked == MotionEvent.ACTION_DOWN) touch.startDrag(holder); false }
                }
            }
            override fun onViewRecycled(holder: HukoriToolSettings.Holder) { page.icons.release(holder.itemView.item(R.id.engine_icon)) }
        }
        list.adapter = adapter
        refresh = {
            val epoch = ++revision
            page.launch {
                settings.refresh()
                if (epoch == revision && !dragging) {
                    values = engines()
                    adapter.notifyDataSetChanged()
                    root.item<View>(R.id.empty_view).isGone = values.isNotEmpty()
                    root.item<View>(R.id.progress_bar).isGone = true
                }
            }
        }
        touch = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun isLongPressDragEnabled() = false
            override fun onSelectedChanged(holder: RecyclerView.ViewHolder?, actionState: Int) { dragging = actionState == ItemTouchHelper.ACTION_STATE_DRAG; super.onSelectedChanged(holder, actionState) }
            override fun onMove(rv: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
                val a = from.bindingAdapterPosition; val b = to.bindingAdapterPosition
                if (a !in values.indices || b !in values.indices) return false
                values = values.toMutableList().apply { add(b, removeAt(a)) }; adapter.notifyItemMoved(a, b); return true
            }
            override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit
            override fun clearView(rv: RecyclerView, holder: RecyclerView.ViewHolder) {
                super.clearView(rv, holder); dragging = false
                val order = values.map { it.tag }
                page.launch { settings.mutate("engineSettings", command("order").put("ids", JSONArray(order))); refresh() }
            }
        }).also { it.attachToRecyclerView(list) }
        page.disposals.add { touch.attachToRecyclerView(null); list.adapter = null }
        val observer = host.observeTools("preferences", refresh)
        page.disposals.add { observer.close() }
        fun count(key: String, valueId: Int, lessId: Int, moreId: Int, default: Int, range: IntRange) {
            fun update() {
                val number = settings.preferences.optInt(key, default).coerceIn(range)
                root.item<TextView>(valueId).text = number.toString()
                root.item<View>(lessId).isEnabled = number > range.first
                root.item<View>(moreId).isEnabled = number < range.last
            }
            listOf(lessId to -1, moreId to 1).forEach { (id, delta) -> page.click(id) {
                settings.write(key, (settings.preferences.optInt(key, default) + delta).coerceIn(range)); update()
            } }
            update()
        }
        count("search_engine_row_count", R.id.tv_row_count, R.id.btn_decrease_rows, R.id.btn_increase_rows, 1, 1..5)
        count("search_engine_column_count", R.id.tv_column_count, R.id.btn_decrease_columns, R.id.btn_increase_columns, 5, 2..8)
        page.click(R.id.fab_add) { edit(null) }
        page.click(R.id.btn_import) { settings.text("导入搜索引擎", hint = "粘贴搜索引擎 JSON") {
            val incoming = requireNotNull(SearchEngine.toModelList(it)) { "搜索引擎 JSON 无效" }; SearchEngine.validate(incoming)
            settings.mutate("engineSettings", command("import").put("value", it)); refresh()
        } }
        page.click(R.id.btn_export) { settings.copy(SearchEngine.toExportJsonList(engines())) }
        page.click(R.id.previewSortCard) { previewSort() }
        refresh()
    }
    private fun previewSort() {
        val pager = QuickSearchEnginePager(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(Toolbar(context).apply { id = R.id.toolbar; title = "长按图标拖动排序" }, LinearLayout.LayoutParams(-1, -2))
            addView(pager, LinearLayout.LayoutParams(-1, -2))
        }
        val page = settings.page(root)
        val prefs = settings.preferences
        pager.setIconLoader(page.icons::bind, page.icons::release)
        pager.configure(QuickSearchEnginePager.Config(prefs.optInt("search_engine_row_count", 1).coerceIn(1, 5),
            prefs.optInt("search_engine_column_count", 5).coerceIn(2, 8), prefs.optBoolean("search_engine_show_label", true),
            prefs.optBoolean("search_engine_show_image_badge", true), true))
        pager.setCallbacks({}, {}, { values -> page.launch {
            settings.mutate("engineSettings", command("order").put("ids", JSONArray(values.map { it.tag })))
        } })
        pager.submitList(engines())
    }
    private fun edit(original: SearchEngine?) {
        val value = original?.let { requireNotNull(SearchEngine.toModel(it.toJson())) } ?: SearchEngine()
        val page = settings.page(R.layout.hukori_tools_activity_search_engine_add, if (original == null) "添加搜索引擎" else "编辑搜索引擎")
        val root = page.root
        val icon = root.item<RoundImageTextView>(R.id.engineIcon)
        val input = root.item<TextInputEditText>(R.id.etEngineName)
        input.setText(value.name)
        input.filters = arrayOf(android.text.InputFilter.LengthFilter(256))
        var iconImage: ManagedBitmap? = null
        var pendingIcon: String? = null
        var saving = false
        var tabsPackage: String? = null
        var tabsRequest: Job? = null
        fun updateCustomTabs() {
            val target = value.targetPackage.orEmpty()
            if (tabsPackage == target) return
            tabsPackage = target; tabsRequest?.cancel()
            val switch = root.item<CompoundButton>(R.id.useCustomTabsSwitch)
            switch.isEnabled = false
            (switch.parent as View).isGone = true
            if (target.isBlank()) { value.useCustomTabs = false; switch.isChecked = false; return }
            tabsRequest = page.launch {
                val supported = host.worker.call("applications", JSONObject().put("kind", "customTabs").put("package", target)).getBoolean("supported")
                if (tabsPackage == target && page.active) {
                    if (!supported) { value.useCustomTabs = false; switch.isChecked = false }
                    (switch.parent as View).isGone = !supported
                    switch.isEnabled = supported
                }
            }
        }
        page.disposals.add { icon.setImage(null); iconImage?.close(); iconImage = null }
        fun preview() { if (pendingIcon == null) page.icons.bind(icon, value, settings.preferences.optBoolean("search_engine_show_image_badge", true)) }
        input.doAfterTextChanged { if (page.active) { value.name = it.toString(); preview() } }
        fun text(id: Int, content: String?) { root.item<TextView>(id).text = content.orEmpty() }
        fun update() {
            text(R.id.tvSearchLink, value.searchLink); text(R.id.directLinkTargetPackage, value.targetPackage)
            text(R.id.shareAppTargetActivity, value.targetActivity ?: value.targetPackage)
            text(R.id.shareImageTargetActivity, value.targetActivity ?: value.targetPackage)
            text(R.id.jumpActivityTargetPackage, value.targetPackage); text(R.id.jumpActivityTargetActivity, value.targetActivity)
            text(R.id.tvExternPackage, value.externJumpPackage); text(R.id.tvExternLink, value.externJumpLink)
            text(R.id.externJumpTargetActivity, value.targetActivity)
            text(R.id.imageShareDualTargetActivity, value.imageTargetActivity ?: value.imageTargetPackage)
            text(R.id.mixedContentModeValue, when (value.mixedContentMode) { SearchContentMode.TEXT -> "文字"; SearchContentMode.IMAGE -> "图片"; SearchContentMode.ASK -> "每次询问" })
            updateCustomTabs()
            preview()
        }
        val groups = listOf(R.id.directLinkConfig, R.id.share_to_app_config, R.id.share_image_to_app_config, R.id.jumpActivityConfig, R.id.externJumpConfig)
        val chips = listOf(R.id.chipDirectLink, R.id.chipShareToApp, R.id.chipShareImageToApp, R.id.chipJumpActivity, R.id.chipExternJump)
        fun showMode() {
            groups.forEachIndexed { index, id -> root.item<View>(id).isGone = index != value.engineType.ordinal }
            root.item<View>(R.id.shareImageDualConfig).isGone = value.engineType == EngineType.SHARE_IMAGE_TO_APP
            root.item<View>(R.id.imageShareDualDetails).isGone = !value.imageShareEnabled
            update()
        }
        root.item<ChipGroup>(R.id.modeChipGroup).apply {
            check(chips[value.engineType.ordinal])
            setOnCheckedStateChangeListener { _, ids -> if (page.active) ids.firstOrNull()?.let { value.engineType = EngineType.entries[chips.indexOf(it)]; showMode() } }
        }
        fun toggle(id: Int, initial: Boolean, changed: (Boolean) -> Unit) {
            root.item<CompoundButton>(id).apply { isChecked = initial; setOnCheckedChangeListener { _, next -> if (page.active) changed(next) } }
        }
        toggle(R.id.useCustomTabsSwitch, value.useCustomTabs) { value.useCustomTabs = it }
        toggle(R.id.jumpActivityAutoInputEnter, value.autoInputEnter) { value.autoInputEnter = it }
        toggle(R.id.externJumpAutoInputEnter, value.autoInputEnter) { value.autoInputEnter = it }
        toggle(R.id.imageShareEnableSwitch, value.imageShareEnabled) { value.imageShareEnabled = it; showMode() }
        page.click(R.id.btnEditSearchLink) { settings.text("搜索链接", value.searchLink.orEmpty(), "%s 为编码后的文字，%q 为原文") {
            require(it.isNotBlank()); value.searchLink = it; update()
        } }
        page.click(R.id.btnEditExternLink) { settings.text("跳转链接", value.externJumpLink.orEmpty(), "%s 为编码后的文字，%q 为原文") {
            require(it.isNotBlank()); value.externJumpLink = it; update()
        } }
        page.click(R.id.directLinkSelectActivity) { settings.pickApplication { selected ->
            value.targetPackage = selected.getString("package"); value.targetActivity = null; update()
        } }
        fun selectActivity(kind: String, set: (String, String) -> Unit) {
            if (kind != "activity") settings.pickApplication(kind, component = true) { selected -> set(selected.getString("package"), selected.getString("activity")); update() }
            else settings.pickApplication { application -> settings.pickApplication("activity", application.getString("package"), true) { selected ->
                set(selected.getString("package"), selected.getString("activity")); update()
            } }
        }
        page.click(R.id.shareAppSelectActivity) { selectActivity("shareText") { pkg, activity -> value.targetPackage = pkg; value.targetActivity = activity } }
        page.click(R.id.shareImageSelectActivity) { selectActivity("shareImage") { pkg, activity -> value.targetPackage = pkg; value.targetActivity = activity } }
        page.click(R.id.jumpActivitySelectActivity) { selectActivity("activity") { pkg, activity -> value.targetPackage = pkg; value.targetActivity = activity } }
        page.click(R.id.btnSelectPackage) { settings.pickApplication { value.externJumpPackage = it.getString("package"); update() } }
        page.click(R.id.btnSelectTargetActivity) { selectActivity("activity") { pkg, activity -> value.targetPackage = pkg; value.targetActivity = activity } }
        page.click(R.id.imageShareDualSelectActivity) { selectActivity("shareImage") { pkg, activity -> value.imageTargetPackage = pkg; value.imageTargetActivity = activity } }
        page.click(R.id.mixedContentModeRow) { settings.choose("图文同时存在时", listOf("文字", "图片", "每次询问"))?.let { value.mixedContentMode = SearchContentMode.entries[it]; update() } }
        suspend fun sourceApplied(result: JSONObject) {
            val held = host.worker.image("loadImage", JSONObject().put("imageId", result.getString("imageId")))
            if (!page.active) { held.close(); return }
            page.icons.release(icon); icon.setImage(null); iconImage?.close()
            iconImage = held; pendingIcon = result.getString("imageId")
            icon.setImage(held.requireBitmap())
            value.iconType = IconType.URI; value.textIcon = null
        }
        page.click(R.id.engineIcon) {
            val picker = settings.page(R.layout.hukori_tools_bottom_sheet_icon_select, sheet = true)
            picker.click(R.id.select_gallery) {
                val source = host.windows.external { host.worker.pickImage(context) }
                iconEditor(source.getString("imageId"), value, null, ::sourceApplied) {}; picker.close()
            }
            picker.click(R.id.select_app_icon) { settings.pickApplication { selected ->
                host.worker.image("appIcon", JSONObject().put("package", selected.getString("package")).put("size", 512)).use { image ->
                    val source = host.worker.sendImage("importImage", image)
                    iconEditor(source.getString("imageId"), value, null, ::sourceApplied) {}
                }
                picker.close()
            } }
            picker.click(R.id.select_text_icon) {
                iconEditor(null, value, value.textIcon.orEmpty(), {}) { textValue ->
                    if (page.active) {
                        page.icons.release(icon); icon.setImage(null); iconImage?.close(); iconImage = null; pendingIcon = null
                        value.icon = null; value.iconType = IconType.TEXT; value.textIcon = textValue; preview()
                    }
                }; picker.close()
            }
        }
        fun validate() {
            value.name = input.text.toString().trim()
            require(!value.name.isNullOrBlank()) { "请输入搜索引擎名称" }
            require(when (value.engineType) {
                EngineType.DIRECT_LINK -> !value.searchLink.isNullOrBlank()
                EngineType.SHARE_TO_APP, EngineType.SHARE_IMAGE_TO_APP -> !value.targetPackage.isNullOrBlank()
                EngineType.JUMP_TO_ACTIVITY -> !value.targetPackage.isNullOrBlank() && !value.targetActivity.isNullOrBlank()
                EngineType.EXTERN_JUMP_LINK -> !value.externJumpPackage.isNullOrBlank() && !value.externJumpLink.isNullOrBlank() && !value.targetPackage.isNullOrBlank()
            }) { "请补齐所选模式的配置" }
            require(value.engineType == EngineType.SHARE_IMAGE_TO_APP || !value.imageShareEnabled || !value.imageTargetPackage.isNullOrBlank()) { "请选择图片分享目标" }
            SearchEngine.validate(listOf(value))
        }
        page.click(R.id.fabSave) {
            if (saving) return@click
            validate(); saving = true
            try {
                settings.mutate("engineSettings", command("save").put("value", value.toJson()).apply {
                    original?.let { put("expected", it.toJson()) }; pendingIcon?.let { put("iconImageId", it) }
                })
                page.close()
            } finally { saving = false }
        }
        page.click(R.id.fabShare) { validate(); settings.copy(SearchEngine.toExportJsonList(listOf(value))) }
        showMode()
    }
    private fun iconEditor(sourceId: String?, engine: SearchEngine, text: String?, imageSaved: suspend (JSONObject) -> Unit, textSaved: (String) -> Unit) {
        val page = settings.page(R.layout.hukori_tools_activity_icon_editor)
        val root = page.root
        val preview = root.item<RoundImageTextView>(R.id.iconPreview)
        preview.setBadge(if (engine.supportsImageShare() && settings.preferences.optBoolean("search_engine_show_image_badge", true)) R.drawable.hukori_tools_baseline_image_24 else null)
        val apply = root.item<View>(R.id.applyButton)
        var image: ManagedBitmap? = null
        var drawable: EditableIconDrawable? = null
        var saving = false
        page.disposals.add { preview.setImage(null); drawable = null; image?.close(); image = null }
        if (text != null) {
            settings.hide(page, R.id.loading, R.id.imageControls)
            root.item<View>(R.id.textInputLayout).isGone = false
            val field = root.item<TextInputEditText>(R.id.textInput)
            field.filters = arrayOf(android.text.InputFilter.LengthFilter(64))
            field.setText(text); preview.setText(text)
            field.doAfterTextChanged { if (page.active) { preview.setText(it.toString().trim()); apply.isEnabled = !it.isNullOrBlank() } }
            page.click(R.id.resetButton) { field.setText(text) }
            page.click(R.id.applyButton) { val result = field.text.toString().trim(); require(result.isNotEmpty()); textSaved(result); page.close() }
            return
        }
        apply.isEnabled = false
        val sliderIds = listOf(R.id.scaleSlider, R.id.roundSlider, R.id.horizontalSlider, R.id.verticalSlider)
        val labelIds = listOf(R.id.scaleValue, R.id.roundValue, R.id.horizontalValue, R.id.verticalValue)
        val sliders = sliderIds.map { root.item<Slider>(it) }
        fun update() {
            sliders.forEachIndexed { index, slider -> root.item<TextView>(labelIds[index]).text = "${slider.value.toInt()}%" }
            drawable?.apply { scale = sliders[0].value / 100; roundPercent = sliders[1].value / 100
                offsetX = sliders[2].value / 100; offsetY = sliders[3].value / 100; invalidateSelf() }
        }
        fun reset() { sliders.forEachIndexed { index, slider -> slider.value = if (index == 0) 100f else 0f }; update() }
        sliders.forEach { it.addOnChangeListener { _, _, _ -> if (page.active) update() } }
        page.click(R.id.resetButton) { reset() }; reset()
        page.launch {
            var loaded: ManagedBitmap? = host.worker.image("loadImage", JSONObject().put("imageId", requireNotNull(sourceId)))
            try {
                ensureActive()
                image = loaded; loaded = null
                drawable = EditableIconDrawable(requireNotNull(image).requireBitmap())
                preview.setImage(drawable); update(); root.item<View>(R.id.loading).isGone = true; apply.isEnabled = true
            } finally { loaded?.close() }
        }
        page.click(R.id.applyButton) {
            if (saving) return@click
            saving = true; apply.isEnabled = false
            try {
                val result = host.worker.call("editIcon", JSONObject().put("imageId", sourceId).put("scale", sliders[0].value / 100)
                    .put("round", sliders[1].value / 100).put("x", sliders[2].value / 100).put("y", sliders[3].value / 100))
                imageSaved(result); page.close()
            } finally { saving = false; if (page.active) apply.isEnabled = true }
        }
    }
}
