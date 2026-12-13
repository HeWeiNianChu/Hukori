package com.hewei.hukori.model

import kotlinx.serialization.json.*
import java.security.MessageDigest

/** Event semantics are independent of catalog labels and Android/ROM version numbers. */
object FileMediaTriggers {
    const val FILE_CHANGED = "system.file.changed"
    const val FILE_WRITTEN = "system.file.write_completed"
    const val MEDIA_ADDED = "system.media.added"
    const val MEDIA_DELETED = "system.media.deleted"
    const val DOWNLOAD = "system.download.completed"
    const val SCREEN_RECORD = "system.screenrecord.saved"
    const val MIN_RUNTIME_VERSION = 54
    val files = setOf(FILE_CHANGED, FILE_WRITTEN)
    val media = setOf(MEDIA_ADDED, MEDIA_DELETED)
    val peers = media + DOWNLOAD + SCREEN_RECORD
    val ids = files + peers
    val changes = linkedMapOf("CREATED" to "创建", "MODIFIED" to "修改", "MOVED" to "移动", "DELETED" to "删除")
    val kinds = linkedMapOf("FILE" to "文件", "DIRECTORY" to "目录")
    val completionModes = linkedMapOf("STRICT" to "确认写入关闭", "MOVED_IN" to "写入关闭或移入即触发")
    val mediaTypes = linkedMapOf("IMAGE" to "图片", "VIDEO" to "视频", "AUDIO" to "音频（含录音和音乐）")
    val additions = linkedMapOf("PUBLISHED" to "正式发布", "INSERTED" to "记录插入")
    val deletions = linkedMapOf("PERMANENT" to "彻底删除", "TRASHED" to "移入回收站", "BOTH" to "两者")
    val downloadResults = linkedMapOf("SUCCESS" to "成功", "FAILURE" to "失败", "BOTH" to "成功或失败")
    val names = linkedMapOf(FILE_CHANGED to "文件或目录变化", FILE_WRITTEN to "文件写入完成",
        MEDIA_ADDED to "媒体库新增", MEDIA_DELETED to "媒体库删除", DOWNLOAD to "下载任务完成", SCREEN_RECORD to "录屏文件保存完成")
    private val descriptions = mapOf(FILE_CHANGED to "指定文件或目录创建、修改、移动或删除时触发",
        FILE_WRITTEN to "观察到文件写入关闭，或符合所选条件的移入时触发",
        MEDIA_ADDED to "照片、视频或音频进入媒体库时触发", MEDIA_DELETED to "媒体文件彻底删除或移入回收站时触发",
        DOWNLOAD to "系统下载管理器的任务成功或失败结束后触发", SCREEN_RECORD to "系统自带录屏实际保存成功后触发")
    val definitions = names.map { (id, name) -> CapabilityDefinition(id = "builtin.trigger.${id.removePrefix("system.")}",
        kind = CapabilityKind.TRIGGER, name = name, description = descriptions.getValue(id), category = "文件与媒体",
        keywords = listOf("文件", "媒体", "存储", name), icon = if(id in files) "material:Folder" else "material:PermMedia",
        trigger = TriggerSpec(provider = id), script = null, createdAt = 0) }
    fun text(spec: TriggerSpec, key: String, fallback: String = "") = StateTriggers.text(spec, key, fallback)
    fun selected(spec: TriggerSpec, key: String, defaults: Set<String>): Set<String> =
        (spec.configuration[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet() ?: defaults
    data class Watch(val path: String, val directory: Boolean, val recursive: Boolean) {
        val key: String by lazy(LazyThreadSafetyMode.PUBLICATION) { MessageDigest.getInstance("SHA-256").digest("$path\u0000$directory\u0000$recursive".toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) } }
    }
    fun watch(spec: TriggerSpec) = Watch(text(spec,"watchPath").trim().trimEnd('/').ifEmpty { "/" },
        text(spec,"watchKind","DIRECTORY") == "DIRECTORY", text(spec,"watchKind","DIRECTORY") == "DIRECTORY" && (spec.configuration["recursive"] as? JsonPrimitive)?.booleanOrNull == true)
    fun summary(spec: TriggerSpec): String = when(spec.provider) {
        in files -> text(spec,"watchPath").ifBlank { "请选择监听路径" }
        MEDIA_ADDED -> additions[text(spec,"addition","PUBLISHED")].orEmpty()
        MEDIA_DELETED -> deletions[text(spec,"deletion","PERMANENT")].orEmpty()
        DOWNLOAD -> downloadResults[text(spec,"result","SUCCESS")].orEmpty()
        SCREEN_RECORD -> "系统录屏保存成功"
        else -> ""
    }
    fun validate(spec: TriggerSpec, template: Boolean = false) {
        require(spec.provider in ids)
        val allowed = when(spec.provider) {
            FILE_CHANGED -> setOf("watchPath","watchKind","recursive","changes")
            FILE_WRITTEN -> setOf("watchPath","watchKind","recursive","completion")
            MEDIA_ADDED -> setOf("types","addition")
            MEDIA_DELETED -> setOf("types","deletion")
            DOWNLOAD -> setOf("result")
            else -> emptySet()
        }
        require(spec.configuration.keys.all { it in allowed }) { "未知文件或媒体触发器参数" }
        fun placeholder(key: String) = template && (spec.configuration[key] as? JsonPrimitive)?.let {
            it.isString && it.content.startsWith("{{") && it.content.endsWith("}}") } == true
        fun choice(key: String, values: Set<String>, default: String) {
            if(placeholder(key)) return
            val raw = spec.configuration[key]
            require(raw == null || raw is JsonPrimitive && raw.isString) { "请选择有效的 $key" }
            require(text(spec,key,default) in values) { "请选择有效的 $key" }
        }
        fun many(key: String, values: Set<String>) {
            if(placeholder(key)) return
            spec.configuration[key]?.let { raw -> require(raw is JsonArray && raw.isNotEmpty() && raw.size <= values.size &&
                raw.all { it is JsonPrimitive && it.isString && it.content in values } && raw.distinct().size == raw.size) { "请选择有效且不重复的 $key" } }
        }
        if(spec.provider in files) {
            if(!placeholder("watchPath") && !(template && "watchPath" !in spec.configuration)) {
                val raw = spec.configuration["watchPath"]
                val path = text(spec,"watchPath").trim()
                require(raw is JsonPrimitive && raw.isString && path.startsWith('/') && path != "/" && path.toByteArray().size <= 4096 &&
                    '\u0000' !in path && path.split('/').none { it == "." || it == ".." } && !path.contains("//")) { "请输入不含 . 或 .. 的绝对本地路径" }
            }
            choice("watchKind", kinds.keys, "DIRECTORY")
            if(!placeholder("recursive")) require(spec.configuration["recursive"].let { it == null || it is JsonPrimitive && !it.isString && it.booleanOrNull != null }) { "递归选项无效" }
            if(spec.provider == FILE_CHANGED) many("changes",changes.keys) else choice("completion",completionModes.keys,"STRICT")
        }
        if(spec.provider in media) many("types",mediaTypes.keys)
        when(spec.provider) {
            MEDIA_ADDED -> choice("addition",additions.keys,"PUBLISHED")
            MEDIA_DELETED -> choice("deletion",deletions.keys,"PERMANENT")
            DOWNLOAD -> choice("result",downloadResults.keys,"SUCCESS")
        }
    }
    fun matches(spec: TriggerSpec, event: TriggerEvent, preparedWatchKey: String? = null): Boolean {
        if(event.provider != spec.provider || !validEvent(event)) return false
        fun value(key: String) = (event.values[key] as? JsonPrimitive)?.contentOrNull
        return when(spec.provider) {
            FILE_CHANGED -> value("watchKey") == (preparedWatchKey ?: watch(spec).key) && value("change") in selected(spec,"changes",changes.keys)
            FILE_WRITTEN -> value("watchKey") == (preparedWatchKey ?: watch(spec).key) && (value("completionEvidence") in setOf("CLOSE_WRITE","CLOSED_MOVE") || text(spec,"completion","STRICT") == "MOVED_IN")
            MEDIA_ADDED -> value("mediaType") in selected(spec,"types",mediaTypes.keys) &&
                if(text(spec,"addition","PUBLISHED") == "INSERTED") value("stage") == "INSERTED" else event.values["published"] == JsonPrimitive(true)
            MEDIA_DELETED -> value("mediaType") in selected(spec,"types",mediaTypes.keys) && text(spec,"deletion","PERMANENT").let { it == "BOTH" || it == value("deletion") }
            DOWNLOAD -> text(spec,"result","SUCCESS").let { it == "BOTH" || it == value("result") }
            SCREEN_RECORD -> true
            else -> false
        }
    }
    private val watchKeyPattern = Regex("[a-f0-9]{64}")
    private val strings = setOf("watchKey","change","path","oldPath","newPath","fileName","completionEvidence",
        "uri","volume","mediaType","mimeType","packageName","stage","deletion","result")
    private val numbers = setOf("mediaId","downloadId","status","reason","totalBytes","downloadedBytes")
    private val booleans = setOf("isDirectory","published")
    /** Authenticated peers still have to supply the precise provider-specific scalar contract. */
    fun validEvent(event: TriggerEvent): Boolean {
        if(event.provider !in ids || event.truncated || event.triggerIds.isNotEmpty() || event.id.length !in 1..128 || event.userId < 0) return false
        val v = event.values
        val keys = when(event.provider) {
            in files -> setOf("watchKey","change","path","oldPath","newPath","fileName","isDirectory","completionEvidence")
            in media -> setOf("uri","volume","mediaId","mediaType","mimeType","packageName","path","fileName","stage","published","deletion")
            DOWNLOAD -> setOf("downloadId","packageName","result","status","reason","totalBytes","downloadedBytes","uri","path","fileName","mimeType")
            else -> setOf("uri","path","fileName","mimeType","packageName")
        }
        if(!v.keys.all { it in keys }) return false
        if(!v.all { (key,value) -> value == JsonNull || value is JsonPrimitive && when(key) {
            in strings -> value.isString && value.content.length <= (if(key in setOf("uri","path","oldPath","newPath")) 4096 else 256) && '\u0000' !in value.content
            in numbers -> !value.isString && value.longOrNull?.let { it >= 0 } == true
            in booleans -> !value.isString && value.booleanOrNull != null
            else -> false
        } }) return false
        fun s(key: String) = (v[key] as? JsonPrimitive)?.contentOrNull
        fun n(key: String) = (v[key] as? JsonPrimitive)?.longOrNull
        fun uri() = s("uri")?.let { it.startsWith("content://") && it.length > 10 } == true
        return when(event.provider) {
            FILE_CHANGED -> s("watchKey")?.matches(watchKeyPattern) == true && s("change") in changes && s("path")?.startsWith('/') == true && v["isDirectory"] is JsonPrimitive
            FILE_WRITTEN -> s("watchKey")?.matches(watchKeyPattern) == true && s("path")?.startsWith('/') == true &&
                v["isDirectory"] == JsonPrimitive(false) && s("completionEvidence") in setOf("CLOSE_WRITE","CLOSED_MOVE","MOVED_IN")
            MEDIA_ADDED, MEDIA_DELETED -> uri() && !s("volume").isNullOrBlank() && n("mediaId") != null && s("mediaType") in mediaTypes &&
                if(event.provider == MEDIA_ADDED) s("stage") in additions && (v["published"] is JsonPrimitive || s("stage")=="INSERTED" && v["published"]==JsonNull) else s("deletion") in setOf("PERMANENT","TRASHED")
            DOWNLOAD -> n("downloadId") != null && n("status")?.let { if(s("result") == "SUCCESS") it == 200L else s("result") == "FAILURE" && it in 400L..599L && it != 490L } == true
            SCREEN_RECORD -> uri()
            else -> false
        }
    }
    fun contextFields(provider: String): List<ContextFieldDescriptor> {
        fun f(key: String, label: String, type: String = "String", nullable: Boolean = true) = ContextFieldDescriptor(key,label,type,nullable)
        val file = listOf(f("path","事件发生时的文件路径"), f("fileName","文件名；来源未提供时为空"))
        return when(provider) {
            in files -> file + listOf(f("change","变化类型：CREATED / MODIFIED / MOVED / DELETED"), f("oldPath","移动前路径；无法关联时为空"),
                f("newPath","移动后路径；移出范围且无法关联时为空"), f("isDirectory","是否目录","Boolean",false),
                f("completionEvidence","完成依据：CLOSE_WRITE / CLOSED_MOVE；MOVED_IN 只表示移入，未证明写完"))
            in media -> file + listOf(f("uri","媒体内容 URI","String",false), f("volume","具体存储卷","String",false),
                f("mediaId","此用户和卷内的媒体记录 ID","Long",false), f("mediaType","IMAGE / VIDEO / AUDIO","String",false),
                f("mimeType","媒体 MIME 类型"), f("packageName","媒体所有者包名")) + if(provider == MEDIA_ADDED)
                listOf(f("stage","INSERTED / PUBLISHED","String",false),f("published","此时是否正式发布；旧来源无法确认时为空","Boolean",true)) else listOf(f("deletion","PERMANENT / TRASHED","String",false))
            DOWNLOAD -> file + listOf(f("downloadId","系统下载任务 ID","Long",false), f("packageName","提交下载的应用"),f("result","SUCCESS / FAILURE","String",false),
                f("status","系统下载原始状态代码","Integer",false),f("reason","失败原因代码","Integer"),f("totalBytes","总字节数","Long"),
                f("downloadedBytes","已下载字节数","Long"),f("uri","系统提供的结果 URI"),f("mimeType","文件 MIME 类型"))
            SCREEN_RECORD -> file + listOf(f("uri","系统录屏成功保存后的最终 URI","String",false),f("mimeType","文件 MIME 类型"),f("packageName","系统录屏宿主包名"))
            else -> emptyList()
        }
    }
}
