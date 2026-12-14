package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable enum class NotificationPublisher { APP, SYSTEM_UI }
@Serializable enum class NotificationAlert { CHANNEL_DEFAULT, ON, OFF }
@Serializable enum class NotificationTemplate { TEXT, IMAGE, PROGRESS, TIMER, MESSAGING }
@Serializable enum class NotificationIsland { AUTO, OFF, XIAOMI_FOCUS, XIAOMI_ISLAND }
@Serializable data class NotificationButton(val id:String="action",val label:String="操作",val icon:String="",
    val actions:List<DialogActionStep> = emptyList(),val reply:Boolean=false,val replyLabel:String="回复",val editor:EditorMetadata=EditorMetadata())
@Serializable data class NotificationMessage(val text:String="",val sender:String="",val timestamp:Long=0,val avatar:String="",val outgoing:Boolean=false,val id:String=java.util.UUID.randomUUID().toString(),val editor:EditorMetadata=EditorMetadata())
@Serializable data class NotificationSegment(val length:Int=1,val color:Int=0)
/** Persisted typed configuration. Only explicitly supported native templates are advertised. */
@Serializable data class NotificationSpec(
    val version:Int=1,val publisher:NotificationPublisher=NotificationPublisher.APP,val businessKey:String="",
    val title:String="",val text:String="",val summary:String="",val smallIcon:String="",val largeIcon:String="",val image:String="",
    val template:NotificationTemplate=NotificationTemplate.TEXT,val channel:String="NORMAL",val ongoing:Boolean=false,
    val sound:NotificationAlert=NotificationAlert.CHANNEL_DEFAULT,val vibration:NotificationAlert=NotificationAlert.CHANNEL_DEFAULT,
    val publisherName:String="",
    val autoCancel:Boolean=true,val onlyAlertOnce:Boolean=true,val showWhen:Boolean=true,val whenMillis:Long=0,
    val visibility:String="PRIVATE",val group:String="",val groupSummary:Boolean=false,
    val live:Boolean=false,val island:NotificationIsland=NotificationIsland.AUTO,val progress:String="0",val progressMax:String="100",
    val indeterminate:Boolean=false,val segments:List<NotificationSegment> = emptyList(),val stages:List<String> = emptyList(),val stage:String="0",
    val timerEndMillis:String="",val countdown:Boolean=true,val finishRemove:Boolean=false,
    val conversation:String="",val person:String="我",val groupConversation:Boolean=false,val messages:List<NotificationMessage> = emptyList(),
    val bodyActions:List<DialogActionStep> = emptyList(),val buttons:List<NotificationButton> = emptyList(),
    val extras:Map<String,JsonPrimitive> = emptyMap(),val watchGlobals:Boolean=false,
    // Invalid editor text travels with its private node draft and can never be published.
    val invalidInputs:Map<String,String> = emptyMap()
)
@Serializable data class NotificationHandle(val user:Int,val owner:String,val node:String,val key:String,val publisher:NotificationPublisher)
@Serializable data class NotificationPublication(val handle:NotificationHandle,val spec:NotificationSpec,
    val source:NotificationSpec=spec,val token:String="",val context:Map<String,JsonElement> = emptyMap(),
    val locals:Map<String,VariableValue> = emptyMap(),val arguments:Map<String,JsonElement> = emptyMap(),
    val dependencies:Set<String> = emptySet(),val dependencyKinds:Map<String,String> = emptyMap())
@Serializable data class NotificationHostRequest(val operation:String,val publication:NotificationPublication?=null,val key:String="",val token:String="",val islandSupported:Boolean=false,val focusProtocolVerified:Boolean=false)
@Serializable data class NotificationHostReply(val status:String,val keys:Map<String,String> = emptyMap(),val detail:String="",val promoted:Boolean=false)

