package com.hewei.hukori.model

import kotlinx.serialization.json.*

/** Carrier calls and complete text SMS. No PHONE_STATE/OFFHOOK connection inference. */
object TelephonyTriggers {
    const val MIN_RUNTIME_VERSION = 39
    const val SMS = "system.sms.received"
    const val RINGING = "system.call.ringing"
    const val DIALING = "system.call.dialing"
    const val CONNECTED = "system.call.connected"
    const val ENDED = "system.call.ended"
    const val MISSED = "system.call.missed"
    const val DURATION = "system.call.duration"
    val calls = setOf(RINGING, DIALING, CONNECTED, ENDED, MISSED, DURATION)
    val ids = calls + SMS
    val directed = setOf(CONNECTED, ENDED, DURATION)
    val directions = linkedMapOf("ANY" to "全部电话", "INCOMING" to "来电", "OUTGOING" to "去电")
    val receptionScopes = linkedMapOf("NORMAL" to "正常接收", "INCLUDE_BLOCKED" to "包含被拦截")
    val endScopes = linkedMapOf("CONNECTED_ONLY" to "仅已接通的电话", "ALL_ATTEMPTS" to "包含未接通的拨打或来电")
    val sims = linkedMapOf("ANY" to "任意 SIM 卡", "SLOT" to "指定卡槽")
    const val MAX_PARTS = 255
    const val MAX_SMS_BYTES = 256 * 1024
    const val MAX_SMS_BATCH_BYTES = 384 * 1024
    const val SMS_QUEUE_ITEMS = 32
    const val SMS_QUEUE_BYTES = 2 * 1024 * 1024

    private data class Entry(val id: String, val title: String, val description: String, val icon: String)
    private val entries = listOf(
        Entry(SMS, "收到短信", "收到完整文本短信时触发，可筛选发件人、正文和 SIM 卡", "Sms"),
        Entry(RINGING, "来电响铃", "系统已接纳的来电开始响铃时触发，包含静音来电和呼叫等待", "PhoneCallback"),
        Entry(DIALING, "开始拨号", "去电实际进入拨号状态时触发，此时电话尚未接通", "PhoneForwarded"),
        Entry(CONNECTED, "电话接通", "来电或去电真正接通时触发，拨号、回铃及请求接听不计入", "Call"),
        Entry(ENDED, "电话结束", "电话实际结束时触发，默认仅匹配此前已经接通的电话", "CallEnd"),
        Entry(MISSED, "未接来电", "系统明确判定为未接来电时触发，拒接和拦截不计入", "PhoneMissed"),
        Entry(DURATION, "通话时长达到", "从真正接通开始计时，保持通话期间计入时长，每通电话达到阈值时触发一次", "Timer"),
    )
    val definitions by lazy { entries.map { entry -> CapabilityDefinition(
        id = "builtin.trigger.${entry.id.removePrefix("system.")}", kind = CapabilityKind.TRIGGER,
        name = entry.title, description = entry.description, category = "电话与短信",
        keywords = if (entry.id == SMS) listOf("短信", "SMS", "长短信", "收信", "拦截") else listOf("电话", "通话", "来电", "去电", "SIM"),
        icon = "material:${entry.icon}", trigger = TriggerSpec(provider = entry.id), script = null, createdAt = 0,
    ) } }
    fun title(provider: String) = entries.firstOrNull { it.id == provider }?.title.orEmpty()
    fun text(spec: TriggerSpec, key: String, default: String = "") = StateTriggers.text(spec, key, default)
    fun scope(spec: TriggerSpec) = text(spec, "receptionScope", "NORMAL")
    fun durationMillis(spec: TriggerSpec): Long? = ScreenTriggers.durationMillis(spec)
    fun summary(spec: TriggerSpec): String = buildList {
        if (spec.provider == SMS) add(receptionScopes[scope(spec)].orEmpty())
        if (spec.provider in directed) add(directions[text(spec, "direction", "ANY")].orEmpty())
        if (spec.provider == ENDED) add(endScopes[text(spec, "endScope", "CONNECTED_ONLY")].orEmpty())
        if (spec.provider == DURATION) add("${text(spec, "duration", "1")} ${ScreenTriggers.units[text(spec, "unit", "MINUTES")]}")
        if (text(spec, "sim", "ANY") == "SLOT") add("SIM ${text(spec, "slot", "0").toIntOrNull()?.plus(1) ?: "?"}")
        if (isEmpty()) add("从下一通电话开始")
    }.joinToString(" / ")

