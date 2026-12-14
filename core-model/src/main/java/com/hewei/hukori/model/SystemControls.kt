package com.hewei.hukori.model

import kotlinx.serialization.json.*

/** System settings and queries. Provider IDs and completion semantics are independent of UI labels. */
object SystemControls {
    const val MIN_RUNTIME_VERSION = 30
    const val UPDATE = "system.notification.update"
    const val FINISH = "system.notification.finish"
    const val POST = "system.notification.post"
    const val NOTIFICATIONS = "system.notification.query"
    const val REMOVE = "system.notification.remove"
    const val CLICK = "system.notification.click"
    const val REPLY = "system.notification.reply"
    const val BUTTON = "system.notification.button"
    const val HAS_NOTIFICATION = "system.notification.match"
    const val SEND_SMS = "system.sms.send"
    const val SMS = "system.sms.query"
    const val SMS_TEXT = "system.sms.text.match"
    const val HAS_SMS = "system.sms.match"
    const val BRIGHTNESS = "system.brightness.set"
    const val AUTO = "system.brightness.auto.control"
    const val BRIGHTNESS_MATCH = "system.brightness.match"
    const val AUTO_MATCH = "system.brightness.auto.match"
    const val VOLUME = "system.volume.set"
    const val ADJUST = "system.volume.adjust"
    const val MUTE = "system.volume.mute.control"
    const val RINGER = "system.ringer.set"
    const val DND = "system.dnd.set"
    const val VOLUME_MATCH = "system.volume.match"
    const val MUTE_MATCH = "system.volume.mute.match"
    const val RINGER_MATCH = "system.ringer.match"
    const val DND_MATCH = "system.dnd.match"
    const val WAKE = "system.screen.wake"
    const val SLEEP = "system.screen.sleep"
    const val LOCK = "system.screen.lock"
    const val TIMEOUT = "system.screen.timeout.set"
    const val SCREEN_MATCH = "system.screen.interactive.match"
    const val LOCK_MATCH = "system.screen.lock.match"
    const val TIMEOUT_MATCH = "system.screen.timeout.match"
    const val AWAKE = "system.screen.awake.control"
    const val AWAKE_MATCH = "system.screen.awake.match"
    val notificationFilters = setOf(NOTIFICATIONS, REMOVE, CLICK, BUTTON, REPLY, HAS_NOTIFICATION)
    val smsQueries = setOf(SMS, HAS_SMS)
    val pages = setOf(DeviceAppControls.REMOVE_TASKS) + notificationFilters + smsQueries + setOf(POST, UPDATE, FINISH, SEND_SMS, SMS_TEXT, NotificationHiding.HIDE) + GlobalClipboardCapabilities.pages + DeviceInteractions.pages + ApplicationActions.pages + TextCapabilities.providers + ShareContent.ID + ApplicationServices.pages + AppInfoAction.PROVIDER
    val conditions = DeviceAppControls.conditions + setOf(HAS_NOTIFICATION, SMS_TEXT, HAS_SMS, BRIGHTNESS_MATCH, AUTO_MATCH, VOLUME_MATCH,
        MUTE_MATCH, RINGER_MATCH, DND_MATCH, SCREEN_MATCH, LOCK_MATCH, TIMEOUT_MATCH, AWAKE_MATCH) + SystemBars.conditions + SensorCapabilities.conditions + NotificationPanels.conditions + GlobalClipboardCapabilities.conditions + DeviceInteractions.conditions + StateConditions.providers + TextCapabilities.conditions + ScreenTimeControls.conditions + QuickSettingsTiles.conditions + ApplicationCapabilities.conditions + SystemStateCapabilities.conditions + ApplicationServices.conditions
    val actions = DeviceAppControls.actions + setOf(POST, UPDATE, FINISH, NOTIFICATIONS, REMOVE, CLICK, BUTTON, REPLY, SEND_SMS, SMS, BRIGHTNESS, AUTO,
        VOLUME, ADJUST, MUTE, RINGER, DND, WAKE, SLEEP, LOCK, TIMEOUT, AWAKE) + SystemBars.actions + SensorCapabilities.actions + NotificationPanels.actions + NotificationHiding.providers + GlobalClipboardCapabilities.actions + DeviceInteractions.actions + ApplicationActions.providers + TextCapabilities.actions + CommandControls.providers + ScreenTimeControls.actions + QuickSettingsTiles.actions + ShareContent.ID + ApplicationCapabilities.actions + SystemStateCapabilities.actions + ApplicationServices.actions + AppInfoAction.PROVIDER
    val providers = actions + conditions
    val definitions: List<CapabilityDefinition> by lazy {
        fun text(key: String, label: String, default: String = "", multiline: Boolean = false) =
            ParameterField(key, label, defaultValue = JsonPrimitive(default), multiline = multiline)
        fun choice(key: String, label: String, vararg options: String) =
            ParameterField(key, label, ParameterType.CHOICE, defaultValue = JsonPrimitive(options.first()), choices = options.toList())
        fun matcher(key: String, label: String) = listOf(text(key, "$label（每行一条，留空不限）", multiline = true),
            choice("${key}Mode", "$label 匹配方式", "CONTAINS", "EXACT", "REGEX_CONTAINS", "REGEX_FULL"),
            choice("${key}Combination", "$label 批量条件", "ANY", "ALL"))
        val operation = choice("operation", "操作", "ENABLE", "DISABLE", "TOGGLE")
        val state = choice("state", "状态", "ON", "OFF")
        val compare = choice("compare", "比较", "GE", "EQ", "NE", "GT", "LE", "LT")
        val sim = listOf(choice("sim", "发送卡", "DEFAULT", "SLOT"), choice("slot", "SIM 卡槽", "0", "1", "2", "3", "4", "5", "6", "7"))
        val stream = choice("stream", "音量类型", "MUSIC", "RING", "NOTIFICATION", "ALARM", "VOICE_CALL", "SYSTEM")
        val unit = choice("unit", "音量单位", "PERCENT", "INDEX")
        val show = choice("showUi", "系统音量面板", "HIDE", "SHOW")
        val filter = matcher("packageName", "应用包名") + listOf(text("key", "通知 key"), text("notificationId", "通知 ID"),
            text("tag", "通知 tag"), text("channelId", "通知渠道")) + matcher("title", "标题") + matcher("text", "正文")
        val smsFilter = listOf(choice("folder", "文件夹", "INBOX", "SENT", "DRAFT", "OUTBOX", "FAILED", "QUEUED", "ALL")) +
            matcher("address", "号码") + matcher("body", "短信正文") + listOf(choice("read", "阅读状态", "ANY", "UNREAD", "READ"),
                choice("sim", "SIM 筛选", "ANY", "DEFAULT", "SLOT"), choice("slot", "SIM 卡槽", "0", "1", "2", "3", "4", "5", "6", "7"),
                text("after", "起始 Unix 毫秒（留空不限）"), text("before", "结束 Unix 毫秒（留空不限）"), text("limit", "最多读取条数（1–1000）", "100"))
        fun item(id: String, name: String, category: String, fields: List<ParameterField>, description: String = "") = CapabilityDefinition(
            id = "builtin.$id", kind = if(id in conditions) CapabilityKind.CONDITION else CapabilityKind.ACTION, name = name,
            category = category, description = description.ifBlank { if(id in conditions) "按真实状态判断；读取失败或结果不完整时报告不可用" else "系统接口成功返回后继续执行；取消不恢复已提交的状态" },
            icon = "material:" + when(category) { "通知" -> "Notifications"; "短信" -> "Sms"; "亮度" -> "Brightness6"; "音量" -> "VolumeUp"; else -> "PhoneAndroid" },
            keywords = listOf(name, category, "系统") + if(id == RINGER_MATCH) listOf("响铃", "铃声", "振动", "震动", "静音") else emptyList(), parameters = fields, script = ScriptNode(provider = id, timeoutMs = if(id==SEND_SMS)90_000 else 30_000), createdAt = 0,
            outputs = if(id in conditions) "result：Boolean" else "result：Map，提交状态或查询结果")
        buildList {
            add(item(POST, "发布通知", "通知", listOf(text("title", "标题"), text("text", "正文", multiline = true),
                choice("channel", "通知渠道", "NORMAL", "SILENT"), choice("ongoing", "持续通知", "OFF", "ON"),text("spec","通知配置")), "发布原生通知，可配置正文和按钮动作、实时进度及消息"))
            add(item(UPDATE,"更新通知","通知",listOf(text("spec","通知配置",Wire.json.encodeToString(NotificationSpec()))),"只更新仍存在的通知；使用相同业务标识定位"))
            add(item(FINISH,"结束实时通知","通知",listOf(text("spec","通知配置",Wire.json.encodeToString(NotificationSpec()))),"结束实时订阅并保留结果通知，或移除通知"))
            for((id,name) in listOf(NOTIFICATIONS to "查询通知", REMOVE to "移除通知", CLICK to "点击通知", BUTTON to "点击通知按钮", REPLY to "回复通知", HAS_NOTIFICATION to "存在匹配通知")) {
                val extra = when(id) { NOTIFICATIONS -> listOf(text("limit", "最多返回条数（1–1000）", "100"))
                    REMOVE -> listOf(choice("selection", "匹配项", "LATEST", "ALL"), choice("allowUnfiltered", "不填筛选时移除", "DENY", "ALLOW"))
                    CLICK, BUTTON, REPLY -> listOf(choice("selection", "匹配项", "LATEST", "ALL")); else -> emptyList() }
                add(item(id,name,"通知",filter + extra + if(id in setOf(BUTTON,REPLY)) listOf(choice("buttonBy", "按钮选择", "LABEL", "INDEX", "FLOATING_REPLY"),
                    text("buttonLabel", "按钮标签",multiline=true), choice("buttonLabelMode","按钮标签匹配方式","EXACT","CONTAINS","REGEX_CONTAINS","REGEX_FULL"),
                    choice("buttonLabelCombination","按钮标签批量条件","ANY","ALL"), text("buttonIndex", "按钮序号（从 1 开始）", "1")) +
                    if(id==REPLY) listOf(text("replyText","回复内容",multiline=true),text("replyKey","输入键（多个输入时必填）")) else emptyList() else emptyList()))
            }
            add(item(SEND_SMS,"发送短信","短信",listOf(text("address","接收号码"),text("body","短信正文",multiline=true))+sim,
                "等待各分段发送结果，不代表送达；未知结果不重发"))
            add(item(SMS,"查询历史短信","短信",smsFilter,"按时间从新到旧读取有界结果，返回完整性标记；不修改短信"))
            add(item(HAS_SMS,"存在匹配短信","短信",smsFilter))
            add(item(SMS_TEXT,"短信内容匹配","短信",listOf(text("content","短信文本或查询结果引用",multiline=true))+matcher("body","匹配内容")))
            add(item(BRIGHTNESS,"设置亮度","亮度",listOf(choice("operation","操作","SET","INCREASE","DECREASE"),text("value","亮度百分比","50"),choice("auto","自动亮度处理","DISABLE","KEEP"))))
            add(item(AUTO,"自动亮度开关","亮度",listOf(operation)))
            add(item(BRIGHTNESS_MATCH,"系统亮度比较","亮度",listOf(compare,text("value","亮度百分比","50"))))
            add(item(AUTO_MATCH,"自动亮度状态","亮度",listOf(state)))
            add(item(VOLUME,"设置音量","音量",listOf(stream,unit,text("value","音量","50"),show)))
            add(item(ADJUST,"增减音量","音量",listOf(stream.copy(choices=stream.choices+"FOLLOW_SYSTEM"),choice("direction","方向","INCREASE","DECREASE"),text("steps","档位数","1"),show)))
            add(item(MUTE,"静音开关","音量",listOf(stream,operation,show)))
            val ringer=choice("mode","铃声模式","NORMAL","VIBRATE","SILENT")
            val dnd=choice("mode","勿扰模式","OFF","PRIORITY","ALARMS","NONE")
            add(item(RINGER,"设置铃声模式","音量",listOf(ringer.copy(choices=ringer.choices+"CYCLE"))))
            add(item(DND,"设置勿扰模式","音量",listOf(dnd.copy(choices=dnd.choices+"TOGGLE"),choice("toggleMode","开启时的勿扰模式","PRIORITY","ALARMS","NONE")),"控制系统全局勿扰模式"))
            add(item(VOLUME_MATCH,"音量比较","音量",listOf(stream,unit,compare,text("value","音量","50"))))
            add(item(MUTE_MATCH,"静音状态","音量",listOf(stream,state)))
            add(item(RINGER_MATCH,"铃声模式","音量",listOf(ringer),"判断正常 / 振动 / 静音模式，不表示正在来电响铃或马达正在振动。"))
            add(item(DND_MATCH,"勿扰模式","音量",listOf(dnd)))
            for((id,name) in listOf(WAKE to "亮屏", SLEEP to "息屏", LOCK to "锁屏")) add(item(id,name,"屏幕",emptyList()))
            add(item(TIMEOUT,"设置自动息屏时间","屏幕",listOf(text("seconds","秒数","30")),"设置当前用户的自动息屏时间；实际息屏还受设备策略、省电和常亮状态影响"))
            add(item(SCREEN_MATCH,"屏幕交互状态","屏幕",listOf(state),"判断主屏是否处于系统交互状态；息屏运行时面板关闭，仍可能处于交互状态"))
            add(item(LOCK_MATCH,"锁定状态","屏幕",listOf(choice("lockKind","锁定含义","KEYGUARD","DEVICE"),state),"锁屏界面显示和设备需要身份认证是两种状态"))
            add(item(TIMEOUT_MATCH,"自动息屏时间比较","屏幕",listOf(compare,text("seconds","秒数","30")),"比较当前用户设置的自动息屏秒数；实际息屏还受设备策略、省电和常亮状态影响"))
            add(item(AWAKE,"屏幕常亮","屏幕",listOf(operation,choice("duration","持续方式","INDEFINITE","TIMED"),text("seconds","持续秒数","300"),
                choice("afterSleep","息屏后","END","RESUME")),"应弦全局常亮开关，任意指令可关闭；保留模式在主屏恢复交互时继续，定时不重新计时，不主动亮屏"))
            add(item(AWAKE_MATCH,"屏幕常亮状态","屏幕",listOf(choice("awakeKind","判断内容","ENABLED","ACTIVE"),state),"仅判断应弦常亮开关：已启用表示配置仍有效，正在保持亮屏表示主屏可交互且持有常亮锁；状态无法确认时报告不可用"))
            addAll(DeviceAppControls.definitions)
            addAll(SystemBars.definitions)
            addAll(SensorCapabilities.definitions)
            addAll(StateConditions.definitions)
            addAll(SystemStateCapabilities.definitions)
            addAll(NotificationPanels.definitions)
            addAll(DeviceInteractions.definitions)
            addAll(GlobalClipboardCapabilities.definitions)
            addAll(ApplicationActions.definitions)
            add(AppInfoAction.definition)
            addAll(ApplicationServices.definitions)
            addAll(NotificationHiding.definitions)
            add(ShareContent.definition)
            addAll(TextCapabilities.definitions)
            addAll(CommandControls.definitions)
            addAll(ScreenTimeControls.definitions)
            addAll(QuickSettingsTiles.definitions)
            addAll(ApplicationCapabilities.definitions)

        }
    }
    fun definition(provider: String) = definitions.firstOrNull { it.script?.provider == provider }
    fun values(node: ScriptNode) = (requireNotNull(definition(node.provider)).parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters).filterNot { (key,value)->key=="spec" && (value==JsonNull || value is JsonPrimitive && value.content.isBlank()) }
    fun parse(node: ScriptNode, deferred: Boolean = false, content: Any? = null, template: Boolean = false): SystemControlPlan {
        if (node.provider in DeviceAppControls.providers) return DeviceAppControls.parse(node, deferred, template)
        if (node.provider == ShareContent.ID) return ShareContent.parse(node, deferred, template)
        if (node.provider in TextCapabilities.providers) return TextCapabilities.parse(node, deferred, template)
        if (node.provider in CommandControls.providers) return CommandControls.parse(node, deferred, template)
        if (node.provider in ScreenTimeControls.providers) return ScreenTimeControls.parse(node, deferred)
        if (node.provider in QuickSettingsTiles.providers) return QuickSettingsTiles.parse(node, deferred, template)
        if (node.provider == AppInfoAction.PROVIDER) return AppInfoAction.plan(node, deferred, template)
        if (node.provider in ApplicationServices.providers) return ApplicationServices.parse(node, deferred, template)
        if (node.provider in SystemStateCapabilities.providers) return SystemStateCapabilities.parse(node, deferred, template)
        if (node.provider in ApplicationActions.providers) return ApplicationActions.parse(node, deferred, template)
        if (node.provider in GlobalClipboardCapabilities.providers) return GlobalClipboardCapabilities.parse(node, deferred, template)
        if (node.provider in DeviceInteractions.providers) return DeviceInteractions.parse(node, deferred, template, content)
        if (node.provider in ApplicationCapabilities.providers) return ApplicationCapabilities.parse(node,deferred,template)
        if (node.provider in NotificationPanels.providers) return NotificationPanels.parse(node)
        if (node.provider in NotificationHiding.providers) return NotificationHiding.parse(node, deferred, template)
        if (node.provider in SystemBars.providers) return SystemBars.parse(node, deferred)
        if (node.provider in StateConditions.providers) return StateConditions.parse(node, deferred, template)
        if (node.provider in SensorCapabilities.providers) return SensorCapabilities.parse(node, deferred, template)
        val definition = requireNotNull(definition(node.provider)) { "未知系统能力" }
        if(node.provider in NotificationSpecs.publishers && (values(node)["spec"]!=null || node.provider!=POST)) {
            val spec=NotificationSpecs.parse(node);NotificationSpecs.validate(spec)
            return SystemControlPlan(node.provider,node.id,emptyMap(),spec)
        }
        val raw=values(node)
        require(raw.keys.all { key -> definition.parameters.any { it.key == key } }) { "未知系统能力参数" }
        val values=raw.mapValues { (key,value) ->
            require(value is JsonPrimitive && value.isString && value.content.length<=32768) { "$key 需要文本" }; value.content
        }
        definition.parameters.filter { it.type == ParameterType.CHOICE }.forEach { require(values[it.key] in it.choices) { "${it.label}无效" } }
        val plan=SystemControlPlan(node.provider, node.id, values, content)
        fun number(key:String,min:Double,max:Double,integer:Boolean=false,optional:Boolean=false) {
            val v=values[key] ?: return
            if(optional && v.isBlank() || deferred && InputReferences.mayDeferValidation(v)) return
            val n=v.toDoubleOrNull();require(n!=null && n.isFinite() && n in min..max && (!integer || v.toLongOrNull()!=null)) { "$key 应在 $min 至 $max 之间${if(integer)"，且为整数" else ""}" }
        }
        number("value",0.0,if(values["unit"]=="INDEX")1000.0 else 100.0,values["unit"]=="INDEX")
        number("steps",1.0,100.0,true);number("limit",1.0,1000.0,true);if(values["buttonBy"]=="INDEX")number("buttonIndex",1.0,128.0,true)
        if(node.provider != AWAKE || values["operation"]!="DISABLE" && values["duration"] == "TIMED") number("seconds",1.0,2_147_483.0,true)
        number("after",0.0,9_007_199_254_740_991.0,true,true);number("before",0.0,9_007_199_254_740_991.0,true,true)
        number("notificationId",Int.MIN_VALUE.toDouble(),Int.MAX_VALUE.toDouble(),true,true)
        if(!deferred || listOf("after","before").none { InputReferences.mayDeferValidation(values[it].orEmpty()) }) {
            val after=values["after"]?.toLongOrNull(); val before=values["before"]?.toLongOrNull()
            require(after==null || before==null || after<=before) { "起始时间不能晚于结束时间" }
        }
        if(!template && node.provider==SEND_SMS) for(key in listOf("address","body")) require(!values[key].isNullOrBlank()) { "号码和短信正文不能为空" }
        if(!template && node.provider in setOf(BUTTON,REPLY) && values["buttonBy"]=="LABEL") require(!values["buttonLabel"].isNullOrBlank()) { "请填写按钮标签" }
        for(key in plan.matcherKeys) {
            val patterns=plan.text(key).lines().filter(String::isNotBlank)
            require(patterns.size<=128) { "匹配内容最多 128 行" }
            if(plan.text("${key}Mode").startsWith("REGEX")) patterns.filterNot { deferred && InputReferences.mayDeferValidation(it) }.forEach { Regex(it) }
        }
        if(!template && node.provider==REMOVE && values["allowUnfiltered"]!="ALLOW") require(listOf("packageName","key","notificationId","tag","channelId","title","text").any { !values[it].isNullOrBlank() }) { "移除通知需要筛选条件，或明确允许不填筛选" }
        if(node.provider==REPLY) {
            require(values["buttonBy"]!="FLOATING_REPLY") { "浮窗入口不代表发送回复" }
            if(!template) require(!values["replyText"].isNullOrBlank()) { "请输入回复内容" }
        }
        return plan
    }
    fun resolve(node: ScriptNode, source: InputReferences.Source): SystemControlPlan {
        if (node.provider == AppInfoAction.PROVIDER) {
            val spec = AppInfoAction.resolve(AppInfoAction.parse(node), source)
            return AppInfoAction.plan(node.copy(configuration = AppInfoAction.configuration(spec), boundParameters = emptyMap(), component = null))
        }
        if (node.provider in ApplicationServices.providers) return ApplicationServices.resolve(node, source)
        if (node.provider in ApplicationActions.providers) return ApplicationActions.resolve(node, source)
        var content: Any?=null
        val fields=definition(node.provider)!!.parameters.associateBy { it.key }
        val raw=values(node)
        val result=raw.mapValues { (key,value) ->
            if(fields[key]?.type!=ParameterType.TEXT || !GlobalClipboardCapabilities.activeField(node.provider,key,raw) || !DeviceInteractions.activeField(node.provider,key,raw) || !StateConditions.activeField(node.provider,key,raw) || !DeviceAppControls.activeField(node.provider,key,raw) || !SystemStateCapabilities.activeField(node.provider,key,raw)) value else {
                val resolved=InputReferences.resolve((value as JsonPrimitive).content,source).value
                if(key=="image" && node.provider==DeviceInteractions.WRITE) { content=DeviceInteractions.imageReference(resolved); JsonPrimitive(content as String) }
                else if(key=="content" && node.provider==SMS_TEXT) { content=resolved; value }
                else if (node.provider in DeviceAppControls.actions && key in setOf("packages", "excludedPackages") && resolved is List<*>) {
                    require(resolved.size <= ApplicationActions.MAX_PACKAGES) { "应用目标引用超过预算" }
                    JsonPrimitive(resolved.joinToString("\n") { require(it is String && ApplicationActions.validPackage(it)) { "应用引用需要有效包名" }; it })
                }
                else if(node.provider in ApplicationPackageTargets.providers && key in setOf("packageName", "applicationSetIds") && resolved is List<*>) {
                    require(resolved.size <= if(key == "packageName") 64 else ApplicationSetCapabilities.MAX_ACTION_SET_IDS) { "应用目标引用超过预算" }
                    JsonPrimitive(resolved.joinToString("\n") { require(it is String) { "应用目标引用需要文本列表" }; it })
                }
                else { require(resolved is String || resolved is Number) { "$key 的引用结果需要文本或数字" };JsonPrimitive(resolved.toString()) }
            }
        }
        return parse(node.copy(configuration=result,boundParameters=emptyMap()), content=content)
    }
    fun label(key:String,value:String):String = when(key) {
        "display" -> if(value=="ALL")"全部显示" else "主显示"
        "combination" -> if(value=="ALL")"全部满足" else "任一满足"
        "alerting" -> if(value=="KEEP")"保持原设置" else "禁止声音与振动"
        "restoreScope" -> if(value=="ID")"指定隐藏标识" else "当前用户全部规则"
        "slot" -> "SIM ${value.toInt()+1}"
        "state" -> if(value=="ON")"是" else "否"
        "unit" -> if(value=="INDEX")"原生档位" else "百分比"
        "buttonBy" -> when(value) { "INDEX"->"按钮序号";"FLOATING_REPLY"->"ColorOS 浮窗回复";else->"按钮标签" }
        "selection" -> if(value=="ALL")"全部匹配项" else "最新匹配项"
        "read" -> when(value) { "ANY"->"不限";"READ"->"已读";else->"未读" }
        "sim" -> when(value) { "ANY"->"所有 SIM";"DEFAULT"->"默认短信卡";else->"指定卡槽" }
        "channel" -> if(value=="SILENT")"静默" else "普通"
        else -> if(key.endsWith("Combination"))if(value=="ANY")"任一满足" else "全部满足" else labels[value] ?: value
    }
    private val labels=mapOf("FOLLOW_SYSTEM" to "跟随系统当前选择","CYCLE" to "循环切换","ENABLE" to "开启","DISABLE" to "关闭","TOGGLE" to "切换","ON" to "是","OFF" to "否 / 关闭",
        "SET" to "设置","INCREASE" to "增加","DECREASE" to "减少","KEEP" to "保留自动亮度","DEFAULT" to "默认短信卡","SLOT" to "指定卡槽",
        "ANY" to "任一满足 / 不限","ALL" to "全部","EXACT" to "等于","CONTAINS" to "包含","REGEX_CONTAINS" to "正则包含","REGEX_FULL" to "正则全匹配",
        "LATEST" to "最新匹配项","ALLOW" to "允许","DENY" to "不允许","LABEL" to "标签","INDEX" to "原生档位 / 序号","NORMAL" to "普通","SILENT" to "静默 / 静音",
        "PERCENT" to "百分比","MUSIC" to "媒体","RING" to "铃声","NOTIFICATION" to "通知","ALARM" to "闹钟","VOICE_CALL" to "通话","SYSTEM" to "系统",
        "SHOW" to "显示","HIDE" to "隐藏","VIBRATE" to "振动","PRIORITY" to "优先通知","ALARMS" to "仅闹钟","NONE" to "完全勿扰",
        "INBOX" to "收件箱","SENT" to "已发送","DRAFT" to "草稿","OUTBOX" to "发件箱","FAILED" to "发送失败","QUEUED" to "待发送","UNREAD" to "未读","READ" to "已读",
        "GE" to "大于等于","EQ" to "等于","NE" to "不等于","GT" to "大于","LE" to "小于等于","LT" to "小于",
        "KEYGUARD" to "锁屏界面显示","DEVICE" to "需要设备身份认证","INDEFINITE" to "无限期","TIMED" to "定时","END" to "结束常亮","RESUME" to "保留，亮屏时恢复","ENABLED" to "已启用","ACTIVE" to "正在保持亮屏")
}

