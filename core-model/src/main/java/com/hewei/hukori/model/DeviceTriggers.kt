package com.hewei.hukori.model

import kotlinx.serialization.json.*
import java.math.BigDecimal

/** Device observations share the existing trigger envelope; temperature thresholds use integer tenths. */
object DeviceTriggers {
    const val MIN_RUNTIME_VERSION = 11
    const val BATTERY_LEVEL = "system.battery.level"
    const val BATTERY_TEMPERATURE = "system.battery.temperature"
    const val POWER = "system.power.connection"
    const val USB = "system.usb.connection"
    const val BOOT = "system.boot.completed"
    const val CLIPBOARD = "system.clipboard.changed"
    const val IME = "system.ime.visibility"
    val ids = setOf(BATTERY_LEVEL, BATTERY_TEMPERATURE, POWER, USB, BOOT, CLIPBOARD, IME)
    val measurements = setOf(BATTERY_LEVEL, BATTERY_TEMPERATURE)
    val battery = measurements + POWER
    val changes = linkedMapOf("ANY" to "任意变化", "RISING" to "上升至阈值或以上", "FALLING" to "下降至阈值或以下")
    val usbKinds = linkedMapOf("ANY" to "全部", "DEVICE" to "手机连接主机", "HOST" to "OTG 外设")
    val clipboardModes = linkedMapOf("CHANGED" to "内容改变时", "WRITE" to "每次成功写入")
    private data class Entry(val id: String, val title: String, val description: String, val icon: String, val keywords: List<String>)
    private val entries = listOf(
        Entry(BATTERY_LEVEL, "电池电量变化", "剩余电量变化或跨过指定百分比时触发", "BatteryStd", listOf("电池用量", "剩余电量", "电量百分比", "低电量")),
        Entry(BATTERY_TEMPERATURE, "电池温度变化", "电池温度变化或跨过指定摄氏温度时触发", "Thermostat", listOf("电池温度", "升温", "降温")),
        Entry(POWER, "充电连接变化", "外部电源接通或断开时触发，包含有线及无线供电", "Power", listOf("充电器插入", "充电器拔出", "电源连接", "无线充电")),
        Entry(USB, "USB 连接变化", "手机连接主机或 OTG 外设连接、断开时触发", "Usb", listOf("USB插入", "USB拔出", "USB 插入", "USB 拔出", "OTG", "数据线", "U盘")),
        Entry(BOOT, "系统启动完成", "系统完成开机后触发，同一次开机至多触发一次", "RestartAlt", listOf("开机", "系统启动", "启动完成")),
        Entry(CLIPBOARD, "剪贴板变化", "剪贴板内容改变或每次成功写入时触发，包含清空", "ContentPaste", listOf("剪贴板变化", "复制", "粘贴板")),
        Entry(IME, "输入法可见性变化", "系统确认输入法显示或隐藏时触发", "Keyboard", listOf("输入法可见性", "软键盘", "键盘弹出", "键盘隐藏")),
    )
    val definitions: List<CapabilityDefinition> by lazy { entries.map { entry ->
        CapabilityDefinition(id = "builtin.trigger.${entry.id.removePrefix("system.")}", kind = CapabilityKind.TRIGGER,
            name = entry.title, description = entry.description, category = "系统事件", keywords = entry.keywords,
            icon = "material:${entry.icon}", trigger = TriggerSpec(provider = entry.id), script = null, createdAt = 0)
    } }
    fun title(provider: String) = entries.firstOrNull { it.id == provider }?.title ?: "设备状态变化"
    fun text(spec: TriggerSpec, key: String, default: String = "") = StateTriggers.text(spec, key, default)
    fun states(provider: String) = when (provider) {
        POWER -> linkedMapOf("ANY" to "任意变化", "ON" to "接通电源时", "OFF" to "断开电源时")
        IME -> linkedMapOf("ANY" to "任意变化", "ON" to "显示时", "OFF" to "隐藏时")
        else -> linkedMapOf("ANY" to "任意变化", "ON" to "连接时", "OFF" to "断开时")
    }
    fun threshold(spec: TriggerSpec): Int? = runCatching {
        val raw = text(spec, "threshold").trim()
        if (spec.provider == BATTERY_LEVEL) {
            require(raw.matches(Regex("[0-9]{1,3}")))
            raw.toInt().also { require(it in 0..100) }
        } else {
            require(raw.matches(Regex("-?[0-9]+(?:\\.[0-9])?")))
            BigDecimal(raw).movePointRight(1).intValueExact()
        }
    }.getOrNull()
    fun summary(spec: TriggerSpec): String = when (spec.provider) {
        in measurements -> if (text(spec, "change", "ANY") == "ANY") "任意变化" else
            "${changes[text(spec, "change")].orEmpty()} ${text(spec, "threshold")}${if (spec.provider == BATTERY_LEVEL) "%" else "°C"}"
        USB -> "${usbKinds[text(spec, "kind", "ANY")]} / ${states(USB)[text(spec, "state", "ANY")]}"
        CLIPBOARD -> clipboardModes[text(spec, "mode", "CHANGED")].orEmpty()
        BOOT -> "每次开机至多一次"
        else -> states(spec.provider)[text(spec, "state", "ANY")].orEmpty()
    }
    fun validate(spec: TriggerSpec, template: Boolean = false) {
        require(spec.provider in ids)
        val allowed = when (spec.provider) {
            in measurements -> setOf("change", "threshold")
            USB -> setOf("state", "kind")
            CLIPBOARD -> setOf("mode", "ignoreHistoryWrites")
            BOOT -> emptySet()
            else -> setOf("state")
        }
        require(spec.configuration.keys.all { it in allowed }) { "未知触发器参数" }
        fun placeholder(value: String) = template && value.startsWith("{{") && value.endsWith("}}")
        spec.configuration.forEach { (key, raw) ->
            require(raw is JsonPrimitive && raw.isString && raw.content.length <= 256) { "触发器参数格式不正确：$key" }
            val value = raw.content
            if (!placeholder(value)) when (key) {
                "change" -> require(value in changes) { "请选择变化方式" }
                "state" -> require(value in states(spec.provider)) { "请选择触发状态" }
                "kind" -> require(value in usbKinds) { "请选择 USB 连接类型" }
                "ignoreHistoryWrites" -> require(value in setOf("ON", "OFF"))
                "mode" -> require(value in clipboardModes) { "请选择剪贴板触发方式" }
            }
        }
        if (spec.provider in measurements && text(spec, "change", "ANY") != "ANY" && !placeholder(text(spec, "change")) && !placeholder(text(spec, "threshold"))) {
            require(threshold(spec) != null) { if (spec.provider == BATTERY_LEVEL) "电量阈值应为 0 至 100 的整数" else "请输入有效摄氏温度，最多一位小数" }
        }
    }
    fun matches(spec: TriggerSpec, event: TriggerEvent): Boolean {
        if (spec.provider != event.provider) return false
        fun integer(key: String) = (event.values[key] as? JsonPrimitive)?.intOrNull
        fun boolean(key: String) = (event.values[key] as? JsonPrimitive)?.booleanOrNull
        return when (spec.provider) {
            in measurements -> {
                val key = if (spec.provider == BATTERY_LEVEL) "level" else "temperatureTenths"
                val oldKey = if (spec.provider == BATTERY_LEVEL) "oldLevel" else "oldTemperatureTenths"
                val old = integer(oldKey) ?: return false
                val next = integer(key) ?: return false
                if (old == next || spec.provider == BATTERY_LEVEL && (old !in 0..100 || next !in 0..100)) return false
                when (text(spec, "change", "ANY")) {
                    "ANY" -> true
                    "RISING" -> threshold(spec)?.let { old < it && next >= it } == true
                    "FALLING" -> threshold(spec)?.let { old > it && next <= it } == true
                    else -> false
                }
            }
            BOOT -> true
            CLIPBOARD -> !(text(spec, "ignoreHistoryWrites", "ON") == "ON" && boolean("historySelfWrite") == true) && when (text(spec, "mode", "CHANGED")) { "WRITE" -> true; "CHANGED" -> boolean("contentChanged") == true; else -> false }
            else -> {
                val next = boolean("enabled") ?: return false
                val state = text(spec, "state", "ANY")
                (state == "ANY" || state == "ON" && next || state == "OFF" && !next) &&
                    (spec.provider != USB || text(spec, "kind", "ANY").let { it == "ANY" || it == (event.values["kind"] as? JsonPrimitive)?.contentOrNull })
            }
        }
    }
}

