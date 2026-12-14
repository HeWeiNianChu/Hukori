package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import java.util.UUID

private object BuiltinNodeIndex {
    val triggersByProvider: Map<String, CapabilityDefinition> by lazy {
        (BuiltinCapabilities.definitions + LegacyScreenCapabilities.definitions)
            .filter { it.kind == CapabilityKind.TRIGGER && it.trigger != null }
            .associateBy { it.trigger!!.provider }
    }
    val scriptsByKindAndProvider: Map<Pair<CapabilityKind, String>, CapabilityDefinition> by lazy {
        (BuiltinCapabilities.definitions + LegacyScreenCapabilities.definitions)
            .filter { it.kind != CapabilityKind.TRIGGER && it.script != null && it.script.provider.isNotBlank() }
            .associateBy { it.kind to it.script!!.provider }
    }
    val scriptsByProvider: Map<String, CapabilityDefinition> by lazy {
        (BuiltinCapabilities.definitions + LegacyScreenCapabilities.definitions)
            .filter { it.kind != CapabilityKind.TRIGGER && it.script != null && it.script.provider.isNotBlank() }
            .associateBy { it.script!!.provider }
    }
}

private fun JsonElement?.scalarText(): String = when {
    this == null || this == JsonNull -> ""
    this is JsonPrimitive -> contentOrNull.orEmpty().trim()
    else -> toString().trim()
}

private fun Map<String, JsonElement>.str(key: String, default: String = ""): String =
    this[key].scalarText().ifBlank { default }

private fun opLabel(value: String): String = when (value) {
    "ENABLE" -> "开启"
    "DISABLE" -> "关闭"
    "TOGGLE" -> "切换"
    "SET" -> "设为"
    "INCREASE" -> "提高"
    "DECREASE" -> "降低"
    else -> value
}

private fun stateLabel(value: String): String = when (value) {
    "ON", "ENABLED", "ACTIVE" -> "开启"
    "OFF", "DISABLED" -> "关闭"
    else -> value
}

private fun cmpLabel(value: String): String = when (value) {
    "GT" -> ">"
    "GE" -> ">="
    "EQ" -> "="
    "NE" -> "!="
    "LE" -> "<="
    "LT" -> "<"
    else -> value
}

private fun streamLabel(value: String): String = when (value) {
    "MUSIC" -> "媒体"
    "RING" -> "铃声"
    "NOTIFICATION" -> "通知"
    "ALARM" -> "闹钟"
    "VOICE_CALL" -> "通话"
    "SYSTEM" -> "系统"
    "FOLLOW_SYSTEM" -> "跟随系统"
    else -> value
}

private fun summarizeTargets(vals: Map<String, JsonElement>, pkgKey: String = "packages", setKey: String = "applicationSetIds"): String {
    val pkgs = vals.str(pkgKey).lines().map(String::trim).filter(String::isNotEmpty)
    val sets = vals.str(setKey).lines().map(String::trim).filter(String::isNotEmpty)
    return buildList {
        when (pkgs.size) {
            0 -> Unit
            1 -> add(pkgs.single())
            else -> add("${pkgs.first()} 等 ${pkgs.size} 个应用")
        }
        if (sets.isNotEmpty()) add("${sets.size} 个应用集")
    }.joinToString(" / ")
}

