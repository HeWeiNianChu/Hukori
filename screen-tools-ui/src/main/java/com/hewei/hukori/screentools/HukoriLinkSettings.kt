package com.hewei.hukori.screentools

import android.text.InputFilter
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.TextView
import androidx.core.view.isGone
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.hewei.hukori.screentools.gesture.ui.RoundImageTextView
import com.hewei.hukori.screentools.link.*
import com.hewei.hukori.screentools.search.config.SearchEngine
import com.hewei.hukori.screentools.settings.ui.LinkSettingsForm
import com.hewei.hukori.screentools.ui.HukoriToolDialog
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject

/** GestureEVO's rule, extraction, exemption and template screens on the authenticated tool host. */
internal class HukoriLinkSettings(private val settings: HukoriToolSettings) {
    private val host get() = settings.host
    private val context get() = settings.context
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private fun <T : View> View.item(id: Int): T = findViewById(id)
    private fun config() = HukoriLinkConfig.read(settings.preferences)
    private fun command(action: String, kind: String = "rule") = JSONObject().put("action", action).put("kind", kind)
    private suspend fun mutate(input: JSONObject) = settings.mutate("linkSettings", input)

    private suspend fun labels(packages: List<String>): Map<String, JSONObject> {
        val names = packages.filter { it.isNotBlank() }.distinct()
        if (names.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, JSONObject>()
        for (chunk in names.chunked(128)) {
            val rows = host.worker.call("applications", JSONObject().put("kind", "labels").put("packages", JSONArray(chunk))).getJSONArray("items")
            repeat(rows.length()) { val item = rows.getJSONObject(it); result[item.getString("package")] = item }
        }
        return result
    }
    private fun observe(page: HukoriToolSettings.Page, render: suspend () -> Unit): () -> Unit {
        var pending: Job? = null
        val refresh: () -> Unit = {
            pending?.cancel()
            if (page.active) pending = page.launch { settings.refresh(); ensureActive(); render() }
        }
        val observer = host.observeTools("preferences", refresh)
        page.disposals.add { observer.close() }
        refresh()
        return refresh
    }
    private fun confirmDelete(page: HukoriToolSettings.Page, title: String, kind: String, ids: List<String>, after: () -> Unit) {
        if (ids.isEmpty()) return
        val dialog = HukoriToolDialog.confirm(context, host.overlays, "删除", title, "删除", "取消") {
            page.launch { mutate(command("delete", kind).put("ids", JSONArray(ids))); if (page.active) after() }
        }
        page.disposals.add { dialog.close() }
    }
    private fun switch(page: HukoriToolSettings.Page, view: CompoundButton, enabled: Boolean, id: String, kind: String) {
        view.setOnCheckedChangeListener(null)
        if (view.isChecked != enabled) view.isChecked = enabled
        view.setOnCheckedChangeListener { _, checked ->
            if (page.active) page.launch {
                try { mutate(command("toggle", kind).put("id", id).put("enabled", checked)) }
                catch (failure: Throwable) {
                    if (page.active) {
                        view.setOnCheckedChangeListener(null); view.isChecked = enabled
                        switch(page, view, enabled, id, kind)
                    }
                    throw failure
                }
            }
        }
    }
    fun show() {
        val page = settings.page(R.layout.hukori_tools_activity_link_rule_settings)
        val root = page.root
        val list = root.item<RecyclerView>(R.id.rulesRecyclerView)
        val search = root.item<TextInputEditText>(R.id.searchInput)
        list.layoutManager = LinearLayoutManager(context)
        var all = config().rules.sortedBy { it.priority }
        var shown = all
        var names = emptyMap<String, JSONObject>()
        var selecting = false
        var dragging = false
        var orderChanged = false
        val selected = LinkedHashSet<String>()
        lateinit var touch: ItemTouchHelper
        lateinit var refresh: () -> Unit
        lateinit var filter: () -> Unit
        fun selectionSummary() {
            root.item<View>(R.id.selectionToolbar).isGone = !selecting
            root.item<TextView>(R.id.selectionCount).text = "已选择 " + selected.size
            root.item<View>(R.id.deleteSelected).isEnabled = selected.isNotEmpty()
            root.item<View>(R.id.linkScrollView).setPadding(0, 0, 0, if (selecting) (96 * context.resources.displayMetrics.density).toInt() else 0)
        }
        val adapter = object : RecyclerView.Adapter<HukoriToolSettings.Holder>() {
            override fun onCreateViewHolder(parent: ViewGroup, type: Int) = HukoriToolSettings.Holder(settings.inflater.inflate(R.layout.hukori_tools_item_link_rule, parent, false))
            override fun getItemCount() = shown.size
            override fun onBindViewHolder(holder: HukoriToolSettings.Holder, position: Int) {
                val rule = shown[position]; val view = holder.itemView
                view.item<TextView>(R.id.ruleName).text = rule.name.ifBlank { rule.pattern }
                view.item<TextView>(R.id.ruleTarget).text = names[rule.targetPackage]?.optString("label") ?: rule.targetPackage.ifBlank { "解析后重新匹配" }
                view.item<TextView>(R.id.rulePattern).text = rule.pattern
                view.item<TextView>(R.id.ruleDetail).text = matchNames()[rule.matchType.ordinal] + " / 命中 " + rule.hitCount +
                    (if (rule.resolveShortLink) " / " + strategyNames()[rule.resolveStrategy.ordinal] else "")
                page.icons.bind(view.item(R.id.appIcon), SearchEngine().apply { name = rule.name; targetPackage = rule.targetPackage }, false)
                val enabled = view.item<CompoundButton>(R.id.enabledSwitch)
                enabled.isGone = selecting
                switch(page, enabled, rule.isEnabled, rule.id, "rule")
                val check = view.item<CompoundButton>(R.id.selectionCheck)
                check.isGone = !selecting; check.setOnCheckedChangeListener(null); check.isChecked = rule.id in selected
                fun toggle() {
                    if (!selected.add(rule.id)) selected.remove(rule.id)
                    check.isChecked = rule.id in selected; selectionSummary()
                }
                check.setOnClickListener { if (page.active) toggle() }
                view.setOnClickListener { if (page.active) { if (selecting) toggle() else editRule(rule) } }
                view.setOnLongClickListener {
                    if (page.active) {
                        selecting = true; selected.clear(); selected.add(rule.id); search.clearFocus()
                        view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                        filter()
                    }
                    true
                }
                view.item<View>(R.id.dragHandle).apply {
                    isGone = selecting || !search.text.isNullOrBlank()
                    setOnTouchListener { _, event ->
                        if (page.active && !selecting && search.text.isNullOrBlank() && event.actionMasked == MotionEvent.ACTION_DOWN) touch.startDrag(holder)
                        false
                    }
                    setOnClickListener {
                        page.launch {
                            val direction = settings.choose("移动规则", listOf("上移", "下移")) ?: return@launch
                            val from = all.indexOfFirst { it.id == rule.id }; val to = from + if (direction == 0) -1 else 1
                            if (from in all.indices && to in all.indices) {
                                val order = all.toMutableList().apply { add(to, removeAt(from)) }
                                mutate(command("order").put("ids", JSONArray(order.map { it.id }))); refresh()
                            }
                        }
                    }
                }
            }
            override fun onViewRecycled(holder: HukoriToolSettings.Holder) { page.icons.release(holder.itemView.item(R.id.appIcon)) }
        }
        list.adapter = adapter
        filter = {
            val query = search.text.toString().trim()
            shown = all.filter { query.isBlank() || it.name.contains(query, true) || it.pattern.contains(query, true) ||
                it.targetPackage.contains(query, true) || names[it.targetPackage]?.optString("label")?.contains(query, true) == true }
            selected.retainAll(shown.map { it.id }.toSet())
            adapter.notifyDataSetChanged()
            root.item<TextView>(R.id.rulesSummary).text = if (query.isBlank()) "共 " + all.size + " 条 / 已启用 " + all.count { it.isEnabled } else "找到 " + shown.size + " 条 / 共 " + all.size + " 条"
            root.item<TextView>(R.id.rulesEmptyView).apply {
                isGone = shown.isNotEmpty()
                text = if (query.isBlank()) "还没有链接规则，可添加规则或导入模板" else "没有匹配的规则"
            }
            selectionSummary()
        }
        page.back = { if (selecting) { selecting = false; selected.clear(); filter(); true } else false }
        page.click(R.id.closeSelection) { selecting = false; selected.clear(); filter() }
        page.click(R.id.selectAll) { selected.addAll(shown.map { it.id }); filter() }
        page.click(R.id.deleteSelected) {
            confirmDelete(page, "删除选中的 " + selected.size + " 条规则", "rule", selected.toList()) { selecting = false; selected.clear(); refresh() }
        }
        search.doAfterTextChanged { if (page.active) { selecting = false; selected.clear(); filter() } }
        touch = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun isLongPressDragEnabled() = false
            override fun getMovementFlags(rv: RecyclerView, holder: RecyclerView.ViewHolder) =
                if (page.active && !selecting && search.text.isNullOrBlank()) makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) else 0
            override fun onSelectedChanged(holder: RecyclerView.ViewHolder?, state: Int) {
                if (state == ItemTouchHelper.ACTION_STATE_DRAG) { dragging = true; orderChanged = false }
                super.onSelectedChanged(holder, state)
            }
            override fun onMove(rv: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
                val a = from.bindingAdapterPosition; val b = to.bindingAdapterPosition
                if (a !in all.indices || b !in all.indices) return false
                all = all.toMutableList().apply { add(b, removeAt(a)) }; shown = all
                orderChanged = true; adapter.notifyItemMoved(a, b); return true
            }
            override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit
            override fun clearView(rv: RecyclerView, holder: RecyclerView.ViewHolder) {
                super.clearView(rv, holder); dragging = false
                if (orderChanged && page.active) {
                    val ids = all.map { it.id }; orderChanged = false
                    page.launch { mutate(command("order").put("ids", JSONArray(ids))); refresh() }
                } else if (page.active) refresh()
            }
        }).also { it.attachToRecyclerView(list) }
        page.disposals.add { touch.attachToRecyclerView(null); list.adapter = null }
        settings.bindSwitch(page, R.id.radarSwitch, "key_screen_content_link_radar")
        settings.bindSwitch(page, R.id.smallWindowSwitch, "key_link_open_in_small_window")
        page.click(R.id.addRuleRow) { editRule(null) }
        page.click(R.id.templatesRow) { templates() }
        page.click(R.id.exemptsRow) { exemptions() }
        page.click(R.id.extractsRow) { extracts() }
        page.click(R.id.exportRow) { settings.refresh(); settings.copy(HukoriLinkConfig.encode(config())) }
        page.click(R.id.importRow) {
            settings.text("导入链接配置", hint = "粘贴链接配置 JSON") { raw ->
                val incoming = HukoriLinkConfig.decode(raw)
                mutate(command("import").put("value", HukoriLinkConfig.encode(incoming)))
                host.notice("链接配置已合并"); refresh()
            }
        }
        refresh = observe(page) {
            if (!dragging) {
                all = config().rules.sortedBy { it.priority }
                names = labels(all.map { it.targetPackage })
                currentCoroutineContext().ensureActive()
                if (!dragging) filter()
            }
        }
        filter()
    }
    private fun matchNames() = listOf("包含", "正则表达式", "完全匹配")
    private fun strategyNames() = listOf("不解析", "解析后直接打开", "解析后重新匹配")

    private fun editRule(original: LinkDispatchRule?) {
        val page = settings.page(R.layout.hukori_tools_bottom_sheet_edit_link_rule, sheet = true)
        val root = page.root
        val base = original ?: LinkDispatchRule()
        var target = base.targetPackage
        var type = base.matchType
        var strategy = base.resolveStrategy
        var saving = false
        root.item<TextView>(R.id.title).text = if (original == null) "添加链接规则" else "编辑链接规则"
        fun field(id: Int, text: String, limit: Int) = root.item<TextInputEditText>(id).apply {
            filters = arrayOf(InputFilter.LengthFilter(limit)); setText(text)
        }
        val name = field(R.id.nameInput, base.name, 256)
        val pattern = field(R.id.patternInput, base.pattern, 4096)
        val template = field(R.id.templateInput, base.template.orEmpty(), 8192)
        val resolve = root.item<CompoundButton>(R.id.resolveShortSwitch).apply { isChecked = base.resolveShortLink || strategy != LinkResolveStrategy.NONE }
        val enabled = root.item<CompoundButton>(R.id.enabledSwitch).apply { isChecked = base.isEnabled }
        val exclude = root.item<CompoundButton>(R.id.excludeRecentsSwitch).apply { isChecked = base.excludeFromRecents }
        fun update() {
            root.item<TextView>(R.id.targetAppValue).text = target.ifBlank { "未设置" }
            root.item<TextView>(R.id.matchTypeInput).text = matchNames()[type.ordinal]
            root.item<TextView>(R.id.resolveStrategyInput).text = strategyNames()[strategy.ordinal]
            root.item<View>(R.id.resolveStrategyLayout).isGone = !resolve.isChecked
        }
        resolve.setOnCheckedChangeListener { _, _ -> if (page.active) update() }
        // Use the same host for dropdowns; framework popup windows would create an unauthenticated token.
        listOf(R.id.matchTypeLayout to R.id.matchTypeInput, R.id.resolveStrategyLayout to R.id.resolveStrategyInput).forEach { (layout, input) ->
            root.item<TextInputLayout>(layout).apply {
                val icon = endIconDrawable
                endIconMode = TextInputLayout.END_ICON_CUSTOM; endIconDrawable = icon
                setEndIconOnClickListener { if (page.active) root.item<View>(input).performClick() }
            }
            root.item<View>(input).isFocusable = false
        }
        page.click(R.id.matchTypeInput) { settings.choose("匹配方式", matchNames())?.let { type = LinkMatchType.entries[it]; update() } }
        page.click(R.id.resolveStrategyInput) { settings.choose("短链解析", strategyNames())?.let { strategy = LinkResolveStrategy.entries[it]; update() } }
        page.click(R.id.targetAppRow) {
            if (target.isNotBlank()) when (settings.choose("目标应用", listOf("选择应用", "清除目标"))) {
                null -> return@click
                1 -> { target = ""; update(); return@click }
            }
            settings.pickApplication { chosen -> if (page.active) { target = chosen.getString("package"); update() } }
        }
        root.item<View>(R.id.deleteButton).isGone = original == null
        page.click(R.id.deleteButton) { original?.let { confirmDelete(page, it.name.ifBlank { it.pattern }, "rule", listOf(it.id)) { page.close() } } }
        page.click(R.id.saveButton) {
            if (saving) return@click
            val expression = pattern.text.toString().trim()
            val patternLayout = root.item<TextInputLayout>(R.id.patternLayout)
            try {
                require(expression.isNotEmpty()) { "请输入匹配规则" }
                if (type == LinkMatchType.REGEX) Regex(expression, RegexOption.IGNORE_CASE)
                patternLayout.error = null
            } catch (error: IllegalArgumentException) { patternLayout.error = error.message; pattern.requestFocus(); return@click }
            require(target.isNotBlank() || resolve.isChecked && strategy == LinkResolveStrategy.REDISPATCH) { "请选择目标应用，或使用解析后重新匹配" }
            val value = base.copy(name = name.text.toString().trim(), pattern = expression, targetPackage = target,
                component = base.component?.takeIf { target == base.targetPackage }, matchType = type,
                template = template.text.toString().trim().takeIf { it.isNotEmpty() }, resolveShortLink = resolve.isChecked,
                resolveStrategy = if (resolve.isChecked) strategy else LinkResolveStrategy.NONE,
                isEnabled = enabled.isChecked, excludeFromRecents = exclude.isChecked)
            saving = true
            try {
                mutate(command("save").put("value", json.encodeToString(value)).apply { original?.let { put("expected", json.encodeToString(it)) } })
                page.close()
            } finally { saving = false }
        }
        update()
    }

    private fun extracts() {
        val page = settings.page(R.layout.hukori_tools_bottom_sheet_link_extracts, sheet = true)
        val list = page.root.item<RecyclerView>(R.id.recyclerView)
        var items = config().extracts
        lateinit var refresh: () -> Unit
        val adapter = object : RecyclerView.Adapter<HukoriToolSettings.Holder>() {
            override fun onCreateViewHolder(parent: ViewGroup, type: Int) = HukoriToolSettings.Holder(settings.inflater.inflate(R.layout.hukori_tools_item_link_extract, parent, false))
            override fun getItemCount() = items.size
            override fun onBindViewHolder(holder: HukoriToolSettings.Holder, position: Int) {
                val value = items[position]; val view = holder.itemView
                view.item<TextView>(R.id.nameText).text = value.name + if (value.isBuiltin) " / 内置" else ""
                view.item<TextView>(R.id.patternText).text = value.pattern
                switch(page, view.item(R.id.enabledSwitch), value.isEnabled, value.id, "extract")
                view.item<View>(R.id.deleteButton).apply {
                    visibility = if (value.isBuiltin) View.INVISIBLE else View.VISIBLE
                    setOnClickListener { if (page.active && !value.isBuiltin) confirmDelete(page, value.name, "extract", listOf(value.id), refresh) }
                }
                view.setOnClickListener { if (page.active) editExtract(value) }
            }
        }
        list.layoutManager = LinearLayoutManager(context); list.adapter = adapter
        page.disposals.add { list.adapter = null }
        page.click(R.id.addButton) { editExtract(null) }
        refresh = observe(page) { items = config().extracts; adapter.notifyDataSetChanged(); page.root.item<View>(R.id.emptyView).isGone = items.isNotEmpty() }
    }
    private fun editExtract(original: LinkExtractPattern?) {
        val form = LinkSettingsForm(context)
        val name = form.field(R.string.hukori_tools_link_extract_name_hint, original?.name.orEmpty())
        val pattern = form.field(R.string.hukori_tools_link_extract_pattern_hint, original?.pattern.orEmpty(), multiline = true)
        name.editText!!.filters = arrayOf(InputFilter.LengthFilter(256)); pattern.editText!!.filters = arrayOf(InputFilter.LengthFilter(4096))
        settings.form(if (original == null) "添加提取规则" else "编辑提取规则", form) { page ->
            val expression = pattern.editText!!.text.toString().trim()
            try { require(expression.isNotBlank()) { "请输入提取规则" }; Regex(expression); pattern.error = null }
            catch (error: IllegalArgumentException) { pattern.error = error.message; pattern.editText!!.requestFocus(); return@form }
            val value = (original ?: LinkExtractPattern()).copy(name = name.editText!!.text.toString().trim().ifBlank { expression.take(24) }, pattern = expression)
            mutate(command("save", "extract").put("value", json.encodeToString(value)).apply { original?.let { put("expected", json.encodeToString(it)) } })
            page.close()
        }
    }
    private fun exemptions() {
        val page = settings.page(R.layout.hukori_tools_bottom_sheet_link_exempts, sheet = true)
        val list = page.root.item<RecyclerView>(R.id.recyclerView)
        var items = config().exempts
        var names = emptyMap<String, JSONObject>()
        lateinit var refresh: () -> Unit
        val adapter = object : RecyclerView.Adapter<HukoriToolSettings.Holder>() {
            override fun onCreateViewHolder(parent: ViewGroup, type: Int) = HukoriToolSettings.Holder(settings.inflater.inflate(R.layout.hukori_tools_item_link_exempt, parent, false))
            override fun getItemCount() = items.size
            override fun onBindViewHolder(holder: HukoriToolSettings.Holder, position: Int) {
                val value = items[position]; val view = holder.itemView
                view.item<TextView>(R.id.domainText).text = value.domain
                view.item<TextView>(R.id.sourceText).text = if (value.sourcePackage.isBlank()) "所有来源应用" else names[value.sourcePackage]?.optString("label") ?: value.sourcePackage
                switch(page, view.item(R.id.enabledSwitch), value.isEnabled, value.id, "exempt")
                view.item<View>(R.id.deleteButton).setOnClickListener { if (page.active) confirmDelete(page, value.domain, "exempt", listOf(value.id), refresh) }
                view.setOnClickListener { if (page.active) editExempt(value) }
            }
        }
        list.layoutManager = LinearLayoutManager(context); list.adapter = adapter
        page.disposals.add { list.adapter = null }
        page.click(R.id.addButton) { editExempt(null) }
        refresh = observe(page) {
            items = config().exempts; names = labels(items.map { it.sourcePackage })
            currentCoroutineContext().ensureActive()
            adapter.notifyDataSetChanged(); page.root.item<View>(R.id.emptyView).isGone = items.isNotEmpty()
        }
    }
    private fun editExempt(original: LinkExemptDomain?) {
        val form = LinkSettingsForm(context)
        val field = form.field(R.string.hukori_tools_link_rule_exempt_domain_hint, original?.domain.orEmpty())
        field.editText!!.filters = arrayOf(InputFilter.LengthFilter(512))
        settings.form(if (original == null) "添加豁免域名" else "编辑豁免域名", form) { page ->
            val domain = try { HukoriLinkConfig.normalizeDomain(field.editText!!.text.toString()) }
            catch (error: IllegalArgumentException) { field.error = error.message; field.editText!!.requestFocus(); return@form }
            field.error = null
            val value = (original ?: LinkExemptDomain()).copy(domain = domain)
            mutate(command("save", "exempt").put("value", json.encodeToString(value)).apply { original?.let { put("expected", json.encodeToString(it)) } })
            page.close()
        }
    }
    private fun templates() {
        val page = settings.page(R.layout.hukori_tools_bottom_sheet_import_selection, sheet = true)
        val root = page.root
        root.item<TextView>(R.id.title).text = "导入链接模板"
        root.item<TextView>(R.id.description).text = "选择需要的规则；默认选择已安装且尚未添加的应用模板"
        val list = root.item<RecyclerView>(R.id.recyclerView)
        list.layoutManager = LinearLayoutManager(context)
        val status = root.item<TextView>(R.id.emptyView)
        val save = root.item<TextView>(R.id.importButton)
        val all = root.item<TextView>(R.id.selectAllButton)
        save.isEnabled = false; all.isEnabled = false
        status.text = "正在读取模板"; status.isGone = false
        page.launch {
          try {
            val offers = withContext(host.worker.io) { LinkGoRuleConverter.loadBuiltin(context) }
            require(offers.isNotEmpty()) { "没有可读取的链接模板" }
            require(offers.size <= 512) { "模板数量超过预算" }
            val installed = labels(offers.map { it.targetPackage })
            settings.refresh()
            val existing = config().rules.map { it.pattern }.toSet()
            val selected = offers.indices.filterTo(LinkedHashSet()) { offers[it].pattern !in existing && installed[offers[it].targetPackage]?.optBoolean("installed") == true }
            var saving = false
            fun summary() {
                root.item<TextView>(R.id.selectionSummary).text = "已选择 " + selected.size
                save.isEnabled = selected.isNotEmpty() && !saving
                all.text = if (selected.size == offers.size) "取消全选" else "全选"
            }
            val adapter = object : RecyclerView.Adapter<HukoriToolSettings.Holder>() {
                override fun onCreateViewHolder(parent: ViewGroup, type: Int) = HukoriToolSettings.Holder(settings.inflater.inflate(R.layout.hukori_tools_item_import_selection, parent, false))
                override fun getItemCount() = offers.size
                override fun onBindViewHolder(holder: HukoriToolSettings.Holder, position: Int) {
                    val rule = offers[position]; val view = holder.itemView
                    view.item<TextView>(R.id.itemTitle).text = rule.name.ifBlank { rule.pattern }
                    view.item<TextView>(R.id.itemSubtitle).text = rule.pattern
                    view.item<TextView>(R.id.itemStatus).apply {
                        text = when {
                            rule.pattern in existing -> "已存在"
                            installed[rule.targetPackage]?.optBoolean("installed") != true -> "未安装目标应用"
                            else -> ""
                        }
                        isGone = text.isEmpty()
                    }
                    page.icons.bind(view.item(R.id.appIcon), SearchEngine().apply { name = rule.name; targetPackage = rule.targetPackage }, false)
                    val checked = view.item<CompoundButton>(R.id.selectedCheck)
                    checked.setOnCheckedChangeListener(null); checked.isChecked = position in selected
                    fun toggle() {
                        if (!page.active || saving) return
                        if (!selected.add(position)) selected.remove(position)
                        checked.isChecked = position in selected; view.isActivated = checked.isChecked; summary()
                    }
                    view.isActivated = checked.isChecked
                    view.setOnClickListener { toggle() }; checked.setOnClickListener { toggle() }
                }
                override fun onViewRecycled(holder: HukoriToolSettings.Holder) { page.icons.release(holder.itemView.item(R.id.appIcon)) }
            }
            list.adapter = adapter; page.disposals.add { list.adapter = null }
            all.isEnabled = true; status.isGone = true
            all.setOnClickListener {
                if (page.active && !saving) {
                    if (selected.size == offers.size) selected.clear() else selected.addAll(offers.indices)
                    adapter.notifyDataSetChanged(); summary()
                }
            }
            page.click(R.id.importButton) {
                if (saving || selected.isEmpty()) return@click
                saving = true; summary()
                try {
                    val incoming = LinkConfigBackup(rules = selected.map { offers[it] })
                    mutate(command("import").put("value", HukoriLinkConfig.encode(incoming)))
                    host.notice("所选模板已合并"); page.close()
                } finally { saving = false; if (page.active) summary() }
            }
            summary()
          } catch (cancelled: CancellationException) { throw cancelled }
          catch (error: Throwable) {
              if (page.active) { status.text = error.message ?: "无法读取模板"; status.isGone = false }
              throw error
          }
        }
    }
}
