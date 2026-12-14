package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.UUID

@Serializable enum class HukoriNetworkIdentity(val label: String) { APPLICATION("应弦应用"), SYSTEM_UI("系统界面 / SystemUI") }
@Serializable enum class HukoriNetworkRoute(val label: String) { SYSTEM("跟随系统网络"), VPN("必须使用 VPN"), DIRECT("非 VPN 网络直连") }
@Serializable enum class HukoriProxyMode(val label: String) { SYSTEM("跟随系统 HTTP 代理"), NONE("不使用 HTTP 代理"), HTTP("指定 HTTP / CONNECT 代理") }
@Serializable data class HukoriProxySpec(val mode: HukoriProxyMode = HukoriProxyMode.SYSTEM, val host: String = "", val port: Int = 8080, val username: String = "", val password: String = "")
@Serializable data class HukoriTlsSpec(val caPem: String = "", val clientPkcs12: String = "", val clientPassword: String = "")
@Serializable data class HukoriNetworkProfile(
    val identity: HukoriNetworkIdentity = HukoriNetworkIdentity.APPLICATION,
    val route: HukoriNetworkRoute = HukoriNetworkRoute.SYSTEM,
    val proxy: HukoriProxySpec = HukoriProxySpec(), val tls: HukoriTlsSpec = HukoriTlsSpec(),
)
@Serializable data class HukoriHttpTimeouts(val connectMs: Long = 10_000, val readMs: Long = 30_000, val writeMs: Long = 30_000, val overallMs: Long = 60_000)
@Serializable data class HukoriRedirectSpec(val follow: Boolean = true, val maximum: Int = 10, val allowHttpsDowngrade: Boolean = false)
@Serializable enum class HukoriCookieMode(val label: String) { NONE("不保存 Cookie"), ACTION("本动作会话"), NAMED("命名持久会话") }
@Serializable data class HukoriCookieSpec(val mode: HukoriCookieMode = HukoriCookieMode.ACTION, val session: String = "")
@Serializable enum class HukoriCacheMode(val label: String) { OFF("关闭缓存"), STANDARD("遵循 HTTP 缓存头"), ONLY_CACHE("仅使用缓存") }
@Serializable enum class HukoriHttpAuthKind(val label: String) { NONE("无"), BASIC("Basic"), BEARER("Bearer") }
@Serializable data class HukoriHttpAuth(val kind: HukoriHttpAuthKind = HukoriHttpAuthKind.NONE, val username: String = "", val password: String = "", val token: String = "")
@Serializable data class HukoriHttpField(val id: String = UUID.randomUUID().toString(), val name: String = "", val value: String = "", val sensitive: Boolean = false, val enabled: Boolean = true, val editor: EditorMetadata = EditorMetadata())
@Serializable enum class HukoriHttpBodyKind(val label: String) { NONE("无"), TEXT("文本"), JSON("JSON"), FORM("URL 编码表单"), MULTIPART("多部分表单 / 文件") }
@Serializable data class HukoriHttpPart(val id: String = UUID.randomUUID().toString(), val name: String = "", val value: String = "", val file: Boolean = false, val fileName: String = "", val contentType: String = "application/octet-stream", val enabled: Boolean = true, val editor: EditorMetadata = EditorMetadata())
@Serializable data class HukoriHttpBody(val kind: HukoriHttpBodyKind = HukoriHttpBodyKind.NONE, val text: String = "", val contentType: String = "text/plain; charset=utf-8", val fields: List<HukoriHttpField> = emptyList(), val parts: List<HukoriHttpPart> = emptyList())
@Serializable enum class HukoriHttpOutputField(val label: String) {
    STATUS("状态码"), BODY("响应正文"), JSON("JSON 响应"), HEADERS("响应头 / 多值"), FINAL_URL("最终 URL"), REDIRECTS("重定向记录"),
    ELAPSED_MS("总耗时 / 毫秒"), TIMING("分阶段耗时"), SENT_BYTES("发送正文字节"), RECEIVED_BYTES("接收正文字节"), PROTOCOL("HTTP 协议"), SUCCESS("是否成功"), ERROR("错误详情"), JSON_POINTER("JSON Pointer 字段"),
}
@Serializable data class HukoriHttpOutput(val id: String = UUID.randomUUID().toString(), val field: HukoriHttpOutputField = HukoriHttpOutputField.BODY, val name: String = "httpBody", val pointer: String = "", val required: Boolean = true, val editor: EditorMetadata = EditorMetadata())
@Serializable data class HukoriHttpRequestSpec(
    val id: String = UUID.randomUUID().toString(), val name: String = "请求", val enabled: Boolean = true,
    val editor: EditorMetadata = EditorMetadata(), val invalidInputs: Map<String,String> = emptyMap(),
    val url: String = "", val method: String = "GET", val query: List<HukoriHttpField> = emptyList(), val headers: List<HukoriHttpField> = emptyList(),
    val body: HukoriHttpBody = HukoriHttpBody(), val auth: HukoriHttpAuth = HukoriHttpAuth(),
    val network: HukoriNetworkProfile = HukoriNetworkProfile(), val timeouts: HukoriHttpTimeouts = HukoriHttpTimeouts(),
    val redirects: HukoriRedirectSpec = HukoriRedirectSpec(), val safeRetries: Int = 1,
    val cookies: HukoriCookieSpec = HukoriCookieSpec(), val cache: HukoriCacheMode = HukoriCacheMode.OFF,
    val maximumBodyBytes: Long = 1_048_576, val successCodes: String = "200-299",
    val outputs: List<HukoriHttpOutput> = listOf(HukoriHttpOutput(field=HukoriHttpOutputField.STATUS,name="httpCode"), HukoriHttpOutput(), HukoriHttpOutput(field=HukoriHttpOutputField.SUCCESS,name="httpSuccess")),
)
@Serializable enum class HukoriHttpBatchMode(val label: String) { SEQUENTIAL("顺序请求"), PARALLEL("有界并行") }
@Serializable enum class HukoriHttpFailureMode(val label: String) { COLLECT_ALL("收集全部结果"), STOP("遇到首个错误停止本批") }
@Serializable data class HukoriHttpBatchSpec(val version: Int = 1, val mode: HukoriHttpBatchMode = HukoriHttpBatchMode.SEQUENTIAL, val concurrency: Int = 4, val failureMode: HukoriHttpFailureMode = HukoriHttpFailureMode.COLLECT_ALL, val requests: List<HukoriHttpRequestSpec> = listOf(HukoriHttpRequestSpec()), val invalidInputs: Map<String,String> = emptyMap())
@Serializable data class HukoriNetworkError(val code: String, val message: String)
@Serializable enum class HukoriHttpState { COMPLETED, FAILED, CANCELLED, NOT_STARTED, DISABLED }
@Serializable data class HukoriHttpRedirect(val code: Int, val from: String, val to: String, val method: String)
@Serializable data class HukoriHttpTiming(val elapsedMs: Long = 0, val dnsMs: Long = 0, val connectMs: Long = 0, val tlsMs: Long = 0, val firstResponseHeadersMs: Long? = null, val sentBytes: Long = 0, val receivedBytes: Long = 0, val connectionReused: Boolean = false)
@Serializable enum class HukoriJsonState { NOT_REQUESTED, VALUE, MISSING, INVALID }
@Serializable data class HukoriJsonExtraction(val state: HukoriJsonState, val value: JsonElement = JsonNull, val error: String = "")
@Serializable data class HukoriHttpOutcome(
    val requestId: String, val state: HukoriHttpState = HukoriHttpState.COMPLETED, val status: Int? = null,
    val body: String? = null, val json: JsonElement = JsonNull, val jsonState: HukoriJsonState = HukoriJsonState.NOT_REQUESTED,
    val headers: Map<String,List<String>> = emptyMap(), val finalUrl: String = "", val protocol: String = "",
    val redirects: List<HukoriHttpRedirect> = emptyList(), val timing: HukoriHttpTiming = HukoriHttpTiming(),
    val bodyBytes: Long = 0, val success: Boolean = false, val error: HukoriNetworkError? = null,
    val extractions: Map<String,HukoriJsonExtraction> = emptyMap(),
)
@Serializable enum class HukoriDownloadOperation(val label: String) { CREATE("创建下载"), QUERY("查询任务"), WAIT("等待任务完成"), PAUSE("暂停任务"), RESUME("恢复任务"), CANCEL("取消任务"), FORGET("移除结束记录 / 不删除文件") }
@Serializable enum class HukoriDownloadMode(val label: String) { WAIT("等待完成"), BACKGROUND("独立后台任务") }
@Serializable enum class HukoriDownloadStorage(val label: String) { DIRECTORY("自定义目录"), SAF("系统文件选择器授权的目录") }
@Serializable enum class HukoriDownloadCollision(val label: String) { RENAME("自动改名"), ERROR("同名时失败"), OVERWRITE("明确覆盖同名文件") }
@Serializable data class HukoriDownloadDestination(
    val identity: HukoriNetworkIdentity = HukoriNetworkIdentity.APPLICATION, val storage: HukoriDownloadStorage = HukoriDownloadStorage.DIRECTORY,
    val directory: String = "", val fileName: String = "", val collision: HukoriDownloadCollision = HukoriDownloadCollision.RENAME,
)
@Serializable enum class HukoriDownloadOutputField(val label: String) { TASK_ID("任务 ID"), STATUS("任务状态"), SUCCESS("已完成"), URI("文件 URI"), PATH("真实路径"), BYTES("已下载字节"), TOTAL("总字节"), SHA256("SHA-256"), ERROR("错误详情") }
@Serializable data class HukoriDownloadOutput(val id: String = UUID.randomUUID().toString(), val field: HukoriDownloadOutputField = HukoriDownloadOutputField.TASK_ID, val name: String = "downloadTaskId", val editor: EditorMetadata = EditorMetadata())
@Serializable data class HukoriDownloadSpec(
    val invalidInputs: Map<String,String> = emptyMap(),
    val version: Int = 1, val operation: HukoriDownloadOperation = HukoriDownloadOperation.CREATE, val taskId: String = "",
    val mode: HukoriDownloadMode = HukoriDownloadMode.WAIT, val request: HukoriHttpRequestSpec = HukoriHttpRequestSpec(outputs=emptyList(),cookies=HukoriCookieSpec(HukoriCookieMode.NONE)),
    val destination: HukoriDownloadDestination = HukoriDownloadDestination(), val resume: Boolean = true,
    val connections: Int = 4, val segmentThresholdBytes: Long = 8L*1024*1024, val checksum: Boolean = false, val expectedSha256: String = "",
    val automaticRecovery: Boolean = true, val transferTimeoutMs: Long = 0,
    val outputs: List<HukoriDownloadOutput> = listOf(HukoriDownloadOutput(),HukoriDownloadOutput(field=HukoriDownloadOutputField.STATUS,name="downloadStatus"),HukoriDownloadOutput(field=HukoriDownloadOutputField.URI,name="downloadUri"),HukoriDownloadOutput(field=HukoriDownloadOutputField.PATH,name="downloadPath")),
)
@Serializable enum class HukoriDownloadState { QUEUED, RUNNING, VERIFYING, PUBLISHING, COMPLETED, PAUSED, WAITING_NETWORK, WAITING_BACKEND, INTERRUPTED, FAILED, CANCELLED, STOPPED;
    val label: String get() = when(this) {
        QUEUED -> "已排队"; RUNNING -> "下载中"; VERIFYING -> "校验中"; PUBLISHING -> "保存中"; COMPLETED -> "已完成"
        PAUSED -> "已暂停"; WAITING_NETWORK -> "等待所选网络"; WAITING_BACKEND -> "等待原身份后端"; INTERRUPTED -> "已中断 / 可恢复"
        FAILED -> "失败"; CANCELLED -> "已取消"; STOPPED -> "已由系统停止 / 需手动恢复"
    }
    val terminal: Boolean get() = this in setOf(COMPLETED,FAILED,CANCELLED,STOPPED)
}
@Serializable data class HukoriDownloadSegment(val start: Long, val end: Long, val completed: Long = 0)
@Serializable data class HukoriDownloadCheckpoint(val requestDigest: String = "", val finalUrl: String = "", val etag: String = "", val lastModified: String = "", val total: Long = -1, val segments: List<HukoriDownloadSegment> = emptyList())
@Serializable data class HukoriDownloadTaskSnapshot(
    val id: String, val name: String = "", val state: HukoriDownloadState = HukoriDownloadState.QUEUED,
    val downloadedBytes: Long = 0, val totalBytes: Long = -1, val uri: String? = null, val path: String? = null, val sha256: String? = null,
    val error: HukoriNetworkError? = null, val createdAt: Long = 0, val updatedAt: Long = 0, val revision: Long = 0,
    val atomicPublication: Boolean? = null,
    val networkIdentity: HukoriNetworkIdentity = HukoriNetworkIdentity.APPLICATION, val savingIdentity: HukoriNetworkIdentity = HukoriNetworkIdentity.APPLICATION,
)