private fun summarizeEffectiveNode(effective: ScriptNode, definition: CapabilityDefinition?): String {
    val provider = effective.provider
    val vals = effective.configuration + effective.boundParameters
    if (provider.isEmpty()) {
        return effective.source.lines().firstOrNull { it.isNotBlank() }?.trim()?.take(80).orEmpty()
    }
    return runCatching {
        when {
            provider == ToastCapability.SHOW -> {
                val cfg = ToastCapability.parse(effective)
                buildList {
                    add(cfg.message.trim().take(60).ifBlank { "未填写文本" })
                    if (cfg.duration == "LONG") add("长吐司")
                    if (cfg.source == "APP") add("软件吐司")
                }.joinToString(" / ")
            }
            provider == ApplicationActions.DELAY -> {
                val duration = vals.str("duration", "1")
                val unit = ApplicationActions.units[vals.str("unit", "SECONDS")] ?: "秒"
                val wakeup = if (vals.str("mode") == "WAKEUP") " / 唤醒" else ""
                "$duration $unit$wakeup"
            }
            provider in ApplicationActions.targeted -> summarizeTargets(vals).ifBlank { "未选择应用" }
            provider == ApplicationActions.FINISH_ACTIVITY -> listOf(vals.str("packageName"), vals.str("activityClass")).filter(String::isNotBlank).joinToString(" / ").ifBlank { "未指定 Activity" }
            provider == ApplicationActions.CLEAR_BACKGROUND -> {
                val excluded = summarizeTargets(vals, "excludedPackages", "excludedApplicationSetIds")
                if (excluded.isBlank()) "清理全部后台" else "排除 $excluded"
            }
            provider in ApplicationActions.switching -> ""
            provider in NotificationSpecs.publishers -> {
                val spec = NotificationSpecs.parse(effective)
                buildList {
                    spec.title.trim().takeIf(String::isNotBlank)?.let { add(it.take(40)) }
                    spec.text.trim().takeIf(String::isNotBlank)?.let { add(it.take(50)) }
                    if (spec.buttons.isNotEmpty()) add("${spec.buttons.size} 个按钮")
                }.joinToString(" / ").ifBlank { "未填写标题" }
            }
            provider in DialogCapabilities.providers -> {
                val spec = DialogCapabilities.parse(effective)
                buildList {
                    spec.title.trim().takeIf(String::isNotBlank)?.let { add(it.take(40)) }
                        ?: spec.message.trim().takeIf(String::isNotBlank)?.let { add(it.take(40)) }
                    if (spec.items.isNotEmpty()) add("${spec.items.size} 个选项")
                    if (spec.fields.isNotEmpty()) add("${spec.fields.size} 个字段")
                    if (spec.buttons.isNotEmpty() && spec.items.isEmpty() && spec.fields.isEmpty()) add("${spec.buttons.size} 个按钮")
                }.joinToString(" / ").ifBlank { "未配置内容" }
            }
            provider == HukoriNetworkActions.HTTP -> {
                val batch = HukoriNetworkActions.http(effective)
                if (batch.requests.size == 1) {
                    val req = batch.requests.single()
                    "${req.method} ${req.url.trim().take(50).ifBlank { "未填写地址" }}"
                } else {
                    "${batch.requests.size} 个请求"
                }
            }
            provider == HukoriNetworkActions.DOWNLOAD -> {
                val dl = HukoriNetworkActions.download(effective)
                listOf(dl.operation.label, dl.request.url.trim().take(50).ifBlank { dl.taskId.take(24) }, dl.destination.fileName.trim().take(30))
                    .filter(String::isNotBlank).joinToString(" / ")
            }
            provider in FlowCapabilities.providers -> FlowCapabilities.summary(effective)
            ExecutionDomains.providerOf(effective) in ExecutionDomains.providers -> ExecutionDomains.summary(effective)
            provider == ControlCapabilities.STOP -> when (ControlCapabilities.stopScope(effective)) {
                StopScope.CURRENT -> "停止当前链"
                StopScope.PARENT -> "停止父链"
                StopScope.ROOT -> "停止整条指令"
            }
            provider == ControlCapabilities.WAIT -> {
                val spec = ControlCapabilities.parseWait(effective)
                buildList {
                    if (spec.wakeEvents.isNotEmpty()) add("${spec.wakeEvents.size} 个唤醒事件")
                    val condCount = FlowEditorLists.children(spec.condition).size
                    if (condCount > 0) add("$condCount 个条件")
                    if (spec.timeoutMs.isNotBlank()) add("超时 ${spec.timeoutMs}ms")
                    if (spec.quitEnabled) add("含退出条件")
                }.joinToString(" / ").ifBlank { "未配置等待条件" }
            }
            provider == ControlCapabilities.RULE_ENABLED -> {
                val ruleId = vals.str("ruleId").take(24)
                val st = stateLabel(vals.str("state", "ON"))
                listOf(ruleId.ifBlank { "未选择指令" }, st).joinToString(" / ")
            }
            provider == KeyChordAction.PROVIDER -> {
                val chord = KeyChordAction.parse(effective)
                chord.members.joinToString(" + ") { KeyTriggers.label(it.button) }.ifBlank { "未选择按键" }
            }
            provider in GestureCapabilities.providers -> {
                listOfNotNull(
                    vals.str("gestureId").takeIf(String::isNotBlank),
                    vals.str("name").takeIf(String::isNotBlank),
                    vals.str("durationMs").takeIf(String::isNotBlank)?.let { "${it}ms" },
                ).joinToString(" / ")
            }
            provider in InputActions.providers -> {
                listOfNotNull(
                    vals.str("text").take(40).takeIf(String::isNotBlank),
                    vals.str("packageName").takeIf(String::isNotBlank),
                    vals.str("target").takeIf(String::isNotBlank),
                    vals.str("x").takeIf(String::isNotBlank)?.let { "($it, ${vals.str("y")})" },
                ).joinToString(" / ").ifBlank { "未配置参数" }
            }
            provider == SqlCapability.PROVIDER -> {
                listOf(vals.str("database").take(24), vals.str("sql").lines().firstOrNull(String::isNotBlank)?.trim()?.take(50).orEmpty())
                    .filter(String::isNotBlank).joinToString(" / ")
            }
            provider == ScreenshotAction.PROVIDER -> {
                val spec = ScreenshotAction.parse(effective)
                val mode = when (spec.mode.name) {
                    "FULL" -> "全屏"
                    "SELECTION" -> "运行时框选"
                    "PRESET" -> "预设区域"
                    else -> spec.mode.name
                }
                mode
            }
            provider == WallpaperAction.PROVIDER -> {
                val target = when (vals.str("target", "BOTH")) {
                    "HOME" -> "主屏"
                    "LOCK" -> "锁屏"
                    else -> "主屏与锁屏"
                }
                val img = vals.str("image").substringAfterLast('/').take(32)
                listOf(target, img).filter(String::isNotBlank).joinToString(" / ")
            }
            provider == SystemControls.BRIGHTNESS -> "${opLabel(vals.str("operation", "SET"))} ${vals.str("value", "50")}%"
            provider == SystemControls.AUTO -> "自动亮度 ${opLabel(vals.str("operation", "TOGGLE"))}"
            provider == SystemControls.BRIGHTNESS_MATCH -> "亮度 ${cmpLabel(vals.str("compare", "GE"))} ${vals.str("value", "50")}%"
            provider == SystemControls.AUTO_MATCH -> "自动亮度 ${stateLabel(vals.str("state", "ON"))}"
            provider == SystemControls.VOLUME -> "${streamLabel(vals.str("stream", "MUSIC"))} ${vals.str("value", "50")}${if (vals.str("unit", "PERCENT") == "PERCENT") "%" else ""}"
            provider == SystemControls.VOLUME_MATCH -> "${streamLabel(vals.str("stream", "MUSIC"))} ${cmpLabel(vals.str("compare", "GE"))} ${vals.str("value", "50")}${if (vals.str("unit", "PERCENT") == "PERCENT") "%" else ""}"
            provider == SystemControls.ADJUST -> "${streamLabel(vals.str("stream", "MUSIC"))} ${opLabel(vals.str("direction", "INCREASE"))} ${vals.str("steps", "1")} 档"
            provider == SystemControls.MUTE -> "${streamLabel(vals.str("stream", "MUSIC"))} ${opLabel(vals.str("operation", "TOGGLE"))}"
            provider == SystemControls.MUTE_MATCH -> "${streamLabel(vals.str("stream", "MUSIC"))} ${if (vals.str("state", "ON") == "ON") "已静音" else "未静音"}"
            provider == SystemControls.RINGER || provider == SystemControls.RINGER_MATCH -> when (vals.str("mode", "NORMAL")) {
                "NORMAL" -> "正常模式"
                "VIBRATE" -> "振动模式"
                "SILENT" -> "静音模式"
                "CYCLE" -> "循环切换"
                else -> vals.str("mode")
            }
            provider == SystemControls.DND || provider == SystemControls.DND_MATCH -> when (vals.str("mode", "OFF")) {
                "OFF" -> "关闭勿扰"
                "PRIORITY" -> "仅优先打扰"
                "ALARMS" -> "仅闹钟"
                "NONE" -> "完全静音"
                "TOGGLE" -> "切换勿扰"
                else -> vals.str("mode")
            }
            provider == SystemControls.TIMEOUT -> "${vals.str("seconds", "30")} 秒"
            provider == SystemControls.TIMEOUT_MATCH -> "${cmpLabel(vals.str("compare", "GE"))} ${vals.str("seconds", "30")} 秒"
            provider == SystemControls.AWAKE -> {
                val op = opLabel(vals.str("operation", "ENABLE"))
                if (vals.str("duration") == "TIMED") "$op / ${vals.str("seconds", "300")} 秒" else op
            }
            provider == SystemControls.AWAKE_MATCH -> "${if (vals.str("awakeKind", "ENABLED") == "ACTIVE") "正在保持亮屏" else "已启用"} ${stateLabel(vals.str("state", "ON"))}"
            provider == SystemControls.SCREEN_MATCH -> "屏幕交互 ${stateLabel(vals.str("state", "ON"))}"
            provider == SystemControls.LOCK_MATCH -> "${if (vals.str("lockKind", "KEYGUARD") == "DEVICE") "设备认证锁定" else "锁屏界面"} ${stateLabel(vals.str("state", "ON"))}"
            provider in SystemControls.notificationFilters -> {
                listOf(vals.str("packageName").lines().firstOrNull(String::isNotBlank).orEmpty(),
                    vals.str("title").lines().firstOrNull(String::isNotBlank).orEmpty(),
                    vals.str("text").lines().firstOrNull(String::isNotBlank).orEmpty(),
                    vals.str("replyText").take(30))
                    .filter(String::isNotBlank).joinToString(" / ").ifBlank { "任意通知" }
            }
            provider == SystemControls.SEND_SMS -> listOf(vals.str("address"), vals.str("body").take(40)).filter(String::isNotBlank).joinToString(" / ")
            provider in SystemControls.smsQueries || provider == SystemControls.SMS_TEXT -> {
                listOf(vals.str("address").lines().firstOrNull(String::isNotBlank).orEmpty(),
                    vals.str("body").lines().firstOrNull(String::isNotBlank).orEmpty())
                    .filter(String::isNotBlank).joinToString(" / ").ifBlank { vals.str("folder", "全部短信") }
            }
            provider in VariableCapabilities.providers -> {
                val varName = vals.str("name").ifBlank { vals.str("key") }
                val entryKey = vals.str("entryKey")
                val value = vals.str("value").take(40)
                val target = if (entryKey.isNotBlank()) "$varName[$entryKey]" else varName
                listOf(target, value).filter(String::isNotBlank).joinToString(" = ")
            }
            provider in SystemStateCapabilities.providers -> SystemStateCapabilities.summary(effective)
            provider in StateConditions.providers -> StateConditions.summary(effective)
            provider in SensorCapabilities.providers -> SensorCapabilities.summary(effective)
            provider in ConnectivityCapabilities.providers -> ConnectivityCapabilities.summary(effective)
            provider in ShortcutCapabilities.providers -> runCatching { ShortcutCapabilities.parse(effective).let { it.label.ifBlank { it.id }.ifBlank { "未选择快捷方式" } } }.getOrDefault("快捷方式配置无效")
            provider in ApplicationServices.providers -> {
                listOf(vals.str("packageName"), vals.str("className").substringAfterLast('.'), vals.str("action").substringAfterLast('.'))
                    .filter(String::isNotBlank).joinToString(" / ")
            }
            provider in ApplicationCapabilities.providers || provider in DeviceAppControls.providers -> {
                val pkg = vals.str("packageName").ifBlank { summarizeTargets(vals) }
                listOf(pkg, vals.str("operation").takeIf(String::isNotBlank)?.let(::opLabel).orEmpty(), vals.str("state").takeIf(String::isNotBlank)?.let(::stateLabel).orEmpty())
                    .filter(String::isNotBlank).joinToString(" / ")
            }
            provider in ScreenContent.nodes -> {
                vals.str("patterns").lines().firstOrNull(String::isNotBlank)?.trim()?.take(50).orEmpty()
            }
            provider in ApplicationSetCapabilities.providers -> {
                listOf(vals.str("name"), vals.str("applicationSetId"), summarizeTargets(vals)).filter(String::isNotBlank).joinToString(" / ")
            }
            provider == TriggerTags.CONDITION -> vals.str("tags").lines().map(String::trim).filter(String::isNotEmpty).take(3).joinToString("、")
            provider in SystemBars.providers -> runCatching {
                val s = SystemBars.spec(SystemBars.parse(effective, deferred = true))
                buildList {
                    add("屏幕 ${s.displayId}")
                    if (provider in SystemBars.hideActions) {
                        if (s.hideWithKeyboard) add("含键盘")
                        if (s.hideOnLockscreen) add("含锁屏")
                        if (s.hideWithNotifications) add("含通知栏")
                        if (provider == SystemBars.STATUS_HIDE) add(if (s.cutout == SystemBarCutout.EXTEND) "延伸刘海" else "避让刘海")
                    }
                }.joinToString(" / ")
            }.getOrDefault("屏幕 ${vals.str("displayId", "0")}")
            provider in NotificationPanels.providers -> ""
            provider == NotificationHiding.HIDE -> {
                val filters = listOf(
                    vals.str("packageName").lines().firstOrNull(String::isNotBlank).orEmpty(),
                    vals.str("title").lines().firstOrNull(String::isNotBlank).orEmpty(),
                    vals.str("text").lines().firstOrNull(String::isNotBlank).orEmpty(),
                    vals.str("hideId"),
                ).filter(String::isNotBlank).joinToString(" / ").ifBlank { "全部通知" }
                val flags = buildList {
                    if ((vals["persistent"] as? JsonPrimitive)?.booleanOrNull == true) add("重启保持")
                    if (vals.str("alerting") == "SILENCE") add("静音")
                }
                (listOf(filters) + flags).joinToString(" / ")
            }
            provider == NotificationHiding.RESTORE -> {
                if (vals.str("restoreScope", "ID") == "ALL") "全部隐藏规则"
                else vals.str("hideId").ifBlank { "指定隐藏标识" }
            }
            provider == DeviceInteractions.OPEN -> vals.str("uri").take(48)
            provider == DeviceInteractions.WRITE -> {
                if (vals.str("type", "TEXT") == "IMAGE") "图片 / ${vals.str("image").substringAfterLast('/').take(32)}"
                else "文字 / ${vals.str("text").take(40)}"
            }
            provider == DeviceInteractions.READ -> ""
            provider == DeviceInteractions.KEY -> {
                val keyName = if (vals.str("key", "BACK") == "CUSTOM") "KeyCode ${vals.str("keyCode", "4")}"
                else DeviceInteractions.label("key", vals.str("key", "BACK"))
                "$keyName / ${DeviceInteractions.label("press", vals.str("press", "SINGLE"))}"
            }
            provider == DeviceInteractions.VIBRATE -> {
                if (vals.str("mode", "ONCE") == "WAVEFORM") "波形 ${vals.str("pattern").take(32)}"
                else "${vals.str("durationMs", "200")} 毫秒"
            }
            provider == DeviceInteractions.SPEAK -> listOf(streamLabel(vals.str("stream", "MUSIC")), vals.str("text").take(40)).filter(String::isNotBlank).joinToString(" / ")
            provider == DeviceInteractions.MEDIA -> {
                val op = DeviceInteractions.label("operation", vals.str("operation", "PLAY"))
                val target = if (vals.str("target", "CURRENT") == "APP") vals.str("packageName").ifBlank { "指定应用" } else "当前系统媒体"
                "$op / $target"
            }
            provider == DeviceInteractions.CLIP_STATE -> DeviceInteractions.label("state", vals.str("state", "HAS_CONTENT"))
            provider == DeviceInteractions.CLIP_TYPE -> "包含 ${DeviceInteractions.label("type", vals.str("type", "TEXT"))}"
            provider == DeviceInteractions.CLIP_TEXT -> {
                val mode = TextCapabilities.label(vals.str("textMode", "CONTAINS"))
                val first = vals.str("text").lines().firstOrNull(String::isNotBlank)?.take(36).orEmpty().ifBlank { "任意文字" }
                "$mode / $first"
            }
            provider == TextCapabilities.PROCESS -> buildList {
                if ((vals["trimSpace"] as? JsonPrimitive)?.booleanOrNull == true) add("去空白")
                val max = vals.str("maxLength", "0")
                if (max.isNotBlank() && max != "0") add("截断 $max")
                if ((vals["toPinyin"] as? JsonPrimitive)?.booleanOrNull == true) add("转拼音")
                val c = vals.str("case", "NONE")
                if (c != "NONE") add(TextCapabilities.label(c))
            }.joinToString(" / ").ifBlank { vals.str("text").take(36) }
            provider == TextCapabilities.REGEX_MATCH || provider == TextCapabilities.REGEX_CONDITION -> {
                listOf(TextCapabilities.label(vals.str("mode", "CONTAINS")), vals.str("pattern").take(36)).filter(String::isNotBlank).joinToString(" / ")
            }
            provider == TextCapabilities.REGEX_REPLACE -> {
                val pat = vals.str("pattern").take(24)
                val rep = vals.str("replacement").take(24)
                if (pat.isNotBlank()) "$pat -> $rep" else rep
            }
            provider == CommandControls.ENABLED -> "${opLabel(vals.str("operation", "ENABLE"))} / ${vals.str("ruleId").ifBlank { "未选择指令" }}"
            provider == CommandControls.STOP_RULE -> vals.str("ruleId").ifBlank { "未选择指令" }
            provider == CommandControls.STOP_ALL -> "取消全部运行中实例"
            provider == ScreenTimeControls.READ -> if (vals.str("mode", "CONTINUOUS") == "BOOT_TOTAL") "本次开机累计" else "当前连续亮屏"
            provider == ScreenTimeControls.MATCH -> "连续亮屏 ≥ ${vals.str("seconds", "30")} 秒"
            provider == QuickSettingsTiles.STATE -> {
                val st = when (vals.str("state", "ACTIVE")) {
                    "ACTIVE" -> "已激活"
                    "INACTIVE" -> "未激活"
                    else -> "不可用"
                }
                "${vals.str("tileSpec").ifBlank { "未填写磁贴" }} / $st"
            }
            provider == QuickSettingsTiles.CLICK -> vals.str("tileSpec").ifBlank { "未填写磁贴" }
            provider == ShareContent.ID -> listOf(
                vals.str("title"),
                vals.str("text").take(32),
                vals.str("attachments").lines().count(String::isNotBlank).takeIf { it > 0 }?.let { "$it 个附件" }.orEmpty(),
            ).filter(String::isNotBlank).joinToString(" / ")
            provider == DeviceCapabilities.SCREEN_CONTROL -> "${DeviceCapabilities.label("scope", vals.str("scope", "MAIN"))} / ${DeviceCapabilities.label("operation", vals.str("operation", "ENABLE"))}"
            provider == DeviceCapabilities.SCREEN_MATCH -> "${DeviceCapabilities.label("scope", vals.str("scope", "MAIN"))} / ${DeviceCapabilities.label("state", vals.str("state", "ON"))}"
            provider == DeviceCapabilities.TOUCH_READ -> "${DeviceCapabilities.label("source", vals.str("source", "DISPATCHED"))} / ${DeviceCapabilities.label("unit", vals.str("unit", "MILLISECONDS"))}"
            provider == DeviceCapabilities.TOUCH_MATCH -> "${DeviceCapabilities.label("comparison", vals.str("comparison", "GE"))} ${vals.str("threshold", "5")} ${DeviceCapabilities.label("unit", vals.str("unit", "MILLISECONDS"))}"
            provider in ScreenToolActions.providers -> runCatching {
                val s = ScreenToolActions.parse(effective)
                listOf(
                    if (s.host == ScreenToolHost.APPLICATION) "应用窗口" else "系统窗口",
                    if (provider == ScreenToolActions.DRAWBOARD) (if (s.canvas == ScreenToolCanvas.FROZEN) "冻结画板" else "实时画板") else "",
                    if (s.completion == ScreenToolCompletion.SHOWN) "显示即继续" else "完成后继续",
                ).filter(String::isNotBlank).joinToString(" / ")
            }.getOrDefault("屏幕工具")
            provider == AppInfoAction.PROVIDER -> runCatching {
                val s = AppInfoAction.parse(effective)
                val target = when (s.target) {
                    AppInfoTarget.FOREGROUND -> "前台应用"
                    AppInfoTarget.APP_NAME -> s.query.ifBlank { "按应用名" }
                    AppInfoTarget.PACKAGE_NAME -> s.query.ifBlank { "按包名" }
                }
                "$target / ${s.groups.size} 组字段"
            }.getOrDefault("应用信息")
            else -> {
                val configured = vals.entries
                    .filter { (k, v) -> k != "spec" && v.scalarText().isNotBlank() }
                    .take(2)
                    .map { (_, v) -> v.scalarText().take(36) }
                if (configured.isNotEmpty()) configured.joinToString(" / ")
                else definition?.takeIf { !it.builtin }?.description.orEmpty()
            }
        }
    }.getOrDefault("")
}

