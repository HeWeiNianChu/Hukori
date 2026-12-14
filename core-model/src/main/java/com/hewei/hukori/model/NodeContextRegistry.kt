package com.hewei.hukori.model

enum class ContextNameEditor { PRIMARY, FIXED, SELECTION, INLINE }

/** Output contracts shared by the node reference UI and native event bindings. */
data class ContextFieldDescriptor(val key: String, val description: String, val type: String,
    val nullable: Boolean = false, val example: String = "", val originalKey: String = key,
    val editor: ContextNameEditor = ContextNameEditor.FIXED) {
    val expression get() = "{$key}"
}
object NodeContextRegistry {
    private fun field(key: String, description: String, type: String = "String", nullable: Boolean = false, example: String = "") =
        ContextFieldDescriptor(key, description, type, nullable, example)
    private val descriptions = mapOf(
        "packageName" to "应用包名", "pkgName" to "应用包名（与 packageName 相同）", "appName" to "应用名称", "uid" to "应用在此用户下的完整 UID", "appId" to "应用 ID（UID 中的应用部分）",
        "operation" to "监控项目（LOCATION / CAMERA / MICROPHONE）",
        "event" to "本次事件类型", "componentName" to "Activity 组件名", "activityClass" to "Activity 完整类名", "taskId" to "任务 ID", "displayId" to "显示器 ID", "activityIntentUri" to "Activity 启动 Intent URI",
        "displayScopes" to "发生变化的显示范围", "visibleActivityCount" to "可见 Activity 数量", "processName" to "进程名称", "pid" to "进程 PID", "startSequence" to "进程启动序号", "packages" to "进程关联的包名",
        "key" to "事件对象的标识", "notificationId" to "通知 ID", "tag" to "通知标记", "channelId" to "通知渠道", "title" to "通知标题", "text" to "文本内容", "oldNotification" to "变化前的通知", "newNotification" to "变化后的通知",
        "reason" to "变化原因", "reasonGroup" to "移除原因分类", "foregroundService" to "是否前台服务通知", "ongoing" to "是否持续通知", "oldVersionCode" to "变化前的版本号", "versionCode" to "当前版本号",
        "clientId" to "音频焦点请求标识", "focusChange" to "当前音频焦点变化", "oldFocusChange" to "此前音频焦点变化", "activePlayers" to "正在播放的播放器数量", "oldPackageName" to "此前窗口焦点应用", "newPackageName" to "当前窗口焦点应用",
        "enabled" to "变化后的开启或连接状态", "previousEnabled" to "变化前的开启或连接状态", "oldState" to "此前状态", "newState" to "当前状态", "oldLevel" to "此前数值", "level" to "当前数值", "rssi" to "信号强度（dBm）",
        "ssid" to "Wi-Fi 名称", "bssid" to "Wi-Fi 接入点地址", "deviceName" to "设备名称", "deviceAddress" to "设备地址", "mode" to "具体模式", "cameraId" to "摄像头 ID", "slotIndex" to "SIM 卡槽（从 0 开始）", "subscriptionId" to "订阅 ID", "defaultDataSim" to "是否默认上网卡",
        "temperature" to "电池温度（摄氏度）", "oldTemperature" to "此前电池温度（摄氏度）", "temperatureTenths" to "电池温度（十分之一摄氏度）", "oldTemperatureTenths" to "此前温度（十分之一摄氏度）", "plugType" to "供电类型", "oldPlugType" to "此前供电类型",
        "kind" to "连接类型", "productName" to "设备产品名称", "manufacturerName" to "设备制造商", "vendorId" to "设备厂商 ID", "productId" to "设备产品 ID", "metadataTruncated" to "设备信息是否截断",
        "sourceAppName" to "写入应用名称，无法确认时为空", "foregroundPackage" to "捕获时前台应用包名，无法确认时为空", "foregroundAppName" to "捕获时前台应用名称，无法确认时为空", "historyEntryId" to "已关联的历史条目 ID，未保存或尚未关联时为空", "sensitive" to "是否带系统敏感内容标记", "historySelfWrite" to "是否为按当前设置忽略的全局剪贴板回写",
        "contentChanged" to "本次写入是否改变内容", "cleared" to "是否清空剪贴板", "oldText" to "此前剪贴板首条文本", "sourcePackage" to "写入剪贴板的应用包名", "itemCount" to "剪贴板条目数量", "mimeTypes" to "剪贴板内容类型", "items" to "剪贴板条目，含 text、html、uri、intent",
        "bootId" to "本次开机标识", "orientation" to "当前设备方向", "oldOrientation" to "此前设备方向", "thresholdMillis" to "设定时长（毫秒）", "durationMillis" to "已亮屏时长（毫秒）", "reachedElapsedMillis" to "达到时长时的开机计时（毫秒）",
        "firstInBoot" to "是否本次开机首次解锁", "deviceType" to "音频设备类型", "address" to "耳机设备地址", "name" to "耳机名称", "method" to "身份验证方式", "result" to "验证结果", "change" to "凭据变更类型", "oldType" to "此前凭据类型", "newType" to "当前凭据类型",
        "action" to "广播 Action", "broadcastMode" to "广播阶段：RECEIVER 普通接收 / PRIVILEGED 接受发送", "senderPackage" to "发送方包名（平台未提供时为空）", "senderUid" to "发送方 UID（平台未提供时为空）", "targetPackage" to "目标包名", "extras" to "已采集的广播附加字段", "namespace" to "系统设置命名空间", "oldValue" to "此前设置值", "newValue" to "当前设置值", "oldExists" to "此前设置是否存在", "newExists" to "当前设置是否存在",
    )
    private val numbers = setOf("uid", "appId", "taskId", "displayId", "visibleActivityCount", "pid", "startSequence", "notificationId", "oldVersionCode", "versionCode", "focusChange", "oldFocusChange", "activePlayers", "oldLevel", "level", "rssi", "slotIndex", "subscriptionId", "temperatureTenths", "oldTemperatureTenths", "plugType", "oldPlugType", "vendorId", "productId", "itemCount", "thresholdMillis", "durationMillis", "reachedElapsedMillis", "deviceType", "senderUid")
    private val booleans = setOf("foregroundService", "ongoing", "enabled", "previousEnabled", "oldState", "newState", "defaultDataSim", "metadataTruncated", "contentChanged", "cleared", "sensitive", "historySelfWrite", "firstInBoot", "oldExists", "newExists")
    private val arrays = setOf("packages", "displayScopes", "mimeTypes", "items")
    private fun describe(key: String) = field(key, descriptions.getValue(key), when(key) {
        in numbers -> "Integer"; in booleans -> "Boolean"; in arrays -> "List"; "oldNotification", "newNotification", "extras" -> "Map"
        "temperature", "oldTemperature" -> "Decimal"; else -> "String"
    }, nullable = true, example = when(key) { "packageName", "pkgName" -> "com.example.app"; "appName" -> "示例应用"; "uid" -> "1010123"; "appId" -> "10123"; "title", "text" -> "示例文本"; else -> "" })
    val common = listOf(field("eventId", "本次事件唯一标识"), field("eventProvider", "事件来源标识"), field("userId", "Android 用户 ID", "Integer"),
        field("triggerIds","本次命中的触发器 ID","List"), field("triggerTags","本次命中的触发器标签","List"),
        field("eventTime", "事件时间（Unix 毫秒）", "Long"), field("eventTruncated", "事件数据是否截断", "Boolean"))
    fun eventFields(provider: String): List<ContextFieldDescriptor> {
        if(provider==NfcTriggers.ID)return listOf(field("uid","标签 UID（十六进制，不是 Android UID）"))+common
        if(provider==VariableTriggers.ID)return listOf(field("name","变更后的变量名称"),field("oldName","变更前的变量名称"),
            field("operation","ADD / UPDATE / DELETE / RENAME"),field("revision","变量提交序号","Long")) +
            listOf("old","new").flatMap { prefix -> listOf(field("${prefix}Exists","变量是否存在","Boolean"),field("${prefix}IsSet","是否已赋值","Boolean"),
                field("${prefix}Type","变量类型"),field("${prefix}ValueStatus","AVAILABLE / MISSING / UNSET / SECRET / OBJECT / OVERSIZE"),field("${prefix}Value","提交时的值；不可用时为 null","Any",nullable=true)) } + common
        if(provider in FileMediaTriggers.ids) return FileMediaTriggers.contextFields(provider) + common
        if(provider in ExternalTriggers.ids) return ExternalTriggers.contextFields(provider) + common
        if(provider in TelephonyTriggers.ids) return TelephonyTriggers.contextFields(provider) + common
        if(provider in KeyTriggers.ids) return listOf(
            field("gesture", "本次手势：DOWN / UP / SINGLE / DOUBLE / LONG"),
            field("keyCode", "最后一个键的 Android 代码；鼠标按钮为空", "Integer", true),
            field("button", "最后一个鼠标按钮的位标记；键盘为空", "Integer", true),
            field("members", "有序步骤及组合成员", "List<Map>"),
            field("deviceIds", "本次输入设备 ID", "List<Integer>"), field("displayId", "输入显示器 ID", "Integer"),
            field("durationMillis", "最后一次完整按住的时长（毫秒）", "Long"),
            field("inputTime", "原输入的单调时钟时间（毫秒）", "Long"),
            field("intercepted", "本次输入是否实际由此来源拦截", "Boolean")) + common
        if(provider == ScreenshotTriggers.ID) return listOf(
            field("stage", "触发阶段：REQUESTED（发起）或 SAVED（保存成功）"),
            field("screenshotType", "截图类型：FULL、REGION、LONG；无法确认时为 UNKNOWN"),
            describe("packageName"), describe("pkgName"), describe("appName"), describe("uid"), describe("appId"), describe("displayId"),
            field("screenshotUri", "正式保存的截图内容 URI；发起阶段为空", nullable = true),
            field("fileName", "截图文件名；发起阶段为空", nullable = true),
            field("width", "截图宽度（像素）", "Integer", true), field("height", "截图高度（像素）", "Integer", true),
            field("captureTime", "图片采集时间（Unix 毫秒），无法确认时为空", "Long", true),
            field("requestId", "本次系统截图导出请求标识，无法确认时为空", nullable = true)) + common
        if(provider == ScreenContent.WATCH) return listOf(field("screen","采集时的屏幕内容快照，coverage 记录节点范围与完成情况","Map"),field("screenJson","屏幕内容 JSON"),field("matchedNodes","命中节点详情","List<Map>"),field("text","命中文本"),field("occurrence","出现、消失或内容变化"),field("complete","是否完整读取所选窗口的全部节点","Boolean"),field("queryComplete","是否完整读取本次配置的节点范围","Boolean"),field("displayId","显示屏 ID","Integer")) + common
        if(provider in TimeTriggers.ids) return listOf(
            field("scheduledAt","计划触发时间（Unix 毫秒）","Long"), field("actualAt","闹钟实际送达时间（Unix 毫秒）","Long"),
            field("latenessMs","闹钟送达延迟（毫秒）","Long"), field("engineReceivedAt","向引擎交付时间（Unix 毫秒）","Long"),
            field("occurrenceIndex","本区间内的触发序号，从 1 开始","Integer"), field("occurrenceCount","本区间计划次数","Integer"),
            field("windowDate","区间起始日期"),field("zoneId","调度使用的本地时区")) + common
        if(provider == TouchIdleTriggers.ID) return listOf(
            field("idleMillis", "已观察到的无触摸时长（uptime 毫秒，不含深度睡眠）", "Long"),
            field("thresholdMillis", "配置的触发时长（毫秒）", "Long"),
            field("baselineUptimeMillis", "本段计时起点（uptime 毫秒）", "Long"),
            field("lastTouchUptimeMillis", "启用后最近触摸的 uptime 毫秒；尚无触摸时为空", "Long", true),
            field("displayIds", "参与计时的物理屏幕标识", "List<String>")) + common
        val keys = when(provider) {
            ApplicationTriggers.PRIVACY -> "operation"
            ApplicationTriggers.ACTIVITY -> "componentName activityClass taskId displayId activityIntentUri"
            ApplicationTriggers.VISIBILITY -> "displayScopes visibleActivityCount"
            ApplicationTriggers.PROCESS, ApplicationTriggers.RUNNING -> "processName pid startSequence packages"
            ApplicationTriggers.NOTIFICATION -> "key notificationId tag channelId title text oldNotification newNotification reason reasonGroup foregroundService ongoing"
            ApplicationTriggers.TASK -> "taskId"
            ApplicationTriggers.PACKAGE -> "oldVersionCode versionCode"
            ApplicationTriggers.AUDIO_FOCUS -> "clientId focusChange oldFocusChange reason"
            ApplicationTriggers.PLAYBACK -> "activePlayers"
            ApplicationTriggers.WINDOW_FOCUS -> "displayId oldPackageName newPackageName"
            StateTriggers.WIFI_SIGNAL -> "oldLevel level rssi"
            StateTriggers.WIFI_CONNECTION -> "enabled oldState newState ssid bssid"
            StateTriggers.BLUETOOTH_CONNECTION -> "enabled oldState newState deviceName deviceAddress"
            StateTriggers.VPN -> "enabled oldState newState packageName"
            StateTriggers.DND -> "enabled oldState newState mode"
            StateTriggers.TORCH -> "enabled oldState newState cameraId"
            StateTriggers.MOBILE_DATA -> "enabled oldState newState slotIndex subscriptionId defaultDataSim"
            in StateTriggers.ids -> "enabled oldState newState"
            DeviceTriggers.BATTERY_LEVEL -> "level oldLevel"
            DeviceTriggers.BATTERY_TEMPERATURE -> "temperature oldTemperature temperatureTenths oldTemperatureTenths"
            DeviceTriggers.POWER -> "enabled previousEnabled plugType oldPlugType"
            DeviceTriggers.USB -> "enabled previousEnabled kind deviceName productName manufacturerName vendorId productId metadataTruncated"
            DeviceTriggers.CLIPBOARD -> "contentChanged cleared text oldText sourcePackage sourceAppName foregroundPackage foregroundAppName historyEntryId sensitive historySelfWrite itemCount mimeTypes items"
            DeviceTriggers.IME -> "enabled previousEnabled displayId"
            DeviceTriggers.BOOT -> "bootId"
            ScreenTriggers.ORIENTATION -> "oldOrientation orientation displayId"
            ScreenTriggers.STATE -> "enabled displayId"
            ScreenTriggers.DURATION -> "mode thresholdMillis durationMillis reachedElapsedMillis displayId"
            ScreenTriggers.UNLOCK -> "firstInBoot bootId"
            ScreenTriggers.HEADSET -> "enabled kind deviceType address name"
            Providers.AUTHENTICATION -> "method result"
            Providers.CREDENTIAL -> "change oldType newType"
            Providers.BROADCAST -> "action broadcastMode senderPackage senderUid targetPackage extras"
            Providers.SETTING -> "namespace key oldValue newValue oldExists newExists"
            else -> ""
        }
        val app = if(provider in ApplicationTriggers.ids) "packageName pkgName appName uid appId event " else ""
        return (app + keys).split(' ').filter(String::isNotBlank).distinct().map(::describe) + common
    }
    fun fields(fragment: NodeFragment, definition: CapabilityDefinition? = null): List<ContextFieldDescriptor> {
        val overrides=fragment.trigger?.contextKeyOverrides ?: fragment.node!!.contextKeyOverrides
        return rawFields(fragment, definition).map { field ->
            if(field.editor == ContextNameEditor.FIXED) field.copy(key=ContextOutputNames.effective(field.key, overrides)) else field
        }
    }
    fun rawFields(fragment: NodeFragment, definition: CapabilityDefinition? = null): List<ContextFieldDescriptor> =
        producerFields(fragment, definition).mapIndexed { index, field ->
            if(fragment.node != null && index == 0) field.copy(editor=ContextNameEditor.PRIMARY) else field
        }
    private fun producerFields(fragment: NodeFragment, definition: CapabilityDefinition?): List<ContextFieldDescriptor> {
        val spec = definition?.trigger ?: fragment.trigger?.spec
        if(spec != null) {
            if(spec.provider != Providers.HOOK) return eventFields(spec.provider)
            return common + listOf(field("packageName", "目标应用包名"), field("processName", "目标进程名"), field("method", "目标方法名"),
                field("phase", "方法调用前或调用后"), field("args", "本次方法参数快照", "List", true), field("result", "本次方法返回值", "Object", true), field("throwable", "方法异常信息", "String", true)) +
                spec.hook?.expressions.orEmpty().mapNotNull { it.contextKey.takeIf(String::isNotBlank)?.let { key -> field(key, "此 Hook 表达式的输出", "String", true) } }
        }
        val node = fragment.node ?: return emptyList()
        val body = definition?.script ?: node
        val key = node.outputKey.ifBlank { if(body.provider.isNotBlank()) "result" else when(body.language) { Language.JS -> "jsRet"; Language.MVEL -> "mvelRet"; Language.SHELL -> "shellOut" } }
        if(body.provider == KeyChordAction.PROVIDER) return listOf(field(node.outputKey.ifBlank { "inputResult" },
            "组合按键结果：status=DISPATCHED（输入服务已接受，不代表应用业务完成）、method、displayId、keyCodes（按下顺序）、completed、released、holdMs、stopReason。失败或取消不发布成功结果。", "Map"))
        if(body.provider == AppInfoAction.PROVIDER) return listOf(field(key,
            "应用信息：status 为 FOUND / NOT_FOUND / AMBIGUOUS；同名候选在 candidates。按所选字段返回名称、包名、用户、UID、版本等；数字和布尔保持原类型，缺失字段为 null，unavailable 给出原因。iconUri 是只读有界缓存URI，iconLifetime=CACHE。storage.dataBytes包含缓存；运行状态仅表示采样时进程/前台状态。", "Map"))
        if(body.provider in ScreenToolActions.providers) return listOf(field(key,
            "屏幕工具结果：sessionId、status 和 operation。等待完成时返回实际操作的 text、图片 uri / imageId 或链接列表；取消、超时分别为 cancelled / timedOut。打开即继续只返回 shown 与会话标识，不含最终操作结果。launchAccepted 仅表示目标应用接受打开请求。工具图片 URI 受存储预算限制，temporary 为会话临时图片；加入 Pin 池和明确保存的图片不随窗口关闭删除。", "Map"))
        if(body.provider == ControlCapabilities.STOP) return listOf(field(key,"停止结果：scope（CURRENT / PARENT / ROOT）、reason（STOPPED）。选定范围内的后续动作不再执行。","Map"))
        if(body.provider == ControlCapabilities.WAIT) return listOf(field(key,"等待结果：reason（MATCHED）、elapsedMs（实际等待毫秒）、event（最后一次补充事件，可空）。仅目标条件满足时继续；超时或提前退出结束本次执行。","Map"))
        if(body.provider == ControlCapabilities.RULE_ENABLED) return listOf(field(key,"指定自动指令保存的启用状态是否匹配；不存在或不是自动指令时报错。","Boolean"))
        if(body.provider == WallpaperAction.PROVIDER) return listOf(field(key,"壁纸结果：wallpaperId、target（HOME / LOCK / BOTH）、stage（COMPLETED）。完成回调确认服务已准备壁纸，不表示屏幕渲染已验证。","Map"))
        if(body.provider==HukoriNetworkActions.HTTP) {
            val configured=HukoriNetworkActions.http(if(node.component!=null)body.copy(boundParameters=node.component.arguments)else body)
            return listOf(field(node.outputKey.ifBlank { "httpResults" },"按配置顺序排列的逐请求结果；含 state、success、status、正文、响应头、重定向、timing、error 和 JSON 提取状态。并行完成先后不改变顺序。", "List<Map>")) +
                configured.requests.filter { it.enabled }.flatMap { request -> request.outputs.map { output ->
                    field(output.name,"${request.editor.name.ifBlank { request.name }} / ${output.field.label}"+(if(output.field==HukoriHttpOutputField.JSON_POINTER)"：${output.pointer}；JSON null 与字段缺失的区别见汇总 extractions。" else "。")+"取消、未开始或失败时可能为空；后续动作保留原生类型。",
                        when(output.field) {
                            HukoriHttpOutputField.STATUS -> "Integer"; HukoriHttpOutputField.SUCCESS -> "Boolean"
                            HukoriHttpOutputField.ELAPSED_MS,HukoriHttpOutputField.SENT_BYTES,HukoriHttpOutputField.RECEIVED_BYTES -> "Long"
                            HukoriHttpOutputField.HEADERS,HukoriHttpOutputField.TIMING,HukoriHttpOutputField.ERROR -> "Map"
                            HukoriHttpOutputField.REDIRECTS -> "List<Map>"; HukoriHttpOutputField.JSON,HukoriHttpOutputField.JSON_POINTER -> "Object"
                            else -> "String"
                        },true).copy(editor=ContextNameEditor.INLINE)
                } }
        }
        if(body.provider==HukoriNetworkActions.DOWNLOAD) {
            val configured=HukoriNetworkActions.download(if(node.component!=null)body.copy(boundParameters=node.component.arguments)else body)
            return listOf(field(node.outputKey.ifBlank { "downloadResult" },"任务的本次快照；后台返回持久任务 ID 和排队状态，不代表下载完成。仅 COMPLETED 发布 uri / path；SAF 的 path 为空。后台不会回写已结束的指令上下文。", "Map")) +
                configured.outputs.map { output -> field(output.name,output.field.label+"；可通过同一动作的查询或等待操作取得新快照。",when(output.field) {
                    HukoriDownloadOutputField.SUCCESS -> "Boolean"; HukoriDownloadOutputField.BYTES,HukoriDownloadOutputField.TOTAL -> "Long"
                    HukoriDownloadOutputField.ERROR -> "Map"; else -> "String"
                },true).copy(editor=ContextNameEditor.INLINE) }
        }
        if(body.provider in GestureCapabilities.actions) return listOf(field(node.outputKey.ifBlank { "gestureResult" },"手势结果：sessionId（会话ID）、gestureId（仅保存后有值）、durationMs、samples、events、reason、truncated、status。回放ACCEPTED仅表示系统接受全部事件，不代表目标应用业务完成。","Map"))
        if(body.provider == GestureCapabilities.RECORDING) return listOf(field(node.outputKey.ifBlank { "result" },"当前用户是否正在采集触摸；准备、收尾不算正在录制，后端不可用时报错。","Boolean"))
        if(body.provider in InputActions.providers) return listOf(field(node.outputKey.ifBlank { "inputResult" },"输入动作结果：method（实际方式）、target（控件引用或坐标）、completed（完成的操作数）、stopReason（停止原因）、status（DISPATCHED：事件已接受；CONFIRMED：目标返回确认）。均不代表后续业务完成。","Map"))
        if(body.provider == ScreenContent.READ) return listOf(field(key,"屏幕文本、节点与坐标；JSON 包含完整性与错误信息",if(ScreenContent.text(body.configuration + body.boundParameters,"output","JSON")=="OBJECT")"Map" else "String"))
        if(body.provider in ShortcutCapabilities.providers) return listOf(field(key,"系统接受完整快捷方式启动请求后返回 shortcutId、packageName、status=SUBMITTED；不表示目标页面已完成显示", "Map"))
        if(body.provider == TriggerTags.CONDITION) return listOf(field(key,"本次执行的可信触发器标签集合是否包含指定标签；手动运行无来源时为 false", "Boolean"))
        if(body.provider == SqlCapability.PROVIDER) return listOf(field(key,"查询返回 columns/rows；写入返回 changes/lastInsertId；导出返回 path/rows。大整数与 BLOB 保持原类型。","Object",true))
        if(body.provider in SensorCapabilities.providers) return listOf(field(node.outputKey.ifBlank { if(body.provider in SensorCapabilities.conditions) "result" else "sensorResult" },
            if(body.provider in SensorCapabilities.conditions) "条件匹配结果；只判断此控制状态，读取失败报告不可用。"
            else "传感器结果：sensor（all/app/microphone/camera）、status（READ/CONFIRMED）、state（ON/OFF 或 ACTIVE/IDLE）、userId（全局时为空）、packageName 和 uid（仅应用）、operation（仅控制）。应用 IDLE 不证明手动限制；CONFIRMED 只确认控制状态，不保证硬件已完成切换。",
            if(body.provider in SensorCapabilities.conditions) "Boolean" else "Map"))
        if(body.provider in TextCapabilities.providers) return listOf(field(key,TextCapabilities.output(body.provider),when(body.provider){TextCapabilities.REGEX_MATCH->"Map";TextCapabilities.REGEX_CONDITION->"Boolean";else->"String"}))
        if(body.provider==ScreenTimeControls.READ) return listOf(field(key,"亮屏时间，Long 秒数；统计历史不完整时报告不可用。","Long"))
        if(body.provider in SystemControls.providers) return listOf(field(key,when(body.provider) {
            in CommandControls.providers -> if(body.provider == CommandControls.ENABLED)
                "启用状态保存结果：ruleId（稳定 ID）、enabled（Boolean）、status=SAVED。既有实例继续执行。"
                else "取消请求结果：requested（当前快照的实例数量）、status=CANCEL_REQUESTED。包含自身时当前指令停止，资源退出另行确认。"
            ShareContent.ID -> "分享提交结果：status=SUBMITTED、attachmentCount（附件数量）。不表示接收方已经消费内容；附件只提供读取权限。"
            QuickSettingsTiles.CLICK -> "点击提交结果：status=SUBMITTED、tileSpec（准确磁贴标识）。不表示磁贴状态已经改变。"
            QuickSettingsTiles.STATE -> "磁贴当前状态与所选状态是否相符；缺少磁贴、身份变化或未知状态报告错误。"
            ScreenTimeControls.MATCH -> "本次连续亮屏是否达到阈值秒数；熄屏为false，亮屏起点未知报告不可用。"
            in DeviceAppControls.providers -> DeviceAppControls.output(body.provider)
            in ApplicationServices.providers -> ApplicationServices.output(body.provider)
            in SystemStateCapabilities.providers -> SystemStateCapabilities.output(body.provider)
            in ApplicationActions.providers -> ApplicationActions.output(body.provider)
            in GlobalClipboardCapabilities.providers -> GlobalClipboardCapabilities.output(body.provider)
            in DeviceInteractions.providers -> DeviceInteractions.output(body.provider)
            in NotificationPanels.actions -> "面板动作结果：status（CONFIRMED / SUBMITTED）、notificationOpen、quickSettingsOpen。状态不可观察时字段为空；已提交不表示动画完成。"
            in NotificationPanels.conditions -> "面板实际可见展开状态的匹配结果；紧凑快捷开关行不算快捷面板，未知状态报告不可用。"
            in NotificationHiding.providers -> "通知隐藏规则结果：status（SUBMITTED / UNKNOWN）、hideId、persistent、removedRules；detail 说明显示同步未确认原因。规则提交后，取消不会自动恢复。"
            in SystemBars.actions -> "系统栏控制提交结果：status（SUBMITTED）、displayId（显示屏 ID）、bar（STATUS/NAVIGATION）、mode（SHOW/HIDE）。提交不等于动画完成，取消不恢复已提交的控制。"
            in SystemBars.conditions -> "实际系统栏状态匹配结果。临时呼出算显示；不可见且系统栏占位为零才算隐藏。残留占位时两者均不满足；不可用时报错。"
            in NotificationSpecs.publishers -> "通知提交结果：status、key（业务通知标识）、publisher、promotionRequested（已请求系统实时提升，不等于已显示岛）、detail。按钮执行中的 notificationReply 为文本，notificationKey 为当前通知标识。"
            in ApplicationCapabilities.actions -> "系统请求结果：status（ACCEPTED）、packageName、userId；启动进程另有 processName、pid（尚未分配时为空）、reused；启动应用另有 component、startResult。接受不保证就绪、可见或保活。"
            SystemControls.SEND_SMS -> "短信发送结果：status（SENT/PARTIAL/FAILED/UNKNOWN）、subscriptionId、sent、complete 和 parts 分段结果。发送成功不表示送达；delivered 为空。"
            SystemControls.NOTIFICATIONS, SystemControls.SMS -> "查询结果：items（List<Map>）、count、complete、truncated、scanned。通知包含 key、packageName、notificationId、tag、channelId、title、text、postTime、userId、ongoing、buttons；短信包含 id、address、body、date、dateSent、type、read、subscriptionId。"
            in SystemControls.conditions -> "条件匹配结果；读取错误或不完整且无法确认时报告错误，不当作 false。"
            else -> "status 表示系统请求提交结果；通知批量操作另含 items 逐项结果和 count。SUBMITTED 不表示硬件或目标界面已经完成变化。"
        },if(body.provider in SystemControls.conditions)"Boolean" else "Map"))
        if(body.provider == ScreenshotAction.PROVIDER) return listOf(field(key,"已生成的截图：uri（可读图片 URI）、path（可空真实路径）、width / height（实际输出像素）、displayId、capturedAt（毫秒）、rectangle（源显示空间的 left/top/right/bottom）、mimeType、temporary。mediaIndex 为 NOT_REQUESTED / INDEXED / FAILED / UNKNOWN，mediaUri 为索引 URI，indexError 为索引说明。uriLifetime 为 PERSISTENT 或 EXECUTION；执行期 URI 在整次指令结束后释放，自定义目录中的持久文件仍保留。取消或捕获失败不发布结果；索引失败不会撤销已保存的图片。", "Map"))
        if(body.provider == ToastCapability.SHOW) return listOf(field(key,"显示请求提交成功返回 SUBMITTED；实际可见时长由系统控制"))
        if(body.provider in ExecutionDomains.providers) return listOf(ContextFieldDescriptor(node.outputKey.ifBlank { "scopeResult" },
            if(body.provider==ExecutionDomains.CONDITION) "域内条件聚合结果；未知或读取失败保持不可用，取反不改变此边界。" else "execution 为执行策略，count 为启用动作数；全部动作完成后输出。并发子输出按声明顺序合并。",
            if(body.provider==ExecutionDomains.CONDITION) "Boolean" else "Map", editor=ContextNameEditor.PRIMARY))
        if(body.provider in FlowCapabilities.providers) {
            val description=if(body.provider==FlowCapabilities.APPLICATION_SET)
                "遍历结果：applicationSetId（应用集 ID）、applicationCount（本次遍历的成员数）。仅在全部应用动作成功后输出。"
            else "分支执行结果：matched（Boolean）、branchIds（String 列表）、defaultExecuted（Boolean）。仅在整个分支动作成功后输出。"
            return listOf(ContextFieldDescriptor(node.outputKey.ifBlank { "flowResult" },description,"Map",editor=ContextNameEditor.PRIMARY))
        }
        if(body.provider in DialogCapabilities.providers) {
            val configured=runCatching { DialogCapabilities.parse(if(node.component!=null)body.copy(boundParameters=node.component.arguments) else body) }.getOrNull()
            val spec=configured?.let { runCatching { DialogCapabilities.preview(it) }.getOrDefault(it) }
            return listOf(field(node.outputKey.ifBlank { "dialogResult" },"对话框结果\n\nstatus：确认、取消或关闭原因。buttonId：点击的按钮标识。\n\nvalues、items、indices：选中值、原始条目与索引。fields：已提交的输入字段。","Map",true)) +
                listOfNotNull(spec?.selectionKey?.takeIf { it.isNotBlank() && spec.kind in setOf(DialogKind.LIST,DialogKind.CHOICE,DialogKind.MENU) }?.let { field(it,"已提交的选中值。取消时为空列表。","List",true).copy(editor=ContextNameEditor.SELECTION) }) +
                spec?.fields.orEmpty().map { field(it.key,"表单字段：${it.label.ifBlank { it.key }}；仅确认提交",when(it.kind){DialogFieldKind.SWITCH->"Boolean";DialogFieldKind.INTEGER->"Long";DialogFieldKind.DECIMAL->"Double";DialogFieldKind.MULTIPLE->"List";DialogFieldKind.SINGLE->"Object";else->"String"},true).copy(editor=ContextNameEditor.INLINE) }
        }
        if(body.provider in DictionaryCapabilities.providers)return listOf(when(body.provider.substringAfterLast('.')) {
            "get"->field(key,"字典只读快照", "Map",true)
            "getEntry"->field(key,"字典条目实际内容；对象保留身份", "Object",true)
            "listKeys"->field(key,"字典的全部键", "List<String>")
            "size"->field(key,"字典顶层键数量", "Long")
            else->field(key,"字典操作或判断结果", "Boolean")
        })
        if(body.provider in VariableCapabilities.providers) return listOf(when(body.provider.substringAfterLast('.')) {
            "read" -> field(key, "变量的实际内容；类型与变量声明一致，对象保留原始实例", "Object", true)
            "names" -> field(key, "所选作用域中全部变量名称", "List<String>")
            "describe" -> field(key, "变量状态，包含 name、kind、isSet、saved、objectClass、references、error；变量不存在时为空", "Map", true)
            "compare" -> field(key, "变量比较的 Boolean 结果", "Boolean")
            "delete" -> field(key, "是否删除了已有变量", "Boolean")
            else -> field(key, "变量操作成功后为 true；失败时报告错误", "Boolean")
        })
        return if(body.provider.isNotBlank()) listOf(field(key,
            if(body.provider == DeviceCapabilities.TOUCH_READ) "按所选单位取整的触摸空闲时长" else if(fragment.kind == CapabilityKind.CONDITION) "条件判断结果" else "动作执行结果",
            if(fragment.kind == CapabilityKind.CONDITION) "Boolean" else if(body.provider == DeviceCapabilities.TOUCH_READ) "Long" else "String"))
        else if(body.language == Language.SHELL) listOf(field(key, "Shell 标准输出"), field("shellErr", "Shell 错误输出"), field("shellCode", "Shell 退出码", "Integer"), field("shellTruncated", "输出是否截断", "Boolean"))
        else listOf(field(key, "脚本返回值；成功执行后对后续步骤可用", "Object", true))
    }
}
