package com.hewei.hukori.model

import kotlinx.serialization.json.*

/** App events use the normal trigger envelope and keep stable identities independently of their labels. */
object ApplicationTriggers {
    const val MIN_RUNTIME_VERSION = 13
    const val PRIVACY = "system.app.privacy"
    const val ACTIVITY = "system.app.activity"
    const val VISIBILITY = "system.app.visibility"
    const val PROCESS = "system.app.process"
    const val NOTIFICATION = "system.app.notification"
    const val TASK = "system.app.task_removed"
    const val PACKAGE = "system.app.package"
    const val RUNNING = "system.app.running"
    const val AUDIO_FOCUS = "system.app.audio_focus"
    const val PLAYBACK = "system.app.playback"
    const val WINDOW_FOCUS = "system.app.window_focus"
    val ids = linkedSetOf(PRIVACY, ACTIVITY, VISIBILITY, PROCESS, NOTIFICATION, TASK, PACKAGE, RUNNING, AUDIO_FOCUS, PLAYBACK, WINDOW_FOCUS)
    val displayProviders = setOf(ACTIVITY, VISIBILITY, WINDOW_FOCUS)
    val displays = linkedMapOf("MAIN" to "主屏", "ALL" to "全部显示器")
    val removalReasons = linkedMapOf("ANY" to "任意原因", "USER" to "用户操作", "APP" to "应用撤销", "SYSTEM" to "系统移除")
    private data class Entry(val id: String, val title: String, val description: String, val icon: String, val words: List<String>)
    private val entries = listOf(
        Entry(PRIVACY, "应用隐私使用", "应用开始或结束使用定位、相机、麦克风时触发", "PrivacyTip", listOf("开始监控", "结束监控", "定位", "相机", "摄像头", "录音", "麦克风")),
        Entry(ACTIVITY, "Activity 生命周期", "Activity 进入或恢复前台、停止、销毁时触发", "Apps", listOf("Activity启动", "Activity停止", "Activity销毁", "Acivity停止", "Acivity销毁", "页面启动", "恢复前台")),
        Entry(VISIBILITY, "应用前后台变化", "应用出现可见页面或全部页面不再可见时触发，包含分屏及画中画", "Visibility", listOf("应用回到后台", "应用进入前台", "应用前台", "应用后台")),
        Entry(PROCESS, "进程状态变化", "应用进程成功启动或退出时触发，可指定进程名称", "Memory", listOf("进程启动", "进程停止", "进程退出", "子进程")),
        Entry(NOTIFICATION, "通知变化", "通知新增、更新或移除时触发，可筛选应用及通知内容", "Notifications", listOf("有新通知", "通知被移除", "通知更新", "收到通知", "通知删除")),
        Entry(TASK, "最近任务被移除", "任务被用户、应用或系统从最近任务列表移除时触发", "RecentActors", listOf("任务被移除", "划掉任务", "最近任务")),
        Entry(PACKAGE, "应用安装变化", "应用安装、卸载或更新成功时触发", "InstallMobile", listOf("应用安装", "应用卸载", "应用更新", "覆盖安装")),
        Entry(RUNNING, "应用运行状态变化", "应用首个进程启动或最后一个进程退出时触发", "PlayArrow", listOf("应用冷启动", "应用停止运行", "应用开始运行")),
        Entry(AUDIO_FOCUS, "应用音频焦点变化", "系统授予、收回或释放音频焦点时触发，包含暂时失去及降低音量", "VolumeUp", listOf("应用获取音频焦点", "应用获得音频焦点", "应用失去音频焦点", "音频焦点发生变化")),
        Entry(PLAYBACK, "应用播放状态变化", "应用开始播放或全部播放器停止、暂停时触发", "MusicNote", listOf("开始播放", "停止播放", "播放状态", "暂停播放")),
        Entry(WINDOW_FOCUS, "应用窗口焦点变化", "应用获得或失去窗口焦点时触发", "CenterFocusStrong", listOf("应用获取窗口焦点", "应用获得窗口焦点", "应用失去窗口焦点", "窗口焦点")),
    )
    fun events(provider: String): Map<String, String> = when (provider) {
        PRIVACY -> linkedMapOf("STARTED" to "开始使用", "STOPPED" to "结束使用")
        ACTIVITY -> linkedMapOf("RESUMED" to "启动（进入 / 恢复前台）", "STOPPED" to "停止", "DESTROYED" to "销毁")
        VISIBILITY -> linkedMapOf("FOREGROUND" to "进入前台", "BACKGROUND" to "回到后台")
        PROCESS -> linkedMapOf("STARTED" to "进程启动", "STOPPED" to "进程停止")
        NOTIFICATION -> linkedMapOf("POSTED" to "新通知", "UPDATED" to "通知更新", "REMOVED" to "通知移除")
        TASK -> linkedMapOf("REMOVED" to "任务被移除")
        PACKAGE -> linkedMapOf("INSTALLED" to "安装", "UNINSTALLED" to "卸载", "UPDATED" to "更新")
        RUNNING -> linkedMapOf("STARTED" to "冷启动", "STOPPED" to "停止运行")
        AUDIO_FOCUS, WINDOW_FOCUS -> linkedMapOf("GAIN" to "获得焦点", "LOSS" to "失去焦点")
        PLAYBACK -> linkedMapOf("PLAYING" to "开始播放", "STOPPED" to "停止播放")
        else -> emptyMap()
    }
    val definitions by lazy { entries.map { e -> CapabilityDefinition(
        id = "builtin.trigger.${e.id.removePrefix("system.")}", kind = CapabilityKind.TRIGGER, name = e.title,
        description = e.description, category = "应用事件", keywords = e.words, icon = "material:${e.icon}",
        trigger = TriggerSpec(provider = e.id), script = null, createdAt = 0,
        outputs = "event.values：packageName、event；event.userId 为用户。" + when(e.id) {
            ACTIVITY -> " componentName、taskId、displayId、activityIntentUri。"
            VISIBILITY -> " displayScopes、visibleActivityCount。"
            PROCESS, RUNNING -> " processName、pid、uid、startSequence、packages。"
            NOTIFICATION -> " key、notificationId、tag、channelId、title、text、oldNotification、newNotification、reason、reasonGroup。"
            TASK -> " taskId。"
            PACKAGE -> " oldVersionCode、versionCode（无法取得时为 null）。"
            AUDIO_FOCUS -> " clientId、focusChange、oldFocusChange、reason（含主动释放与进程退出）。"
            PLAYBACK -> " activePlayers。"
            PRIVACY -> " uid、operation（LOCATION / CAMERA / MICROPHONE）、event（STARTED / STOPPED）。"
            WINDOW_FOCUS -> " displayId、oldPackageName、newPackageName。"
            else -> ""
        }) } }
    fun title(provider: String) = entries.firstOrNull { it.id == provider }?.title ?: "应用事件"
    fun text(spec: TriggerSpec, key: String, default: String = "") = StateTriggers.text(spec, key, default)
    fun strings(spec: TriggerSpec, key: String): Set<String> = (spec.configuration[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet().orEmpty()
    fun selectedEvents(spec: TriggerSpec) = if ("events" in spec.configuration) strings(spec, "events") else events(spec.provider).keys
    private val packagePattern = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*")
    private val regexCache = object : LinkedHashMap<String, Regex>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex>?) = size > 128
    }
    private fun regex(pattern: String) = synchronized(regexCache) { regexCache.getOrPut(pattern) { Regex(pattern) } }
    fun validate(spec: TriggerSpec, template: Boolean = false) {
        require(spec.provider in ids)
        val allowed = setOf("events", "apps", ApplicationTargetSelection.SET_IDS) + (if(spec.provider in displayProviders) setOf("display") else emptySet()) + when(spec.provider) {
            PRIVACY -> setOf("operations")
            ACTIVITY -> setOf("component")
            PROCESS -> setOf("processName", "processMode")
            NOTIFICATION -> setOf("title", "text", "textMode", "notificationId", "tag", "channelId", "reason")
            else -> emptySet()
        }
        fun placeholder(v: JsonElement) = template && v is JsonPrimitive && v.isString && v.content.startsWith("{{") && v.content.endsWith("}}")
        require(spec.configuration.keys.all { it in allowed }) { "未知应用触发器参数" }
        ApplicationTargetSelection.validate(spec, template)
        spec.configuration.filterKeys { it != ApplicationTargetSelection.SET_IDS }.forEach { (key, value) ->
            if (!placeholder(value)) when(key) {
                "events", "apps", "operations" -> {
                    require(value is JsonArray && value.size <= 128 && value.all { it is JsonPrimitive && it.isString && it.content.length in 1..(if (key == "apps") ApplicationReference.MAX_LENGTH else 256) }) { "${key} 必须为文本列表" }
                    val values = strings(spec, key)
                    require(values.size == value.size) { "列表含有重复项" }
                    if (key == "events") require(values.isNotEmpty() && values.all { it in events(spec.provider) }) { "至少选择一种有效事件" }
                    else if (key == "operations") require(values.isNotEmpty() && values.all { it in PrivacyUsage.operations }) { "至少选择一种监控项目" }
                    else require(values.all { packagePattern.matches(it) || ApplicationReference.validApplication(it) }) { "请输入有效包名" }
                }
                else -> require(value is JsonPrimitive && value.isString && value.content.length <= 1024) { "参数格式不正确：$key" }
            }
        }
        fun checkChoice(key: String, default: String, choices: Set<String>) {
            if (!placeholder(spec.configuration[key] ?: JsonNull)) require(text(spec,key,default) in choices) { "请选择有效选项：$key" }
        }
        if (spec.provider in displayProviders) checkChoice("display", "MAIN", displays.keys)
        if (spec.provider == PROCESS) checkChoice("processMode", "EXACT", setOf("EXACT", "REGEX"))
        if (spec.provider == NOTIFICATION) {
            checkChoice("textMode", "CONTAINS", setOf("CONTAINS", "REGEX")); checkChoice("reason", "ANY", removalReasons.keys)
            val id = text(spec,"notificationId")
            if (id.isNotBlank() && !placeholder(JsonPrimitive(id))) require(id.toIntOrNull() != null) { "通知 ID 应为整数" }
        }
        val regexFields = when {
            spec.provider == PROCESS && text(spec,"processMode","EXACT") == "REGEX" -> listOf("processName")
            spec.provider == NOTIFICATION && text(spec,"textMode","CONTAINS") == "REGEX" -> listOf("title", "text")
            else -> emptyList()
        }
        regexFields.forEach { key -> val pattern=text(spec,key); if(pattern.isNotEmpty() && !placeholder(JsonPrimitive(pattern))) require(runCatching { regex(pattern) }.isSuccess) { "正则表达式无效：$key" } }
    }
    fun summary(spec: TriggerSpec): String = buildList {
        add(selectedEvents(spec).joinToString("、") { events(spec.provider)[it] ?: it })
        add(ApplicationTargetSelection.summary(spec))
        if(spec.provider == PRIVACY) add(PrivacyUsage.selected(spec).joinToString("、") { PrivacyUsage.operations[it].orEmpty() })
        if(spec.provider in displayProviders) add(displays[text(spec,"display","MAIN")].orEmpty())
        listOf("component", "processName", "title", "text", "notificationId", "tag", "channelId").forEach { text(spec,it).takeIf(String::isNotBlank)?.let(::add) }
        if(spec.provider == NOTIFICATION && text(spec,"reason","ANY") != "ANY") add(removalReasons[text(spec,"reason")].orEmpty())
    }.joinToString(" / ")
    fun matches(spec: TriggerSpec, event: TriggerEvent, applicationMatch: Boolean? = null): Boolean {
        if(spec.provider != event.provider) return false
        fun value(key: String) = (event.values[key] as? JsonPrimitive)?.contentOrNull
        val kind = value("event") ?: return false
        if(spec.provider == PRIVACY && value("operation") !in PrivacyUsage.selected(spec)) return false
        if(kind !in selectedEvents(spec) || kind !in events(spec.provider)) return false
        val apps = strings(spec,"apps")
        val owners = ((event.values["packages"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty() + listOfNotNull(value("packageName"))).filter(String::isNotBlank)
        if(owners.isEmpty() || !(applicationMatch ?: (ApplicationTargetSelection.from(spec).setIds.isEmpty() && (apps.isEmpty() || apps.any { it in owners })))) return false
        if(spec.provider in displayProviders) {
            val display=text(spec,"display","MAIN")
            if(spec.provider == VISIBILITY) {
                if((event.values["displayScopes"] as? JsonArray)?.contains(JsonPrimitive(display)) != true) return false
            } else if(display == "MAIN" && (event.values["displayId"] as? JsonPrimitive)?.intOrNull != 0) return false
        }
        fun exact(key: String) = text(spec,key).let { it.isBlank() || value(key) == it }
        return when(spec.provider) {
            ACTIVITY -> text(spec,"component").let { it.isBlank() || it == value("componentName") || it == value("activityClass") }
            PROCESS -> text(spec,"processName").let { it.isBlank() || value("processName")?.let { actual -> if(text(spec,"processMode","EXACT") == "REGEX") runCatching { regex(it).matches(actual) }.getOrDefault(false) else it == actual } == true }
            NOTIFICATION -> {
                if(event.truncated && listOf("title","text","tag","channelId").any { text(spec,it).isNotBlank() }) return false
                exact("notificationId") && exact("tag") && exact("channelId") &&
                    (text(spec,"reason","ANY") == "ANY" || kind == "REMOVED" && text(spec,"reason") == value("reasonGroup")) &&
                    listOf("title", "text").all { key -> text(spec,key).let { wanted -> wanted.isEmpty() || value(key)?.let { actual ->
                        if(text(spec,"textMode","CONTAINS") == "REGEX") runCatching { regex(wanted).containsMatchIn(actual) }.getOrDefault(false) else actual.contains(wanted)
                    } == true } }
            }
            else -> true
        }
    }
}