private val triggerAuthLabels = mapOf("PASSWORD" to "密码（文字密码）", "PIN" to "PIN（数字密码）", "PATTERN" to "图案", "FINGERPRINT" to "指纹", "FACE" to "面部")
private val triggerResultLabels = mapOf("SUCCESS" to "验证成功", "FAILURE" to "验证失败")
private val triggerChangeLabels = mapOf("SET" to "首次设置", "CHANGE" to "修改或切换类型", "REMOVE" to "移除")

fun TriggerSpec.displaySummary(): String {
    val effectiveSpec = this
    return (when (effectiveSpec.provider) {
    Providers.AUTHENTICATION -> effectiveSpec.authentication.methods.joinToString("、") { triggerAuthLabels[it] ?: it } + " / " +
        effectiveSpec.authentication.results.joinToString("、") { triggerResultLabels[it] ?: it } +
        (effectiveSpec.authentication.failureThreshold?.takeIf { "FAILURE" in effectiveSpec.authentication.results }?.let { " / 连续失败 $it 次" } ?: "")
    Providers.CREDENTIAL -> effectiveSpec.credential.changes.joinToString("、") { triggerChangeLabels[it] ?: it }
    ScreenContent.WATCH -> ScreenContent.summary(effectiveSpec)
    in TimeTriggers.ids -> TimeTriggers.summary(effectiveSpec)
    in ApplicationTriggers.ids -> ApplicationTriggers.summary(effectiveSpec)
    in StateTriggers.ids -> StateTriggers.summary(effectiveSpec)
    in DeviceTriggers.ids -> DeviceTriggers.summary(effectiveSpec)
    in TelephonyTriggers.ids -> TelephonyTriggers.summary(effectiveSpec)
    in ExternalTriggers.ids -> ExternalTriggers.summary(effectiveSpec)
    in FileMediaTriggers.ids -> FileMediaTriggers.summary(effectiveSpec)
    ScreenshotTriggers.ID -> ScreenshotTriggers.summary(effectiveSpec)
    in KeyTriggers.ids -> KeyTriggers.summary(effectiveSpec)
    VariableTriggers.ID -> VariableTriggers.name(effectiveSpec).ifEmpty { "任意全局变量" }
    NfcTriggers.ID -> (effectiveSpec.configuration["uid"] as? JsonPrimitive)?.content.orEmpty().ifEmpty { "任意 NFC 标签" }
    TouchIdleTriggers.ID -> TouchIdleTriggers.summary(effectiveSpec)
    in ScreenTriggers.ids -> ScreenTriggers.summary(effectiveSpec)
    Providers.BROADCAST -> (if (effectiveSpec.broadcast.mode == BroadcastMode.RECEIVER) "普通接收" else "高权限监听") + " / " +
        TriggerTextMatching.effective(effectiveSpec, "action").patterns.filter(String::isNotBlank).joinToString("、")
            .ifEmpty { if (effectiveSpec.broadcast.mode == BroadcastMode.RECEIVER) "待填写 Action" else "任意广播" }
    Providers.SETTING -> "${effectiveSpec.setting.namespace} / ${effectiveSpec.setting.key}"
    else -> listOf(effectiveSpec.hook?.className.orEmpty(), effectiveSpec.hook?.methodName.orEmpty()).filter(String::isNotBlank).joinToString(" / ").ifBlank { effectiveSpec.provider }
}) + effectiveSpec.textMatchers.entries.filter { (key, match) ->
    !(effectiveSpec.provider == Providers.BROADCAST && key == "action") && match.patterns.any(String::isNotBlank)
}.joinToString(separator = "", prefix = "") { (key, match) ->
    val label = TriggerTextMatching.fields(effectiveSpec.provider).find { it.key == key }?.label ?: key
    " / $label：${match.patterns.filter(String::isNotBlank).joinToString(" / ").take(96)}"
}
}