/** Typed outputs published once by the engine, never by a late background callback. */
class HukoriNetworkActionResult(val values: Map<String,Any?>, val summary: Any?, val summaryKey: String) {
    fun outputs(primary: String): Map<String,Any?> = LinkedHashMap(values).apply {
        val key=primary.ifBlank { summaryKey }; require(key !in this) { "上下文变量名称重复：$key" }; put(key, summary)
    }
    fun redacted(outputs: Map<String,Any?>) = outputs.mapValues { "[网络动作输出已隐藏]" }
}

object HukoriNetworkActions {
    const val HTTP = "network.http"
    const val DOWNLOAD = "network.download"
    const val MIN_RUNTIME_VERSION = 58
    const val MAX_CONFIG_BYTES = 262_144
    const val MAX_RESPONSE_BYTES = 4_194_304L
    const val MAX_BATCH_BYTES = 8_388_608L
    val providers = setOf(HTTP, DOWNLOAD)
    val builtins = listOf(
        CapabilityDefinition("builtin.network.http",1,CapabilityKind.ACTION,"HTTP 请求","顺序或并行执行多个 HTTP 请求，输出状态码、正文及自定义 JSON 字段。",category="网络",icon="material:Http",script=ScriptNode(provider=HTTP),createdAt=0),
        CapabilityDefinition("builtin.network.download",1,CapabilityKind.ACTION,"下载文件","可恢复的流式下载；网络与保存身份独立选择，支持后台、分段、SHA-256 和自定义目录。",category="网络",icon="material:Download",script=ScriptNode(provider=DOWNLOAD),createdAt=0),
    )
    private inline fun <reified T> parse(node: ScriptNode, key: String, default: () -> T): T {
        val values=node.configuration+node.boundParameters+node.component?.arguments.orEmpty()
        require(values.keys.all { it==key }) { "未知网络动作配置" }
        val raw=values[key] ?: return default()
        val text=if(raw is JsonPrimitive && raw.isString)raw.content else raw.toString()
        require(text.toByteArray().size<=MAX_CONFIG_BYTES) { "网络配置过大" }
        DictionaryValues.checkJsonDepth(text,16)
        return Wire.json.decodeFromString(text)
    }
    fun providerOf(node: ScriptNode): String = node.component?.id?.removePrefix("builtin.")?.takeIf { it in providers } ?: node.provider
    fun http(node: ScriptNode): HukoriHttpBatchSpec = parse(node,"http") {
        HukoriHttpBatchSpec(requests=listOf(HukoriHttpRequestSpec(id="request-1",outputs=listOf(
            HukoriHttpOutput(id="status",field=HukoriHttpOutputField.STATUS,name="httpCode"),
            HukoriHttpOutput(id="body"),HukoriHttpOutput(id="success",field=HukoriHttpOutputField.SUCCESS,name="httpSuccess")))))
    }
    fun download(node: ScriptNode): HukoriDownloadSpec = parse(node,"download") {
        HukoriDownloadSpec(request=HukoriHttpRequestSpec(id="download-request",outputs=emptyList(),cookies=HukoriCookieSpec(HukoriCookieMode.NONE)),
            outputs=listOf(HukoriDownloadOutput(id="task"),HukoriDownloadOutput(id="state",field=HukoriDownloadOutputField.STATUS,name="downloadStatus"),
                HukoriDownloadOutput(id="uri",field=HukoriDownloadOutputField.URI,name="downloadUri"),HukoriDownloadOutput(id="path",field=HukoriDownloadOutputField.PATH,name="downloadPath")))
    }
    fun withConfiguration(node: ScriptNode, config: Map<String,JsonElement>): ScriptNode = if(node.component!=null)
        node.copy(component=node.component.copy(arguments=node.component.arguments+config))
        else node.copy(configuration=node.configuration+config,boundParameters=node.boundParameters-config.keys)
    fun configuration(spec: HukoriHttpBatchSpec) = mapOf("http" to Wire.json.encodeToJsonElement(spec))
    fun configuration(spec: HukoriDownloadSpec) = mapOf("download" to Wire.json.encodeToJsonElement(spec))
    fun validate(node: ScriptNode, deferred: Boolean = true) = when(node.provider) {
        HTTP -> validate(http(node),deferred,node.outputKey.ifBlank { "httpResults" })
        DOWNLOAD -> validate(download(node),deferred,node.outputKey.ifBlank { "downloadResult" })
        else -> Unit
    }
    private fun names(values: List<String>, primary: String) {
        (values+primary).forEach(ContextOutputNames::checkName)
        require((values+primary).distinct().size==values.size+1) { "网络输出变量名称重复" }
    }
    private fun ids(values: List<String>) { require(values.size==values.distinct().size && values.all { it.length in 1..128 }) { "网络集合条目标识重复或无效" } }
    fun validate(spec: HukoriHttpBatchSpec, deferred: Boolean = false, primary: String = "httpResults") {
        require(spec.mode!=HukoriHttpBatchMode.PARALLEL || spec.invalidInputs.isEmpty()) { "请修正 HTTP 批次数值字段" }
        require(spec.version==1 && spec.requests.size in 1..64 && spec.concurrency in 1..16) { "HTTP 批次版本、数量或并行度无效" }
        ids(spec.requests.map { it.id }); names(spec.requests.filter { it.enabled }.flatMap { it.outputs.map(HukoriHttpOutput::name) },primary)
        spec.requests.filter { it.enabled }.forEach { validate(it,deferred) }
        if(spec.mode==HukoriHttpBatchMode.PARALLEL) {
            val outputs=spec.requests.filter { it.enabled }.flatMap { it.outputs.map(HukoriHttpOutput::name) }.toSet()
            val source=object:InputReferences.Source { override fun names(kind: InputReferences.Kind)=outputs; override fun get(kind:InputReferences.Kind,name:String)=null }
            require(spec.requests.filter { it.enabled }.none { r -> texts(r).any { text -> InputReferences.dependencies(text,source).any { it.first==InputReferences.Kind.CONTEXT && it.second.substringBefore('.').substringBefore('[') in outputs } } }) { "并行请求不能引用本批次输出，请改用顺序请求" }
        }
    }
    fun validate(spec: HukoriHttpRequestSpec, deferred: Boolean = false) {
        require(spec.invalidInputs.keys.none { it!="proxyPort" || spec.network.proxy.mode==HukoriProxyMode.HTTP }) { "请修正请求中的数值字段" }
        require(spec.name.length<=128 && spec.id.length in 1..128 && spec.editor.name.length<=256)
        fun dynamic(value: String)=deferred && InputReferences.mayDeferValidation(value)
        require(spec.url.length<=8192 && (dynamic(spec.url) || (spec.url.startsWith("https://",true)||spec.url.startsWith("http://",true)))) { "请输入 HTTP / HTTPS URL" }
        require(spec.method.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,32}"))) { "HTTP 方法无效" }
        require(spec.method.uppercase() !in setOf("GET","HEAD") || spec.body.kind==HukoriHttpBodyKind.NONE) { "GET / HEAD 不支持请求体" }
        require(spec.safeRetries in 0..3 && spec.redirects.maximum in 0..20 && spec.maximumBodyBytes in 1..MAX_RESPONSE_BYTES)
        require(listOf(spec.timeouts.connectMs,spec.timeouts.readMs,spec.timeouts.writeMs).all { it in 1..300_000 } && spec.timeouts.overallMs in 1..3_600_000) { "HTTP 超时超出范围" }
        require(spec.query.size<=128 && spec.headers.size<=128 && spec.body.fields.size<=128 && spec.body.parts.size<=32 && spec.outputs.size<=128) { "HTTP 集合过大" }
        ids(spec.query.map{it.id}); ids(spec.headers.map{it.id}); ids(spec.body.fields.map{it.id}); ids(spec.body.parts.map{it.id}); ids(spec.outputs.map{it.id})
        spec.headers.filter { it.enabled }.forEach { require(it.name.length<=256 && it.value.length<=8192 && (dynamic(it.name)||it.name.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+"))) && '\r' !in it.value && '\n' !in it.value) { "HTTP 请求头无效" }; require(!it.name.equals("Proxy-Authorization",true)) { "代理认证请在代理设置中填写" } }
        require(spec.successCodes.length<=512); acceptedCodes(spec.successCodes)
        require(spec.cookies.mode!=HukoriCookieMode.NAMED || dynamic(spec.cookies.session) || spec.cookies.session.matches(Regex("[a-zA-Z0-9_.-]{1,64}"))) { "请填写命名 Cookie 会话" }
        require(spec.network.proxy.mode!=HukoriProxyMode.HTTP || spec.network.proxy.port in 1..65535)
        require(spec.network.proxy.mode!=HukoriProxyMode.HTTP || spec.network.proxy.host.isNotBlank()) { "请填写代理地址" }
        require(spec.network.tls.caPem.length<=65_536 && spec.network.tls.clientPkcs12.length<=4096) { "证书配置过大" }
        require(spec.body.text.toByteArray().size<=MAX_CONFIG_BYTES)
        (spec.query + spec.body.fields).filter { it.enabled }.forEach { require(it.name.length<=256 && it.value.toByteArray().size<=65_536) { "请求字段超过预算" } }
        require(listOf(spec.auth.username,spec.auth.password,spec.auth.token,spec.network.proxy.username,spec.network.proxy.password).all { it.length<=16_384 }) { "认证字段超过预算" }
        spec.outputs.forEach { ContextOutputNames.checkName(it.name); if(it.field==HukoriHttpOutputField.JSON_POINTER) pointerTokens(it.pointer) }
    }
    fun validate(spec: HukoriDownloadSpec, deferred: Boolean = false, primary: String = "downloadResult") {
        require(spec.operation!=HukoriDownloadOperation.CREATE || spec.invalidInputs.isEmpty()) { "请修正下载数值字段" }
        require(spec.version==1); ids(spec.outputs.map{it.id}); names(spec.outputs.map{it.name},primary)
        if(spec.operation!=HukoriDownloadOperation.CREATE) { require(spec.taskId.length in 1..128) { "请填写下载任务 ID" }; return }
        validate(spec.request,deferred)
        require(spec.request.method.uppercase()=="GET" && spec.request.body.kind==HukoriHttpBodyKind.NONE) { "下载使用 GET 请求" }
        require(spec.connections in 1..8 && spec.segmentThresholdBytes>=1_048_576 && spec.transferTimeoutMs in 0..604_800_000) { "下载分段或超时配置无效" }
        val d=spec.destination
        require(d.storage!=HukoriDownloadStorage.SAF || d.collision!=HukoriDownloadCollision.OVERWRITE) { "SAF 无通用原子覆盖协议，请选择改名或同名失败" }
        require(d.fileName.length in 0..180 && d.directory.length<=4096)
        if(d.fileName.isNotBlank() && !(deferred && InputReferences.mayDeferValidation(d.fileName))) require(d.fileName !in setOf(".","..") && d.fileName.none { it=='/'||it=='\\'||it.code<32 }) { "文件名不能包含路径" }
        if(d.storage==HukoriDownloadStorage.SAF && !(deferred && InputReferences.mayDeferValidation(d.directory))) require(d.directory.startsWith("content://")) { "请先通过系统选择器授权目录" }
        if(d.storage==HukoriDownloadStorage.DIRECTORY && d.directory.isNotBlank() && !(deferred && InputReferences.mayDeferValidation(d.directory))) require(d.directory.startsWith('/') && d.directory.split('/').none { it==".." || it=="." }) { "自定义目录须为绝对路径" }
        if(spec.expectedSha256.isNotBlank() && !(deferred && InputReferences.mayDeferValidation(spec.expectedSha256))) require(spec.expectedSha256.matches(Regex("[a-fA-F0-9]{64}"))) { "SHA-256 应为 64 位十六进制" }
    }
    fun acceptedCodes(text: String): Set<Int> = text.split(',').flatMap { part ->
        val pair=part.trim().split('-'); require(pair.size in 1..2)
        val first=pair[0].toInt(); val last=if(pair.size==2)pair[1].toInt() else first
        require(first in 100..599 && last in first..599) { "状态码范围无效" }; (first..last).toList()
    }.toSet()
    /** Only executed fields participate in reference capture / parallel dependency checks. */
    fun texts(r: HukoriHttpRequestSpec): List<String> = buildList {
        add(r.url)
        (r.query+r.headers).filter { it.enabled }.forEach { add(it.name);add(it.value) }
        when(r.body.kind) {
            HukoriHttpBodyKind.TEXT,HukoriHttpBodyKind.JSON -> add(r.body.text)
            HukoriHttpBodyKind.FORM -> r.body.fields.filter { it.enabled }.forEach { add(it.name);add(it.value) }
            HukoriHttpBodyKind.MULTIPART -> r.body.parts.filter { it.enabled }.forEach { add(it.name);add(it.value);if(it.file) { add(it.fileName);add(it.contentType) } }
            else -> Unit
        }
        when(r.auth.kind) {
            HukoriHttpAuthKind.BASIC -> { add(r.auth.username);add(r.auth.password) }
            HukoriHttpAuthKind.BEARER -> add(r.auth.token)
            else -> Unit
        }
        if(r.cookies.mode==HukoriCookieMode.NAMED)add(r.cookies.session)
        if(r.network.proxy.mode==HukoriProxyMode.HTTP) { add(r.network.proxy.host);add(r.network.proxy.username);add(r.network.proxy.password) }
        add(r.network.tls.caPem);add(r.network.tls.clientPkcs12)
        if(r.network.tls.clientPkcs12.isNotBlank())add(r.network.tls.clientPassword)
    }
    fun checkJson(text:String) {
        DictionaryValues.checkJsonDepth(text,64)
        var quoted=false;var escaped=false;var tokens=0
        for(c in text) {
            if(quoted) { if(escaped)escaped=false else if(c=='\\')escaped=true else if(c=='"')quoted=false }
            else if(c=='"')quoted=true else if(c in "{[:,") { require(++tokens<=16_384) { "JSON 结构超过 16384 项预算" } }
        }
    }
    fun resolve(r: HukoriHttpRequestSpec, source: InputReferences.Source): HukoriHttpRequestSpec {
        fun text(t:String)=InputReferences.render(InputReferences.resolve(t,source).value)
        fun field(f:HukoriHttpField)=f.copy(name=text(f.name),value=text(f.value))
        return r.copy(url=text(r.url),query=r.query.map(::field),headers=r.headers.map(::field),body=r.body.copy(text=text(r.body.text),fields=r.body.fields.map(::field),parts=r.body.parts.map { it.copy(name=text(it.name),value=text(it.value),fileName=text(it.fileName),contentType=text(it.contentType)) }),
            auth=r.auth.copy(username=text(r.auth.username),password=text(r.auth.password),token=text(r.auth.token)),cookies=r.cookies.copy(session=text(r.cookies.session)),network=r.network.copy(proxy=r.network.proxy.copy(host=text(r.network.proxy.host),username=text(r.network.proxy.username),password=text(r.network.proxy.password)),tls=r.network.tls.copy(caPem=text(r.network.tls.caPem),clientPkcs12=text(r.network.tls.clientPkcs12),clientPassword=text(r.network.tls.clientPassword)))).also { validate(it) }
    }
    fun deriveFileNameFromUrl(url: String): String {
        val rawPath = runCatching { java.net.URI(url.trim()).rawPath }.getOrNull()
            ?: run {
                val stripped = url.trim().substringBefore('#').substringBefore('?')
                val schemeEnd = stripped.indexOf("://")
                if (schemeEnd >= 0) {
                    val pathStart = stripped.indexOf('/', schemeEnd + 3)
                    if (pathStart >= 0) stripped.substring(pathStart) else ""
                } else stripped
            }
        val cleanPath = rawPath.trimEnd('/')
        if (cleanPath.isBlank()) return "download.bin"
        val segment = cleanPath.substringAfterLast('/', "")
            .let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            .filterNot { it == '/' || it == '\\' || it.code < 32 }
            .trim()
            .take(180)
        return if (segment.isBlank() || segment == "." || segment == "..") "download.bin" else segment
    }
    fun resolve(spec: HukoriDownloadSpec, source: InputReferences.Source): HukoriDownloadSpec {
        fun text(t:String)=InputReferences.render(InputReferences.resolve(t,source).value)
        val resolvedReq = if(spec.operation==HukoriDownloadOperation.CREATE)resolve(spec.request,source)else spec.request
        val resolvedName = text(spec.destination.fileName).trim().ifBlank { deriveFileNameFromUrl(resolvedReq.url) }
        return spec.copy(taskId=text(spec.taskId),request=resolvedReq,destination=spec.destination.copy(directory=text(spec.destination.directory),fileName=resolvedName),expectedSha256=text(spec.expectedSha256)).also { validate(it) }
    }
    fun pointerTokens(pointer: String): List<String> {
        require(pointer.length<=4096 && (pointer.isEmpty() || pointer.startsWith('/'))) { "JSON Pointer 以 / 开头，空值表示根节点" }
        if(pointer.isEmpty())return emptyList()
        return pointer.substring(1).split('/').map { token -> require(!Regex("~(?![01])").containsMatchIn(token)) { "JSON Pointer 只能用 ~0 / ~1 转义" }; token.replace("~1","/").replace("~0","~") }
    }
    fun extract(root: JsonElement,pointer: String): HukoriJsonExtraction {
        var current=root
        pointerTokens(pointer).forEach { key ->
            current=when(val value=current) {
                is JsonObject -> value[key]
                is JsonArray -> key.takeIf { it=="0" || it.matches(Regex("[1-9][0-9]*")) }?.toIntOrNull()?.let(value::getOrNull)
                else -> null
            } ?: return HukoriJsonExtraction(HukoriJsonState.MISSING,error="JSON 字段不存在")
        }
        return HukoriJsonExtraction(HukoriJsonState.VALUE,current)
    }
    fun native(value: JsonElement): Any? = when(value) {
        JsonNull -> null
        is JsonObject -> value.mapValues { native(it.value) }
        is JsonArray -> value.map(::native)
        is JsonPrimitive -> if(value.isString)value.content else value.booleanOrNull ?: value.longOrNull ?: value.content.toBigDecimalOrNull() ?: value.content
    }
    fun outputs(spec:HukoriHttpRequestSpec,result:HukoriHttpOutcome): Map<String,Any?> {
        val converted=java.util.IdentityHashMap<JsonElement,Any?>()
        fun shared(value:JsonElement):Any? {
            if(!converted.containsKey(value))converted[value]=native(value)
            return converted[value]
        }
        return spec.outputs.associate { binding -> binding.name to when(binding.field) {
        HukoriHttpOutputField.STATUS -> result.status; HukoriHttpOutputField.BODY -> result.body; HukoriHttpOutputField.JSON -> shared(result.json)
        HukoriHttpOutputField.HEADERS -> result.headers; HukoriHttpOutputField.FINAL_URL -> result.finalUrl
        HukoriHttpOutputField.REDIRECTS -> native(Wire.json.encodeToJsonElement(result.redirects)); HukoriHttpOutputField.ELAPSED_MS -> result.timing.elapsedMs
        HukoriHttpOutputField.TIMING -> native(Wire.json.encodeToJsonElement(result.timing)); HukoriHttpOutputField.SENT_BYTES -> result.timing.sentBytes
        HukoriHttpOutputField.RECEIVED_BYTES -> result.bodyBytes; HukoriHttpOutputField.PROTOCOL -> result.protocol; HukoriHttpOutputField.SUCCESS -> result.success
        HukoriHttpOutputField.ERROR -> result.error?.let { mapOf("code" to it.code,"message" to it.message) }
        HukoriHttpOutputField.JSON_POINTER -> result.extractions[binding.id]?.let { shared(it.value) }
    } }
    }
    fun outputs(spec:HukoriDownloadSpec,result:HukoriDownloadTaskSnapshot): Map<String,Any?> = spec.outputs.associate { it.name to when(it.field) {
        HukoriDownloadOutputField.TASK_ID -> result.id; HukoriDownloadOutputField.STATUS -> result.state.name; HukoriDownloadOutputField.SUCCESS -> (result.state==HukoriDownloadState.COMPLETED)
        HukoriDownloadOutputField.URI -> result.uri; HukoriDownloadOutputField.PATH -> result.path; HukoriDownloadOutputField.BYTES -> result.downloadedBytes; HukoriDownloadOutputField.TOTAL -> result.totalBytes
        HukoriDownloadOutputField.SHA256 -> result.sha256; HukoriDownloadOutputField.ERROR -> result.error?.let { e -> mapOf("code" to e.code,"message" to e.message) }
    } }
}