    fun validate(spec: TriggerSpec, template: Boolean = false) {
        require(spec.provider in ids)
        val choices = buildMap<String, Map<String, String>> {
            put("sim", sims); put("slot", emptyMap())
            if (spec.provider == SMS) put("receptionScope", receptionScopes)
            if (spec.provider in directed) put("direction", directions)
            if (spec.provider == ENDED) put("endScope", endScopes)
            if (spec.provider == DURATION) { put("duration", emptyMap()); put("unit", ScreenTriggers.units) }
        }
        fun placeholder(value: String) = template && value.startsWith("{{") && value.endsWith("}}")
        require(spec.configuration.keys.all { it in choices }) { "未知电话或短信触发器参数" }
        spec.configuration.forEach { (key, raw) ->
            require(raw is JsonPrimitive && raw.isString && raw.content.length <= 256) { "触发器参数格式不正确：$key" }
            if (!placeholder(raw.content) && choices.getValue(key).isNotEmpty())
                require(raw.content in choices.getValue(key)) { "请选择有效选项：$key" }
        }
        if (!placeholder(text(spec, "slot"))) require(text(spec, "slot", "0").toIntOrNull() in 0..7) { "SIM 卡槽应为 0 至 7" }
        if (spec.provider == DURATION && !placeholder(text(spec, "duration")) && !placeholder(text(spec, "unit")))
            require(durationMillis(spec) != null) { "通话时长应为正整数，范围为 1 秒至 365 天" }
    }

    fun matches(spec: TriggerSpec, event: TriggerEvent): Boolean {
        if (spec.provider != event.provider || event.truncated) return false
        fun value(key: String) = event.values[key] as? JsonPrimitive
        if (text(spec, "sim", "ANY") == "SLOT" && value("slotIndex")?.intOrNull != text(spec, "slot", "0").toIntOrNull()) return false
        if (spec.provider in directed && text(spec, "direction", "ANY").let { it != "ANY" && it != value("direction")?.contentOrNull }) return false
        return when (spec.provider) {
            SMS -> value("phase")?.contentOrNull == if (scope(spec) == "NORMAL") "DELIVERY" else "PREFILTER"
            ENDED -> text(spec, "endScope", "CONNECTED_ONLY") == "ALL_ATTEMPTS" || value("connected")?.booleanOrNull == true
            DURATION -> value("thresholdMillis")?.longOrNull == durationMillis(spec)
            RINGING, MISSED -> value("direction")?.contentOrNull == "INCOMING"
            DIALING -> value("direction")?.contentOrNull == "OUTGOING"
            CONNECTED -> value("connected")?.booleanOrNull == true
            else -> false
        }
    }

    /** Authenticated phone peers may supply only complete SMS metadata, never producer IDs. */
    fun validSmsEvent(event: TriggerEvent): Boolean {
        if (event.provider != SMS || event.truncated || event.triggerIds.isNotEmpty() || event.id.length !in 1..128) return false
        val strings = mapOf("smsId" to 128, "sender" to 1024, "body" to MAX_SMS_BYTES, "format" to 8, "phase" to 16)
        val numbers = setOf("sentAt", "receivedAt", "partCount", "subscriptionId", "slotIndex")
        if (event.values.keys.any { it !in strings && it !in numbers }) return false
        if (strings.any { (key, limit) -> event.values[key].let { it != null && it != JsonNull && (it !is JsonPrimitive || !it.isString || it.content.length > limit) } }) return false
        if (numbers.any { key -> event.values[key].let { it != null && it != JsonNull && (it !is JsonPrimitive || it.isString || it.longOrNull == null || it.longOrNull!! < 0) } }) return false
        fun value(key: String) = event.values[key] as? JsonPrimitive
        return !value("smsId")?.contentOrNull.isNullOrBlank() && value("body")?.isString == true &&
            value("format")?.contentOrNull in setOf("3gpp", "3gpp2") && value("phase")?.contentOrNull in setOf("PREFILTER", "DELIVERY") &&
            value("partCount")?.intOrNull in 1..MAX_PARTS && value("receivedAt")?.longOrNull != null
    }

    fun contextFields(provider: String): List<ContextFieldDescriptor> {
        fun f(key: String, label: String, type: String = "String", nullable: Boolean = true) = ContextFieldDescriptor(key, label, type, nullable)
        val sim = listOf(f("subscriptionId", "SIM 订阅 ID", "Integer"), f("slotIndex", "SIM 卡槽，从 0 开始", "Integer"))
        if (provider == SMS) return listOf(f("smsId", "本次短信接收标识", nullable = false), f("sender", "发件人号码或地址"),
            f("body", "完整短信正文，保持原文", nullable = false), f("sentAt", "发送时间（Unix 毫秒）", "Long"),
            f("receivedAt", "手机接收时间（Unix 毫秒）", "Long", false), f("partCount", "短信分段数量", "Integer", false),
            f("format", "短信格式：3gpp 或 3gpp2", nullable = false)) + sim
        return listOf(f("callId", "本通电话标识", nullable = false), f("number", "对方号码"),
            f("direction", "INCOMING（来电）、OUTGOING（去电），无法确认时为空"), f("connected", "是否曾真正接通", "Boolean", false),
            f("startedAt", "电话创建时间（Unix 毫秒）", "Long"), f("connectedAt", "真正接通时间（Unix 毫秒）", "Long"),
            f("endedAt", "实际断开时间（Unix 毫秒）", "Long"), f("durationMillis", "接通后的通话时长，包含保持（毫秒）", "Long"),
            f("disconnectCause", "系统断开原因代码", "Integer")) + sim +
            if (provider == DURATION) listOf(f("thresholdMillis", "配置的时长阈值（毫秒）", "Long", false)) else emptyList()
    }
}