@Serializable
data class InsertionTarget(
    val kind: CapabilityKind,
    val anchorId: String = "",
    val after: Boolean = true,
    val containerId: String = "",
    val branchId: String = "",
    val groupId: String = "",
    val collectionAddress: String = "",
)

@Serializable
data class NodeFragment(val kind: CapabilityKind, val node: ScriptNode? = null, val trigger: TriggerInstance? = null) {
    init {
        require(if(kind == CapabilityKind.TRIGGER) trigger != null && node == null else node != null && trigger == null)
    }
    fun builtinDefinition(): CapabilityDefinition? {
        component?.let { ref -> BuiltinCapabilities.find(ref.id, ref.version)?.let { return it } }
        trigger?.let { t -> return BuiltinNodeIndex.triggersByProvider[t.spec.provider] }
        val n = node ?: return null
        if (n.provider.isBlank()) return null
        return BuiltinNodeIndex.scriptsByKindAndProvider[kind to n.provider]
            ?: BuiltinNodeIndex.scriptsByProvider[n.provider]
    }
    fun icon(definition: CapabilityDefinition? = null): String {
        definition?.icon?.takeIf(String::isNotBlank)?.let { return it }
        builtinDefinition()?.icon?.takeIf(String::isNotBlank)?.let { return it }
        return if (trigger != null) "material:FlashOn"
        else if (node?.language == Language.SHELL) "material:Terminal"
        else "material:Code"
    }
    fun configuredSummary(definition: CapabilityDefinition? = null): String {
        if (definition != null && !definition.builtin) {
            val argPreview = component?.arguments.orEmpty().entries
                .filter { (_, v) -> v.scalarText().isNotBlank() }
                .take(2)
                .joinToString(" / ") { (k, v) -> "$k=${v.scalarText().take(24)}" }
            return listOf("v${definition.version}", argPreview.ifBlank { definition.description }).filter(String::isNotBlank).joinToString(" / ")
        }
        trigger?.let { t ->
            val effectiveSpec = if (t.component != null && definition?.builtin == true && definition.trigger != null) {
                if (definition.trigger.provider in KeyTriggers.ids) KeyTriggers.effectiveSpec(t) else definition.trigger
            } else {
                t.spec
            }
            return effectiveSpec.displaySummary()
        }
        val n = requireNotNull(node)
        val def = definition ?: builtinDefinition()
        val effective = if (n.component != null && def?.builtin == true && def.script != null) {
            n.copy(
                provider = def.script.provider,
                configuration = def.script.configuration + n.configuration,
                boundParameters = def.script.boundParameters + n.boundParameters + n.component.arguments,
            )
        } else n
        return summarizeEffectiveNode(effective, def)
    }
    val title: String get() = trigger?.let { when(it.spec.provider) { VariableTriggers.ID->VariableTriggers.definition.name;NfcTriggers.ID->NfcTriggers.definition.name; in ExternalTriggers.ids->ExternalTriggers.title(it.spec.provider); ScreenContent.WATCH->ScreenContent.title(it.spec.provider); in TimeTriggers.ids->TimeTriggers.title(it.spec.provider); Providers.HOOK->"Method Hook"; Providers.AUTHENTICATION->"锁屏身份验证结果"; Providers.CREDENTIAL->"锁屏凭据变更"; Providers.BROADCAST->"广播"; Providers.SETTING->"系统设置项变更"; else->it.spec.provider } } ?: node!!.let { it.component?.id ?: ApplicationSetCapabilities.definitions.firstOrNull { d->d.script?.provider==it.provider }?.name ?: ShortcutCapabilities.definitions.firstOrNull { d->d.script?.provider==it.provider }?.name ?: TriggerTags.definition.takeIf { _->it.provider==TriggerTags.CONDITION }?.name ?: (if (ExecutionDomains.providerOf(it) == ExecutionDomains.CONDITION) "条件组" else "动作组").takeIf { _ -> ExecutionDomains.providerOf(it) in ExecutionDomains.providers } ?: HukoriNetworkActions.builtins.firstOrNull { d -> d.script?.provider == it.provider }?.name ?: InputActions.titles[it.provider] ?: ScreenToolActions.definitions.firstOrNull { d -> d.script?.provider == it.provider }?.name ?: KeyChordAction.definition.takeIf { _ -> it.provider == KeyChordAction.PROVIDER }?.name ?: GestureCapabilities.titles[it.provider] ?: (ControlCapabilities.definitions + WallpaperAction.definitions).firstOrNull { d -> d.script?.provider == it.provider }?.name ?: FlowCapabilities.title(it.provider).takeIf { _ -> it.provider in FlowCapabilities.providers } ?: DialogCapabilities.definitions.firstOrNull { d -> d.script?.provider == it.provider }?.name ?: SystemStateCapabilities.definition(it.provider)?.name ?: SystemControls.definition(it.provider)?.name ?: ConnectivityCapabilities.definition(it.provider)?.name ?: DeviceCapabilities.definitions.find { d -> d.script?.provider == it.provider }?.name ?: VariableCapabilities.definition(it.provider)?.name ?: SqlCapability.definition.takeIf { _ -> it.provider == SqlCapability.PROVIDER }?.name ?: ScreenshotAction.definition.takeIf { _ -> it.provider == ScreenshotAction.PROVIDER }?.name ?: ToastCapability.definition.takeIf { _ -> it.provider == ToastCapability.SHOW }?.name ?: ScreenContent.definitions.firstOrNull {d->d.script?.provider==it.provider}?.name ?: it.language.displayName() }
    val preview: String get() {
        val n = node
        if (n != null && n.component == null && n.configuration.isEmpty() && n.boundParameters.isEmpty()) {
            if (n.provider in ApplicationSetCapabilities.providers) {
                return ApplicationSetCapabilities.definitions.first { it.script?.provider == n.provider }.description
            }
            if (n.provider == ScreenshotAction.PROVIDER) {
                return ScreenshotAction.definition.description
            }
        }
        return configuredSummary()
    }
    val component: CapabilityRef? get() = trigger?.component ?: node?.component
    fun detached(): NodeFragment = Wire.json.decodeFromString(Wire.json.encodeToString(this))
    fun newInstance(): NodeFragment = detached().let { value ->
        value.copy(node=value.node?.let(NodeTree::newInstance), trigger=value.trigger?.copy(id=UUID.randomUUID().toString()))
    }
}