data class SystemControlPlan(val provider:String, val nodeId:String, val values:Map<String,String>, val content:Any?=null) {
    val matcherKeys = values.keys.filterNot { provider in NotificationHiding.providers }.filter { "${it}Mode" in values }
    private val matchers = matcherKeys.associateWith { key ->
        val mode=text("${key}Mode");val patterns=text(key).lines().filter(String::isNotBlank)
        val compiled:List<Regex?> = if(mode.startsWith("REGEX")) patterns.map { if(InputReferences.mayDeferValidation(it)) null else Regex(it) } else emptyList();
        { value:String ->
            fun match(index:Int)=when(mode) { "EXACT"->value==patterns[index];"CONTAINS"->value.contains(patterns[index]);"REGEX_CONTAINS"->(compiled[index]?:Regex(patterns[index])).containsMatchIn(value);else->(compiled[index]?:Regex(patterns[index])).matches(value) }
            patterns.isEmpty() || if(text("${key}Combination")=="ALL") patterns.indices.all(::match) else patterns.indices.any(::match)
        }
    }
    fun text(key:String,default:String="")=values[key]?:default
    fun number(key:String)=text(key).toDouble()
    fun int(key:String)=text(key).toInt()
    fun matches(key:String,value:String)=matchers[key]?.invoke(value) ?: (text(key).isEmpty() || text(key)==value)
    fun compare(actual:Double, expected:Double=number("value"))=when(text("compare")) { "EQ"->actual==expected;"NE"->actual!=expected;"GT"->actual>expected;"GE"->actual>=expected;"LT"->actual<expected;"LE"->actual<=expected;else->error("未知比较") }
    fun state(actual:Boolean)=actual==(text("state")=="ON")
    fun target(actual:()->Boolean)=when(text("operation")) { "ENABLE"->true;"DISABLE"->false;"TOGGLE"->!actual();else->error("未知操作") }
}