object NotificationSpecs {
    const val MIN_RUNTIME_VERSION=31
    const val ALERT_RUNTIME_VERSION=33
    fun hasAlertOptions(spec:NotificationSpec)=spec.sound!=NotificationAlert.CHANNEL_DEFAULT || spec.vibration!=NotificationAlert.CHANNEL_DEFAULT || spec.publisherName.isNotBlank()
    // v1 hosts validate this before any notify call; unknown fields cannot silently disappear.
    fun forHost(spec:NotificationSpec)=spec.copy(version=if(hasAlertOptions(spec))2 else spec.version)
    fun minimumRuntime(spec:NotificationSpec)=if(hasAlertOptions(spec) || spec.version>=2)ALERT_RUNTIME_VERSION else MIN_RUNTIME_VERSION
    fun channelId(spec:NotificationSpec):String {
        val base="hukori.automation.${spec.channel.lowercase(java.util.Locale.ROOT)}"
        return if(spec.sound==NotificationAlert.CHANNEL_DEFAULT && spec.vibration==NotificationAlert.CHANNEL_DEFAULT)base
            else "$base.s_${spec.sound.name.lowercase(java.util.Locale.ROOT)}.v_${spec.vibration.name.lowercase(java.util.Locale.ROOT)}"
    }
    const val MAX_BYTES=196608
    const val MAX_TIMER_DURATION_MS=31_536_000_000L
    fun parseRelativeTimerMs(value:String):Long? {
        val trimmed=value.trim()
        if(!trimmed.startsWith("+") || trimmed.length<2)return null
        val ms=trimmed.substring(1).toLongOrNull() ?: return null
        return ms.takeIf { it in 1L..MAX_TIMER_DURATION_MS }
    }
    fun resolveTimerEndMillis(value:String,nowMillis:Long=System.currentTimeMillis()):String {
        val relative=parseRelativeTimerMs(value) ?: return value
        return (nowMillis+relative).toString()
    }
    val publishers=setOf(SystemControls.POST,SystemControls.UPDATE,SystemControls.FINISH)
    fun providerOf(node:ScriptNode)=node.provider.takeIf { it in publishers }
        ?: node.component?.id?.removePrefix("builtin.")?.takeIf { it in publishers }.orEmpty()
    fun withSpec(node:ScriptNode,spec:NotificationSpec):ScriptNode = if(node.component!=null)
        node.copy(component=node.component.copy(arguments=node.component.arguments+config(spec)))
        else node.copy(configuration=node.configuration+config(spec),boundParameters=node.boundParameters-"spec")
    fun parse(node:ScriptNode):NotificationSpec {
        val values=node.configuration+node.boundParameters+node.component?.arguments.orEmpty()
        val raw=values["spec"]?.takeUnless { it==JsonNull || it is JsonPrimitive && it.content.isBlank() }
        if(raw==null)return NotificationSpec(title=values["title"]?.jsonPrimitive?.content.orEmpty(),text=values["text"]?.jsonPrimitive?.content.orEmpty(),
            channel=values["channel"]?.jsonPrimitive?.content ?: "NORMAL",ongoing=values["ongoing"]?.jsonPrimitive?.content=="ON")
        val text=if(raw is JsonPrimitive && raw.isString)raw.content else raw.toString()
        require(text.toByteArray().size<=MAX_BYTES) { "通知配置过大" };DictionaryValues.checkJsonDepth(text,64)
        return Wire.json.decodeFromString<NotificationSpec>(text)
    }
    fun config(spec:NotificationSpec)=mapOf("spec" to JsonPrimitive(Wire.json.encodeToString(spec)))
    fun validate(spec:NotificationSpec,deferred:Boolean=true) {
        require(spec.invalidInputs.isEmpty()) { "请修正通知输入：${spec.invalidInputs.keys.joinToString()}" }
        require(spec.whenMillis>=0 && spec.messages.all { it.timestamp>=0 }) { "通知时间不能为负数" }
        fun number(value:String,label:String,min:Long,max:Long):Long? {
            if(deferred && InputReferences.mayDeferValidation(value))return null
            return value.toLongOrNull()?.also { require(it in min..max) { "$label 超出范围" } } ?: error("$label 需要整数或有效引用")
        }
        if(spec.template==NotificationTemplate.PROGRESS) {
            val maximum=number(spec.progressMax,"最大进度",1,Int.MAX_VALUE.toLong())
            val current=number(spec.progress,"当前进度",0,Int.MAX_VALUE.toLong())
            if(maximum!=null && current!=null)require(current<=maximum) { "当前进度超过最大进度" }
            if(maximum!=null && spec.segments.isNotEmpty())require(spec.segments.sumOf { it.length.toLong() }==maximum) { "分段长度之和须等于最大进度" }
            number(spec.stage,"当前阶段",0,if(spec.stages.isEmpty())Int.MAX_VALUE.toLong() else spec.stages.lastIndex.toLong())
        }
        if(spec.template==NotificationTemplate.TIMER) {
            val trimmed=spec.timerEndMillis.trim()
            if(trimmed.startsWith("+")) {
                if(!deferred)error("目标时间需在发布前换算为绝对时间戳")
                require(parseRelativeTimerMs(trimmed)!=null) { "倒计时时长须在 1 毫秒至 1 年之间" }
            } else {
                number(spec.timerEndMillis,"目标时间",1,Long.MAX_VALUE)
            }
        }
        require(spec.version in 1..2 && spec.channel in setOf("NORMAL","SILENT","IMPORTANT")) { "通知版本或渠道无效" }
        require(spec.visibility in setOf("PRIVATE","PUBLIC","SECRET"))
        require(spec.businessKey.length<=256 && spec.group.length<=256)
        require(deferred && InputReferences.mayDeferValidation(spec.publisherName) || spec.publisherName.length<=128) { "发布显示名称最长 128 字" }
        require(spec.buttons.size<=3 && spec.buttons.map { it.id }.distinct().size==spec.buttons.size) { "通知最多 3 个按钮，标识不能重复" }
        require(spec.messages.size<=50 && spec.segments.size<=32 && spec.stages.size<=32)
        require(spec.segments.all { it.length>0 } && spec.segments.sumOf { it.length.toLong() }<=Int.MAX_VALUE)
        require(spec.buttons.all { it.id.matches(Regex("[a-zA-Z0-9_-]{1,64}")) && it.id !in setOf("body","dismiss") && it.label.isNotBlank() && it.label.length<=256 })
        require(spec.bodyActions.size<=32 && spec.buttons.all { it.actions.size<=32 })
        require(spec.extras.size<=32 && spec.extras.all { (key,value)->key.length in 1..128 && value!=JsonNull && value.content.length<=4096 && !key.startsWith("android.") && !key.startsWith("hukori.") && !key.startsWith("miui.") }) { "扩展字段不可覆盖系统或应弦保留字段" }
        strings(spec).forEach { require(it.length<=if(it.startsWith("data:image/webp;base64,"))65560 else 32768) { "通知文本过长" } }
        require(Wire.json.encodeToString(spec).toByteArray().size<=MAX_BYTES)
    }
    fun strings(spec:NotificationSpec)=listOf(spec.title,spec.text,spec.summary,spec.publisherName,spec.smallIcon,spec.largeIcon,spec.image,spec.progress,spec.progressMax,spec.stage,spec.timerEndMillis,spec.conversation,spec.person)+spec.stages+
        spec.messages.flatMap { listOf(it.text,it.sender,it.avatar) }+spec.buttons.flatMap { listOf(it.label,it.icon,it.replyLabel) }
    fun mapText(spec:NotificationSpec,f:(String)->String):NotificationSpec=spec.copy(title=f(spec.title),text=f(spec.text),summary=f(spec.summary),publisherName=f(spec.publisherName),smallIcon=f(spec.smallIcon),largeIcon=f(spec.largeIcon),image=f(spec.image),
        progress=f(spec.progress),progressMax=f(spec.progressMax),stage=f(spec.stage),timerEndMillis=f(spec.timerEndMillis),conversation=f(spec.conversation),person=f(spec.person),stages=spec.stages.map(f),
        messages=spec.messages.map { it.copy(text=f(it.text),sender=f(it.sender),avatar=f(it.avatar)) },buttons=spec.buttons.map { it.copy(label=f(it.label),icon=f(it.icon),replyLabel=f(it.replyLabel)) })
    fun editorIds(spec:NotificationSpec):NotificationSpec {
        fun ids(steps:List<DialogActionStep>,prefix:String)=steps.mapIndexed { i,s->s.copy(editorId=s.editorId.ifEmpty { "$prefix-$i" }) }
        return spec.copy(bodyActions=ids(spec.bodyActions,"body"),buttons=spec.buttons.map { it.copy(actions=ids(it.actions,it.id)) })
    }
    fun actions(spec:NotificationSpec)=spec.bodyActions+spec.buttons.flatMap { it.actions }
    fun sameCallbacks(a:NotificationPublication,b:NotificationPublication)=a.source.bodyActions==b.source.bodyActions && a.source.buttons.map { Triple(it.id,it.reply,it.actions) }==b.source.buttons.map { Triple(it.id,it.reply,it.actions) } &&
        a.context==b.context && a.locals==b.locals && a.arguments==b.arguments
}