data class ClipboardEntry(val id: String = UUID.randomUUID().toString(), val fragment: NodeFragment,
    val copiedAt: Long = System.currentTimeMillis())

/** Owned by the application process; deliberately has no disk or SavedState serialization. */
class NodeClipboard {
    private var values = emptyList<ClipboardEntry>()
    @Synchronized fun entries(kind: CapabilityKind? = null): List<ClipboardEntry> = values.filter { kind == null || it.fragment.kind == kind }
    @Synchronized fun copy(fragment: NodeFragment): ClipboardEntry = ClipboardEntry(fragment=fragment.detached()).also { values=listOf(it)+values }
    @Synchronized fun remove(id: String) { values=values.filterNot { it.id == id } }
}

fun RuleDefinition.placeFlowNode(target: InsertionTarget, node: ScriptNode): RuleDefinition {
    val parent = requireNotNull(NodeTree.find(actions + conditions, target.containerId)) { "父动作已移除" }
    val next = FlowEditorLists.insert(parent, target, node)
    return updateNode(if(ExecutionDomains.providerOf(parent)==ExecutionDomains.CONDITION)CapabilityKind.CONDITION else CapabilityKind.ACTION, parent.id) { it.copy(node = next) }
}

fun RuleDefinition.placeCollectionNode(target: InsertionTarget, fragment: NodeFragment): RuleDefinition {
    val parent = requireNotNull(NodeTree.find(actions + conditions, target.containerId)) { "父动作已移除" }
    val parentKind = if (ExecutionDomains.providerOf(parent) == ExecutionDomains.CONDITION) CapabilityKind.CONDITION else CapabilityKind.ACTION
    val type = EditorCollections.type(parent, target.collectionAddress)
    val rows = EditorCollections.entries(parent, target.collectionAddress)
    val at = if (target.anchorId.isEmpty()) {
        rows.size
    } else {
        val index = rows.indexOfFirst { it.id == target.anchorId || FlowEditorLists.rowId(it) == target.anchorId }
        require(index >= 0) { "原节点已移除，请重新选择插入位置" }
        index + if (target.after) 1 else 0
    }
    val entry = when (type) {
        EditorCollections.Type.STEP -> {
            val node = requireNotNull(fragment.node) { "后续步骤需要动作节点" }
            NodeTree.validateKind(node, CapabilityKind.ACTION)
            Wire.json.encodeToJsonElement(DialogActionStep(node = node, editorId = UUID.randomUUID().toString()))
        }
        EditorCollections.Type.EVENT -> {
            val trigger = requireNotNull(fragment.trigger) { "事件集合需要触发器节点" }
            Wire.json.encodeToJsonElement(trigger)
        }
        EditorCollections.Type.CONDITION -> {
            val node = requireNotNull(fragment.node) { "条件集合需要条件节点" }
            NodeTree.validateKind(node, CapabilityKind.CONDITION)
            Wire.json.encodeToJsonElement(FlowCondition(node = node))
        }
        EditorCollections.Type.ACTION -> {
            val node = requireNotNull(fragment.node) { "动作集合需要动作节点" }
            NodeTree.validateKind(node, CapabilityKind.ACTION)
            Wire.json.encodeToJsonElement(node)
        }
        else -> error("不支持向此集合插入能力节点：${target.collectionAddress}")
    }
    val values = rows.map { it.value }.toMutableList().apply { add(at, entry as JsonObject) }
    val updatedParent = EditorCollections.set(parent, target.collectionAddress, values)
    return updateNode(parentKind, parent.id) { it.copy(node = updatedParent) }
}