object TriggerRuntimeRequirements {
    fun minimum(rules: List<RuleDefinition>, resolve: (CapabilityRef) -> CapabilityDefinition): Int =
        minimum(rules, emptySet(), resolve)

    fun minimum(rules: List<RuleDefinition>, scopedSets: Set<String>, resolve: (CapabilityRef) -> CapabilityDefinition): Int {
        val resolvedRules=rules.map { CapabilityRules.resolve(it,resolve) }
        fun scoped(value: String) = '@' in value || value in scopedSets
        val hasProfileTargets = resolvedRules.any { rule ->
            ControlCapabilities.allEvents(rule).any { t -> ApplicationTargetSelection.from(t.spec).let {
                it.packages.any { pkg -> '@' in pkg } || it.setIds.any(::scoped)
            } } || NodeTree.walk(rule.conditions + rule.actions).any { node ->
                when {
                    node.provider in ShortcutCapabilities.providers -> ShortcutCapabilities.parse(node).profile.isNotEmpty()
                    node.provider == DeviceInteractions.MEDIA -> (SystemControls.values(node)["packageName"] as? JsonPrimitive)?.content?.let(::scoped) == true
                    node.provider in SensorCapabilities.providers -> ApplicationProfileKey.parse((SensorCapabilities.values(node)["userId"] as? JsonPrimitive)?.content.orEmpty()) != null
                    node.provider == AppInfoAction.PROVIDER -> ApplicationProfileKey.parse(AppInfoAction.parse(node).userId) != null
                    FlowCapabilities.providerOf(node) == ApplicationSetCapabilities.ITERATE -> scoped(FlowCapabilities.parse(node).applicationSetId)
                    node.provider in ApplicationActions.providers || node.provider in ApplicationServices.providers || node.provider in ApplicationPackageTargets.providers || node.provider in ApplicationSetCapabilities.providers ||
                        node.provider in DeviceAppControls.batchActions || node.provider in DeviceAppControls.packageConditions ->
                        (node.configuration + node.boundParameters).any { (key, value) -> key in setOf("packages", "packageNames", "packageName", "components", "component", "processes", "excludedPackages", "setId", "applicationSetIds", "excludedApplicationSetIds") &&
                            value is JsonPrimitive && value.content.lineSequence().map(String::trim).any(::scoped) }
                    else -> false
                }
            }
        }
        val triggers = resolvedRules.flatMap(ControlCapabilities::allEvents).maxOfOrNull { instance ->
            val spec = instance.spec
            val base = when(spec.provider) {
                Providers.BROADCAST -> if (spec.broadcast.mode == BroadcastMode.RECEIVER) BroadcastTriggers.MIN_RUNTIME_VERSION else 0
                VariableTriggers.ID,NfcTriggers.ID -> NfcNativeEvents.MIN_RUNTIME_VERSION
                in ExternalTriggers.ids -> ExternalTriggers.MIN_RUNTIME_VERSION
                ScreenContent.WATCH -> ScreenContent.minimumRuntime(spec)
                in TimeTriggers.ids -> TimeTriggers.MIN_RUNTIME_VERSION
                ApplicationTriggers.PRIVACY -> PrivacyUsage.MIN_RUNTIME_VERSION
                in ApplicationTriggers.ids -> ApplicationTriggers.MIN_RUNTIME_VERSION
                ScreenshotTriggers.ID -> ScreenshotTriggers.MIN_RUNTIME_VERSION
                in FileMediaTriggers.ids -> FileMediaTriggers.MIN_RUNTIME_VERSION
                in KeyTriggers.ids -> KeyTriggers.MIN_RUNTIME_VERSION
                TouchIdleTriggers.ID -> TouchIdleTriggers.MIN_RUNTIME_VERSION
                in ScreenTriggers.ids -> ScreenTriggers.MIN_RUNTIME_VERSION
                DeviceTriggers.CLIPBOARD -> if ("ignoreHistoryWrites" in spec.configuration)
                    GlobalClipboardCapabilities.MIN_RUNTIME_VERSION else DeviceTriggers.MIN_RUNTIME_VERSION
                in DeviceTriggers.ids -> DeviceTriggers.MIN_RUNTIME_VERSION
                in TelephonyTriggers.ids -> TelephonyTriggers.MIN_RUNTIME_VERSION
                StateTriggers.VPN -> if (StateTriggers.text(spec, "packageName").isNotEmpty()) StateTriggers.VPN_APPLICATION_RUNTIME_VERSION else StateTriggers.MIN_RUNTIME_VERSION
                Providers.AUTHENTICATION -> if (spec.authentication.failureThreshold != null) AuthenticationSpec.COUNT_RUNTIME_VERSION else 0
                in StateTriggers.ids -> StateTriggers.MIN_RUNTIME_VERSION
                else -> 0
            }
            maxOf(base, if(ApplicationTargetSelection.from(spec).setIds.isNotEmpty()) ApplicationSetCapabilities.MIN_RUNTIME_VERSION else 0, if(spec.textMatchers.isNotEmpty() || spec.provider == Providers.BROADCAST && spec.broadcast.actions.isEmpty()) TriggerTextMatching.MIN_RUNTIME_VERSION else 0)
        } ?: 0
        val toast = rules.any { rule -> (rule.actions + rule.conditions).any { node ->
            (node.component?.let(resolve)?.script?.provider ?: node.provider) == ToastCapability.SHOW
        } }
        val dialogs=rules.any { rule -> DialogCapabilities.walk(rule.actions+rule.conditions).any { node ->
            (node.component?.let(resolve)?.script?.provider ?: node.provider) in DialogCapabilities.providers
        } }
        val screen = resolvedRules.flatMap { NodeTree.walk(it.conditions + it.actions).toList() }
            .filter { it.provider in ScreenContent.nodes }
            .maxOfOrNull { ScreenContent.minimumRuntime(it.configuration + it.boundParameters) } ?: 0
        val newSources=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any{n->n.provider==TriggerTags.CONDITION || n.provider in ShortcutCapabilities.providers} }
        val names = resolvedRules.any { ContextOutputNames.requiredBy(it) }
        val applications=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->ApplicationCapabilities.providerOf(n) in ApplicationCapabilities.providers } }
        val domains=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->ExecutionDomains.providerOf(n) in ExecutionDomains.providers } }
        val flows=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->FlowCapabilities.providerOf(n) in FlowCapabilities.providers } }
        val sql=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider==SqlCapability.PROVIDER } }
        val connectivity=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider in ConnectivityCapabilities.providers } }
        val controls=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider in SystemControls.providers } }
        val deviceAppControls = resolvedRules.any { rule ->
            NodeTree.walk(rule.conditions + rule.actions).any { it.provider in DeviceAppControls.providers }
        }
        val applicationServices=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider in ApplicationServices.providers } }
        val applicationActions=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider in ApplicationActions.providers } }
        val applicationSets=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider in ApplicationSetCapabilities.actions+ApplicationSetCapabilities.conditions || FlowCapabilities.providerOf(n)==FlowCapabilities.APPLICATION_SET } }
        val actionSetReferences=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n ->
            val provider=n.component?.let(resolve)?.script?.provider ?: n.provider
            (provider in ApplicationActions.providers || provider in ApplicationPackageTargets.providers) && (n.configuration+n.boundParameters+n.component?.arguments.orEmpty()).any { (key,value) ->
                key in setOf("applicationSetIds","excludedApplicationSetIds") && value is kotlinx.serialization.json.JsonPrimitive && value.content.isNotBlank()
            }
        } }
        val interactions=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider in DeviceInteractions.providers } }
        val panels=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider in NotificationPanels.providers || n.provider in NotificationHiding.providers } }
        val bars=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider in SystemBars.providers } }
        val gestures=resolvedRules.any{NodeTree.walk(it.conditions+it.actions).any{n->n.provider in GestureCapabilities.providers}}
        val input=resolvedRules.any{NodeTree.walk(it.conditions+it.actions).any{n->n.provider in InputActions.providers}}
        val notifications=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->
            n.provider in setOf(SystemControls.UPDATE,SystemControls.FINISH,SystemControls.REPLY) ||
                n.provider==SystemControls.POST && (n.configuration+n.boundParameters)["spec"]?.let { it is kotlinx.serialization.json.JsonPrimitive && it.content.isNotBlank() }==true ||
                n.provider in SystemControls.providers && ((n.configuration+n.boundParameters).values.any { it is kotlinx.serialization.json.JsonPrimitive && it.content in setOf("TOGGLE","CYCLE","FOLLOW_SYSTEM","FLOATING_REPLY") } || "buttonLabelMode" in (n.configuration+n.boundParameters))
        } }
        val notificationOptions=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->
            n.provider in NotificationSpecs.publishers && NotificationSpecs.minimumRuntime(NotificationSpecs.parse(n))>NotificationSpecs.MIN_RUNTIME_VERSION
        } }
        val screenshots=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider==ScreenshotAction.PROVIDER } }
        val systemState=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider in SystemStateCapabilities.providers } }
        val stateConditions=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider in StateConditions.providers } }
        val sensors=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider in SensorCapabilities.providers } }
        val contentCommands = resolvedRules.any { NodeTree.walk(it.conditions + it.actions).any { n -> n.provider in ContentCommandCapabilities.providers } }
        val appInfo = resolvedRules.any { NodeTree.walk(it.conditions + it.actions).any { n -> n.provider == AppInfoAction.PROVIDER } }
        val keyChord = resolvedRules.any { NodeTree.walk(it.conditions + it.actions).any { n -> n.provider == KeyChordAction.PROVIDER } }
        val screenTools = resolvedRules.any { NodeTree.walk(it.conditions + it.actions).any { n -> n.provider in ScreenToolActions.providers } }
        val network=resolvedRules.any { NodeTree.walk(it.conditions+it.actions).any { n->n.provider in HukoriNetworkActions.providers } }
        val controlAndWallpaper = resolvedRules.any { NodeTree.walk(it.conditions + it.actions).any { n -> n.provider in ControlCapabilities.providers || n.provider == WallpaperAction.PROVIDER } }
        val vpnApplication = resolvedRules.any { rule -> NodeTree.walk(rule.conditions + rule.actions).any { node ->
            node.provider == DeviceAppControls.VPN && (SystemControls.values(node)["packageName"] as? JsonPrimitive)?.content.orEmpty().isNotEmpty()
        } }
        val globalClipboard = resolvedRules.any { rule -> NodeTree.walk(rule.conditions + rule.actions).any { node ->
            node.provider in GlobalClipboardCapabilities.providers ||
                node.provider == DeviceInteractions.WRITE && "recordHistory" in SystemControls.values(node)
        } }
        return maxOf(if (globalClipboard) GlobalClipboardCapabilities.MIN_RUNTIME_VERSION else 0, if (vpnApplication) StateTriggers.VPN_APPLICATION_RUNTIME_VERSION else 0, if (deviceAppControls) DeviceAppControls.MIN_RUNTIME_VERSION else 0, if(hasProfileTargets) ApplicationSetCapabilities.PROFILE_RUNTIME_VERSION else 0, if(contentCommands)ContentCommandCapabilities.MIN_RUNTIME_VERSION else 0, if(screenTools) ScreenToolActions.MIN_RUNTIME_VERSION else 0, if(appInfo) AppInfoAction.MIN_RUNTIME_VERSION else 0, if(keyChord) KeyChordAction.MIN_RUNTIME_VERSION else 0, if(applicationSets || actionSetReferences)ApplicationSetCapabilities.MIN_RUNTIME_VERSION else 0, if(newSources)ShortcutCapabilities.MIN_RUNTIME_VERSION else 0,if(applicationServices)ApplicationServices.MIN_RUNTIME_VERSION else 0,if(applications)ApplicationCapabilities.MIN_RUNTIME_VERSION else 0, if(domains)ExecutionDomains.MIN_RUNTIME_VERSION else 0, if(gestures)GestureCapabilities.MIN_RUNTIME_VERSION else 0,if(network)HukoriNetworkActions.MIN_RUNTIME_VERSION else 0,if(systemState)SystemStateCapabilities.MIN_RUNTIME_VERSION else 0, if(controlAndWallpaper) ControlCapabilities.MIN_RUNTIME_VERSION else 0, if(applicationActions)ApplicationActions.MIN_RUNTIME_VERSION else 0, if(stateConditions)StateConditions.MIN_RUNTIME_VERSION else 0, if(interactions)DeviceInteractions.MIN_RUNTIME_VERSION else 0, if(sensors)SensorCapabilities.MIN_RUNTIME_VERSION else 0, if(panels)NotificationPanels.MIN_RUNTIME_VERSION else 0, if(bars)SystemBars.MIN_RUNTIME_VERSION else 0, if(screenshots)ScreenshotAction.MIN_RUNTIME_VERSION else 0, if(notificationOptions)NotificationSpecs.ALERT_RUNTIME_VERSION else 0,if(input)InputActions.MIN_RUNTIME_VERSION else 0, if(notifications)NotificationSpecs.MIN_RUNTIME_VERSION else 0,if(controls)SystemControls.MIN_RUNTIME_VERSION else 0, if(connectivity) ConnectivityCapabilities.MIN_RUNTIME_VERSION else 0, if(sql) SqlCapability.MIN_RUNTIME_VERSION else 0, if(flows) FlowCapabilities.MIN_RUNTIME_VERSION else 0, if(names) ContextOutputNames.MIN_RUNTIME_VERSION else 0, if(dialogs) DialogCapabilities.MIN_RUNTIME_VERSION else 0, triggers, if(toast) ToastCapability.MIN_RUNTIME_VERSION else 0, screen)
    }
}