fun RuleDefinition.placeNode(target: InsertionTarget, fragment: NodeFragment): RuleDefinition {
    require(target.kind == fragment.kind) { "节点类型不匹配" }
    if (target.containerId.isNotBlank()) {
        if (target.collectionAddress.isNotBlank()) {
            return placeCollectionNode(target, fragment)
        }
        require(target.kind != CapabilityKind.TRIGGER)
        return placeFlowNode(target, requireNotNull(fragment.node))
    }
    fun <T> place(values: List<T>, id: (T) -> String, value: T): List<T> {
        val index = if (target.anchorId.isEmpty()) values.size else values.indexOfFirst { id(it) == target.anchorId }.let {
            if (it >= 0) it + if (target.after) 1 else 0 else values.size
        }
        return values.toMutableList().apply { add(index, value) }
    }
    return when (target.kind) {
        CapabilityKind.TRIGGER -> copy(hook = null, automatic = true, triggers = place(triggerInstances(), { it.id }, requireNotNull(fragment.trigger)))
        CapabilityKind.CONDITION -> copy(conditions = place(conditions, { it.id }, requireNotNull(fragment.node)))
        CapabilityKind.ACTION -> copy(actions = place(actions, { it.id }, requireNotNull(fragment.node)))
    }
}

fun RuleDefinition.restoreNode(fragment: NodeFragment, index: Int): RuleDefinition = when (fragment.kind) {
    CapabilityKind.TRIGGER -> {
        val trigger = requireNotNull(fragment.trigger)
        val current = triggerInstances()
        if (current.any { it.id == trigger.id }) this
        else copy(hook = null, automatic = true, triggers = current.toMutableList().apply { add(index.coerceIn(0, size), trigger) })
    }
    CapabilityKind.CONDITION -> {
        val node = requireNotNull(fragment.node)
        if (conditions.any { it.id == node.id }) this
        else copy(conditions = conditions.toMutableList().apply { add(index.coerceIn(0, size), node) })
    }
    CapabilityKind.ACTION -> {
        val node = requireNotNull(fragment.node)
        if (actions.any { it.id == node.id }) this
        else copy(actions = actions.toMutableList().apply { add(index.coerceIn(0, size), node) })
    }
}

fun RuleDefinition.insertNode(target: InsertionTarget, fragment: NodeFragment): RuleDefinition {
    require(target.kind == fragment.kind) { "只能粘贴同类型内容" }
    require(!isCommand || target.kind == CapabilityKind.ACTION || target.containerId.isNotBlank()) { "一键指令只有动作" }
    fun <T> insert(values: List<T>, id: (T)->String, value: T): List<T> {
        val index=if(target.anchorId.isEmpty())values.size else values.indexOfFirst { id(it)==target.anchorId }.let {
            require(it>=0) { "原节点已移除，请重新选择插入位置" }; it+if(target.after)1 else 0
        }
        return values.toMutableList().apply { add(index,value) }
    }
    val value=fragment.newInstance()
    if(target.containerId.isNotBlank()) {
        if (target.collectionAddress.isNotBlank()) {
            return placeCollectionNode(target, value)
        }
        require(target.kind != CapabilityKind.TRIGGER)
        return placeFlowNode(target, requireNotNull(value.node))
    }
    return when(target.kind) {
        CapabilityKind.TRIGGER -> {
            require(triggerInstances().size<32) { "最多 32 个触发器" }
            copy(hook=null, automatic=true, triggers=insert(triggerInstances(), {it.id}, requireNotNull(value.trigger)))
        }
        CapabilityKind.CONDITION -> {
            require(conditions.size+actions.size<64) { "最多 64 个动作与条件" }
            copy(conditions=insert(conditions, {it.id}, requireNotNull(value.node)))
        }
        CapabilityKind.ACTION -> {
            require(conditions.size+actions.size<64) { "最多 64 个动作与条件" }
            copy(actions=insert(actions, {it.id}, requireNotNull(value.node)))
        }
    }
}

fun RuleDefinition.updateNode(kind: CapabilityKind, id: String, change: (NodeFragment)->NodeFragment): RuleDefinition = when(kind) {
    CapabilityKind.TRIGGER -> {
        fun event(value:TriggerInstance)=if(value.id==id)requireNotNull(change(NodeFragment(kind,trigger=value)).trigger)else value
        if(triggerInstances().any { it.id==id }) copy(hook=null,automatic=true,triggers=triggerInstances().map(::event))
        else {
            fun nested(node:ScriptNode)=NodeTree.map(node) { ControlCapabilities.mapEvents(it,::event) }
            copy(conditions=conditions.map(::nested),actions=actions.map(::nested))
        }
    }
    CapabilityKind.CONDITION, CapabilityKind.ACTION -> {
        fun update(n:ScriptNode)=NodeTree.map(n) { if(it.id==id)requireNotNull(change(NodeFragment(kind,node=it)).node)else it }
        copy(conditions=conditions.map(::update),actions=actions.map(::update))
    }
}
fun RuleDefinition.removeNode(kind: CapabilityKind, id: String): RuleDefinition = when(kind) {
    CapabilityKind.TRIGGER -> copy(hook=null,automatic=true,triggers=triggerInstances().filterNot {it.id==id})
    CapabilityKind.CONDITION -> copy(conditions=conditions.filterNot {it.id==id})
    CapabilityKind.ACTION -> copy(actions=actions.filterNot {it.id==id})
}
fun RuleDefinition.actionSnapshot(nodeId: String? = null) = copy(hook=null, triggers=emptyList(), automatic=false,
    conditions=emptyList(), actions=if(nodeId==null)actions else actions.filter {it.id==nodeId})

fun RuleDefinition.singleNodeSnapshot(kind: CapabilityKind, node: ScriptNode): RuleDefinition = when (kind) {
    CapabilityKind.CONDITION -> copy(
        hook = null,
        triggers = emptyList(),
        automatic = false,
        conditionMode = ConditionMode.ALL,
        conditions = listOf(node.copy(enabled = true)),
        actions = emptyList(),
    )
    CapabilityKind.ACTION -> copy(
        hook = null,
        triggers = emptyList(),
        automatic = false,
        conditions = emptyList(),
        actions = listOf(node.copy(enabled = true)),
    )
    CapabilityKind.TRIGGER -> actionSnapshot()
}
