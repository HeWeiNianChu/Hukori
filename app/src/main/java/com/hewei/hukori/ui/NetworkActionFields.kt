package com.hewei.hukori.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable internal fun NetworkActionFields(vm: HukoriViewModel, node: ScriptNode, description: String? = null, change: (ScriptNode) -> Unit) {
    if (node.provider == HukoriNetworkActions.HTTP) {
        val value = HukoriNetworkActions.http(node)
        fun set(next: HukoriHttpBatchSpec) = change(HukoriNetworkActions.withConfiguration(node, HukoriNetworkActions.configuration(next)))
        val isSingle = value.requests.size == 1
        if (isSingle) {
            val single = value.requests.first()
            fun updateSingle(next: HukoriHttpRequestSpec) = set(value.copy(requests = listOf(next)))
            val methods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "TRACE")
            FormFields {
                EditorField("URL / HTTP 或 HTTPS", single.url, reference = true, referenceKey = "network.${node.id}.requests/${single.id}.url") {
                    updateSingle(single.copy(url = it))
                }
            }
            FormPreferences {
                CapabilityChoice("HTTP 方法", single.method.takeIf { it in methods } ?: "CUSTOM", methods + "CUSTOM", { if (it == "CUSTOM") "自定义" else it }) {
                    val method = if (it == "CUSTOM") "X-METHOD" else it
                    updateSingle(single.copy(method = method, body = if (method in setOf("GET", "HEAD")) single.body.copy(kind = HukoriHttpBodyKind.NONE) else single.body))
                }
            }
            HukoriReveal(single.method !in methods, scene = HukoriDisclosureScene.DependentField) {
                FormFields { EditorField("自定义方法", single.method) { updateSingle(single.copy(method = it)) } }
            }
            val detailSummary = buildList {
                if (single.invalidInputs.isNotEmpty()) add("输入有误")
                if (single.query.isNotEmpty()) add("${single.query.size} 参数")
                if (single.headers.isNotEmpty()) add("${single.headers.size} 请求头")
                if (single.body.kind != HukoriHttpBodyKind.NONE) add(single.body.kind.label)
                if (single.auth.kind != HukoriHttpAuthKind.NONE) add(single.auth.kind.label)
            }.joinToString(" / ").takeIf(String::isNotBlank)
            FormSection("更多请求配置", initial = single.invalidInputs.isNotEmpty(), summary = detailSummary, errorSummary = single.invalidInputs.isNotEmpty()) {
                NetworkRequestFields(vm, node.id, "requests/${single.id}", single, download = false, includeUrlAndMethod = false) { updateSingle(it) }
            }
            TextButton(
                text = "添加更多请求（批量）",
                onClick = {
                    val extra = HukoriHttpRequestSpec(
                        name = "请求 ${value.requests.size + 1}",
                        outputs = listOf(
                            HukoriHttpOutput(field = HukoriHttpOutputField.STATUS, name = "httpCode${value.requests.size + 1}"),
                            HukoriHttpOutput(field = HukoriHttpOutputField.BODY, name = "httpBody${value.requests.size + 1}"),
                            HukoriHttpOutput(field = HukoriHttpOutputField.SUCCESS, name = "httpSuccess${value.requests.size + 1}"),
                        ),
                    )
                    set(value.copy(requests = value.requests + extra))
                },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            FormPreferences {
                NetworkChoice("执行方式", value.mode, HukoriHttpBatchMode.entries, { it.label }) { set(value.copy(mode = it)) }
                NetworkChoice("本批错误处理", value.failureMode, HukoriHttpFailureMode.entries, { it.label }) { set(value.copy(failureMode = it)) }
            }
            HukoriReveal(value.mode == HukoriHttpBatchMode.PARALLEL, scene = HukoriDisclosureScene.DependentField) {
                NetworkNumber("并行请求数 / 1–16", value.concurrency.toLong(), 1..16, "concurrency", value.invalidInputs) { number, invalid ->
                    set(value.copy(concurrency = number.toInt(), invalidInputs = invalid))
                }
            }
            NodeCollectionLink(vm, node.id, "requests", "请求列表（批量）", value.requests.size)
        }
        EditorField("结果汇总变量名 / 留空为 httpResults", node.outputKey) { change(node.copy(outputKey = it)) }
        FormSection("说明与批量策略", initial = false) {
            HintText("每个请求都可独立编辑多个响应变量。顺序请求可以引用前面请求的输出；并行请求使用开始时的输入快照，不能引用本批输出。收集全部保留每项成功或失败的结果，首错停止只停止本批，不代替整条指令的运行策略。", continuation = description)
        }
    } else {
        val value = HukoriNetworkActions.download(node)
        fun set(next: HukoriDownloadSpec) = change(HukoriNetworkActions.withConfiguration(node, HukoriNetworkActions.configuration(next)))
        FormPreferences { NetworkChoice("操作", value.operation, HukoriDownloadOperation.entries, { it.label }) { set(value.copy(operation = it)) } }
        HukoriFormSwap(value.operation == HukoriDownloadOperation.CREATE) { create ->
            if (create) FormBlocks {
                FormPreferences { NetworkChoice("完成方式", value.mode, HukoriDownloadMode.entries, { it.label }) { set(value.copy(mode = it)) } }
                FormSection("下载请求", initial = true) {
                    NetworkRequestFields(vm, node.id, "request", value.request, download = true) { set(value.copy(request = it)) }
                }
                FormSection("保存位置与身份", initial = true) { NetworkDestinationFields("network.${node.id}.destination", value.destination) { set(value.copy(destination = it)) } }
                val transferHasError = listOf("connections", "segmentThreshold", "transferTimeout").any { it in value.invalidInputs }
                val transferSummary = buildList {
                    if (transferHasError) add("输入有误")
                    if (!value.resume) add("禁用续传")
                    if (value.checksum) add("SHA-256")
                    if (value.connections != 4) add("${value.connections} 连接")
                }.joinToString(" / ").takeIf(String::isNotBlank)
                FormSection("断点 / 分段 / 校验", initial = transferHasError, summary = transferSummary, errorSummary = transferHasError) {
                    FormPreferences {
                        FormSwitchPreference("安全断点续传", value.resume, { set(value.copy(resume = it)) })
                        FormSwitchPreference("后台任务自动恢复", value.automaticRecovery, { set(value.copy(automaticRecovery = it)) }, summary = "网络或原身份后端恢复时继续；系统明确停止后需手动恢复")
                        FormSwitchPreference("计算 SHA-256", value.checksum, { set(value.copy(checksum = it)) })
                    }
                    FormFields {
                        NetworkNumber("最大连接数 / 1–8", value.connections.toLong(), 1..8, "connections", value.invalidInputs) { n, errors -> set(value.copy(connections = n.toInt(), invalidInputs = errors)) }
                        NetworkNumber("启用分段的最小文件大小 / MiB", value.segmentThresholdBytes / 1_048_576, 1..4096, "segmentThreshold", value.invalidInputs) { n, errors -> set(value.copy(segmentThresholdBytes = n * 1_048_576, invalidInputs = errors)) }
                        EditorField("预期 SHA-256 / 可选", value.expectedSha256, reference = true, referenceKey = "network.${node.id}.sha256") { set(value.copy(expectedSha256 = it)) }
                        NetworkDurationNumber("整次传输截止（0 为不限）", value.transferTimeoutMs, 0L..604_800_000L, "transferTimeout", value.invalidInputs) { n, errors -> set(value.copy(transferTimeoutMs = n, invalidInputs = errors)) }
                    }
                    FormSection("分段与 ETag 说明", initial = false) {
                        HintText("只有服务器实际支持 Range 且提供强 ETag 才分段或续传。资源改变时不拼接旧数据；不支持分段则安全重下单流。校验通过后才发布最终文件。")
                    }
                }
            } else FormFields {
                EditorField("下载任务 ID", value.taskId, reference = true, referenceKey = "network.${node.id}.task") { set(value.copy(taskId = it)) }
                HintText("填写创建下载返回的任务 ID，例如 {downloadTaskId}。等待订阅当前运行；完成、暂停、失败或因身份/网络阻塞时返回当前状态，成功变量仅在已完成时为 true；后台任务不会回写已结束的动作上下文。")
            }
        }
        NodeCollectionLink(vm, node.id, "outputs", "下载输出变量", value.outputs.size)
        EditorField("结果汇总变量名 / 留空为 downloadResult", node.outputKey) { change(node.copy(outputKey = it)) }
        FormSection("后台下载说明", initial = false) {
            HintText("后台模式返回已持久化的任务 ID，不代表下载完成。可在设置 / 下载管理中查看进度、暂停、恢复或取消；自动指令使用普通系统作业，不冒充用户发起的长任务。", continuation = description)
        }
    }
}

@Composable internal fun NetworkRequestFields(
    vm: HukoriViewModel,
    nodeId: String,
    address: String,
    value: HukoriHttpRequestSpec,
    download: Boolean = false,
    includeUrlAndMethod: Boolean = true,
    change: (HukoriHttpRequestSpec) -> Unit,
) {
    val key = "network.$nodeId.$address"
    if (includeUrlAndMethod) {
        FormFields { EditorField("URL / HTTP 或 HTTPS", value.url, reference = true, referenceKey = "$key.url") { change(value.copy(url = it)) } }
        if (!download) FormBlocks {
            val methods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "TRACE")
            FormPreferences { CapabilityChoice("HTTP 方法", value.method.takeIf { it in methods } ?: "CUSTOM", methods + "CUSTOM", { if (it == "CUSTOM") "自定义" else it }) {
                val method = if (it == "CUSTOM") "X-METHOD" else it
                change(value.copy(method = method, body = if (method in setOf("GET", "HEAD")) value.body.copy(kind = HukoriHttpBodyKind.NONE) else value.body))
            } }
            HukoriReveal(value.method !in methods, scene = HukoriDisclosureScene.DependentField) {
                FormFields { EditorField("自定义方法", value.method) { change(value.copy(method = it)) } }
            }
        }
    }
    NodeCollectionLink(vm, nodeId, "$address/query", "查询参数 / 支持重复名称", value.query.size)
    NodeCollectionLink(vm, nodeId, "$address/headers", "请求头 / 支持重复名称", value.headers.size)
    if (!download) FormSection("请求体", summary = value.body.kind.takeIf { it != HukoriHttpBodyKind.NONE }?.label) {
        FormPreferences { NetworkChoice("正文类型", value.body.kind, HukoriHttpBodyKind.entries, { it.label }) { change(value.copy(body = value.body.copy(kind = it))) } }
        HukoriFormSwap(value.body.kind) { kind -> when (kind) {
            HukoriHttpBodyKind.TEXT, HukoriHttpBodyKind.JSON -> FormFields {
                EditorField("请求正文", value.body.text, multiline = true, reference = true, referenceKey = "$key.body") { change(value.copy(body = value.body.copy(text = it))) }
                HukoriReveal(kind == HukoriHttpBodyKind.TEXT, scene = HukoriDisclosureScene.DependentField) {
                    EditorField("Content-Type", value.body.contentType) { change(value.copy(body = value.body.copy(contentType = it))) }
                }
            }
            HukoriHttpBodyKind.FORM -> NodeCollectionLink(vm, nodeId, "$address/body/fields", "表单字段", value.body.fields.size)
            HukoriHttpBodyKind.MULTIPART -> NodeCollectionLink(vm, nodeId, "$address/body/parts", "表单字段与文件", value.body.parts.size)
            else -> Unit
        } }
    }
    val authSummary = buildList {
        if (value.auth.kind != HukoriHttpAuthKind.NONE) add(value.auth.kind.label)
        if (value.cookies.mode == HukoriCookieMode.NAMED) add("持久 Cookie")
        if (!download && value.cache != HukoriCacheMode.OFF) add(value.cache.label)
    }.joinToString(" / ").takeIf(String::isNotBlank)
    FormSection("认证与会话", summary = authSummary) {
        FormPreferences {
            NetworkChoice("认证", value.auth.kind, HukoriHttpAuthKind.entries, { it.label }) { change(value.copy(auth = value.auth.copy(kind = it))) }
            NetworkChoice("Cookie", value.cookies.mode, HukoriCookieMode.entries, { it.label }) { change(value.copy(cookies = value.cookies.copy(mode = it))) }
            if (!download) NetworkChoice("HTTP 缓存", value.cache, HukoriCacheMode.entries, { it.label }) { change(value.copy(cache = it)) }
        }
        HukoriFormSwap(value.auth.kind) { kind -> when (kind) {
            HukoriHttpAuthKind.BASIC -> FormFields {
                EditorField("用户名", value.auth.username, reference = true, referenceKey = "$key.username") { change(value.copy(auth = value.auth.copy(username = it))) }
                NetworkSecret("密码 / 可填写变量引用", value.auth.password) { change(value.copy(auth = value.auth.copy(password = it))) }
            }
            HukoriHttpAuthKind.BEARER -> NetworkSecret("Bearer Token / 可填写变量引用", value.auth.token) { change(value.copy(auth = value.auth.copy(token = it))) }
            else -> Unit
        } }
        HukoriReveal(value.cookies.mode == HukoriCookieMode.NAMED, scene = HukoriDisclosureScene.DependentField) {
            EditorField("持久 Cookie 会话名", value.cookies.session, reference = true, referenceKey = "$key.cookies") { change(value.copy(cookies = value.cookies.copy(session = it))) }
        }
        HintText("命名 Cookie 会话按实际后端隔离；只有有有效期的 Cookie 才跨进程保存。本动作会话结束即释放。认证与证书密码会随指令保存或导出，建议引用变量；运行记录隐藏网络输出。")
    }
    val proxyHasError = "proxyPort" in value.invalidInputs && value.network.proxy.mode == HukoriProxyMode.HTTP
    val netSummary = buildList {
        if (proxyHasError) add("输入有误")
        if (value.network.identity != HukoriNetworkIdentity.APPLICATION) add(value.network.identity.label)
        if (value.network.route != HukoriNetworkRoute.SYSTEM) add(value.network.route.label)
        if (value.network.proxy.mode != HukoriProxyMode.SYSTEM) add(value.network.proxy.mode.label)
    }.joinToString(" / ").takeIf(String::isNotBlank)
    FormSection("网络身份 / VPN / HTTP 代理", initial = proxyHasError, summary = netSummary, errorSummary = proxyHasError) {
        val network = value.network
        FormPreferences {
            NetworkChoice("网络执行身份", network.identity, HukoriNetworkIdentity.entries, { it.label }) { change(value.copy(network = network.copy(identity = it))) }
            NetworkChoice("网络路线", network.route, HukoriNetworkRoute.entries, { it.label }) { change(value.copy(network = network.copy(route = it))) }
            NetworkChoice("HTTP 代理", network.proxy.mode, HukoriProxyMode.entries, { it.label }) { change(value.copy(network = network.copy(proxy = network.proxy.copy(mode = it)))) }
        }
        HukoriReveal(network.proxy.mode == HukoriProxyMode.HTTP, scene = HukoriDisclosureScene.FormSection) { FormFields {
            EditorField("代理主机 / 不含协议", network.proxy.host, reference = true, referenceKey = "$key.proxyHost") { change(value.copy(network = network.copy(proxy = network.proxy.copy(host = it)))) }
            NetworkNumber("代理端口", network.proxy.port.toLong(), 1..65535, "proxyPort", value.invalidInputs) { n, errors -> change(value.copy(network = network.copy(proxy = network.proxy.copy(port = n.toInt())), invalidInputs = errors)) }
            EditorField("代理用户名 / 可选", network.proxy.username, reference = true, referenceKey = "$key.proxyUser") { change(value.copy(network = network.copy(proxy = network.proxy.copy(username = it)))) }
            NetworkSecret("代理密码 / 可选", network.proxy.password) { change(value.copy(network = network.copy(proxy = network.proxy.copy(password = it)))) }
        } }
        HintText("不使用 HTTP 代理不等于绕过 VPN。DNS 和连接始终使用同一所选网络，不改变其他应用的网络配置。VPN 排除规则、锁定模式或宿主权限阻止连接时明确失败，不悄悄改为直连或另一身份。SystemUI 不是 Root，也不保证能绕过 VPN。")
    }
    val tlsSummary = buildList {
        if (value.network.tls.caPem.isNotBlank()) add("自定义 CA")
        if (value.network.tls.clientPkcs12.isNotBlank()) add("客户端证书")
    }.joinToString(" / ").takeIf(String::isNotBlank)
    FormSection("TLS 与证书", summary = tlsSummary) {
        FormFields {
            EditorField("受信任 CA / PEM，留空使用系统信任", value.network.tls.caPem, multiline = true, reference = true, referenceKey = "$key.ca") { change(value.copy(network = value.network.copy(tls = value.network.tls.copy(caPem = it)))) }
            NetworkInputFile("客户端证书 / PKCS#12", value.network.tls.clientPkcs12, "$key.clientCert") { change(value.copy(network = value.network.copy(tls = value.network.tls.copy(clientPkcs12 = it)))) }
            NetworkSecret("客户端证书密码", value.network.tls.clientPassword) { change(value.copy(network = value.network.copy(tls = value.network.tls.copy(clientPassword = it)))) }
        }
        HintText("始终校验证书和主机名，不提供信任全部证书选项。自定义 CA 替代该请求的系统信任集合。应弦本体支持显式 HTTP 地址，但明文会暴露请求内容和认证信息，推荐 HTTPS；SystemUI 仍受其宿主安全策略约束。")
    }
    val budgetHasError = listOf("redirects", "retries", "connect", "read", "write", "overall", "maximumBody").any { it in value.invalidInputs }
    val budgetSummary = buildList {
        if (budgetHasError) add("输入有误")
        if (!value.redirects.follow) add("不跟随重定向")
        if (value.timeouts.connectMs != 10_000L || value.timeouts.readMs != 30_000L) add("自定义超时")
        if (!download && value.maximumBodyBytes != 1_048_576L) add("正文上限 ${(value.maximumBodyBytes / 1024)} KB")
    }.joinToString(" / ").takeIf(String::isNotBlank)
    FormSection("重定向 / 超时 / 预算", initial = budgetHasError, summary = budgetSummary, errorSummary = budgetHasError) {
        FormPreferences {
            FormSwitchPreference("跟随重定向", value.redirects.follow, { change(value.copy(redirects = value.redirects.copy(follow = it))) })
            FormSwitchPreference("允许 HTTPS 降级重定向", value.redirects.allowHttpsDowngrade, { change(value.copy(redirects = value.redirects.copy(allowHttpsDowngrade = it))) })
        }
        FormFields {
            NetworkNumber("最多重定向次数 / 0–20", value.redirects.maximum.toLong(), 0..20, "redirects", value.invalidInputs) { n, errors -> change(value.copy(redirects = value.redirects.copy(maximum = n.toInt()), invalidInputs = errors)) }
            NetworkNumber("安全 I/O 重试次数 / 0–3", value.safeRetries.toLong(), 0..3, "retries", value.invalidInputs) { n, errors -> change(value.copy(safeRetries = n.toInt(), invalidInputs = errors)) }
            NetworkDurationNumber("连接超时", value.timeouts.connectMs, 1L..300_000L, "connect", value.invalidInputs) { n, errors -> change(value.copy(timeouts = value.timeouts.copy(connectMs = n), invalidInputs = errors)) }
            NetworkDurationNumber("读取超时", value.timeouts.readMs, 1L..300_000L, "read", value.invalidInputs) { n, errors -> change(value.copy(timeouts = value.timeouts.copy(readMs = n), invalidInputs = errors)) }
            NetworkDurationNumber("写入超时", value.timeouts.writeMs, 1L..300_000L, "write", value.invalidInputs) { n, errors -> change(value.copy(timeouts = value.timeouts.copy(writeMs = n), invalidInputs = errors)) }
            if (!download) {
                NetworkDurationNumber("单请求总截止", value.timeouts.overallMs, 1L..3_600_000L, "overall", value.invalidInputs) { n, errors -> change(value.copy(timeouts = value.timeouts.copy(overallMs = n), invalidInputs = errors)) }
                NetworkSizeNumber("最大响应正文（最多 4 MB）", value.maximumBodyBytes, 1L..4_194_304L, "maximumBody", value.invalidInputs) { n, errors -> change(value.copy(maximumBodyBytes = n, invalidInputs = errors)) }
                EditorField("成功状态码 / 例如 200-299,304", value.successCodes) { change(value.copy(successCodes = it)) }
            }
        }
        FormSection("底层协议与重试说明", initial = false) {
            HintText("跨源重定向移除认证、手动 Cookie 和标记为敏感的头。POST / 上传不做网络故障重放；流式文件不重放。安全 GET 等可由 OkHttp 执行一次 503 即时重试或 HTTP/2 421 连接纠正，不计入 I/O 重试次数。响应超限明确失败，不静默截断。")
        }
    }
    if (!download) NodeCollectionLink(vm, nodeId, "$address/outputs", "响应输出变量", value.outputs.size)
}

@Composable private fun NetworkDestinationFields(key: String, value: HukoriDownloadDestination, change: (HukoriDownloadDestination) -> Unit) {
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val update by rememberUpdatedState(change)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    var selectedFor by remember(key) { mutableStateOf<Pair<HukoriNetworkIdentity,HukoriDownloadStorage>?>(null) }
    val latest by rememberUpdatedState(value)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val expected=selectedFor;selectedFor=null
        if (alive && active && uri != null && expected==(latest.identity to latest.storage) && latest.storage==HukoriDownloadStorage.SAF)
            update(latest.copy(directory = uri.toString()))
    }
    FormPreferences {
        NetworkChoice("保存执行身份", value.identity, HukoriNetworkIdentity.entries, { it.label }) { change(value.copy(identity = it)) }
        NetworkChoice("保存方式", value.storage, HukoriDownloadStorage.entries, { it.label }) { nextStorage ->
            val safeCollision = if (nextStorage == HukoriDownloadStorage.SAF && value.collision == HukoriDownloadCollision.OVERWRITE) {
                HukoriDownloadCollision.RENAME
            } else {
                value.collision
            }
            change(value.copy(storage = nextStorage, directory = "", collision = safeCollision))
        }
        CapabilityChoice("同名文件", value.collision.name, HukoriDownloadCollision.entries.map { it.name }, { HukoriDownloadCollision.valueOf(it).label },
            disabledReason = { if (value.storage == HukoriDownloadStorage.SAF && it == HukoriDownloadCollision.OVERWRITE.name) "文档提供器没有通用的安全原子覆盖契约" else null }) { change(value.copy(collision = HukoriDownloadCollision.valueOf(it))) }
    }
    FormFields {
        EditorField(if (value.storage == HukoriDownloadStorage.SAF) "已授权目录 URI" else "自定义目录 / 留空用此身份的应用目录", value.directory, reference = true, referenceKey = "$key.directory") { change(value.copy(directory = it)) }
        EditorField("文件名 / 留空自动从 URL 推导", value.fileName, reference = true, referenceKey = "$key.fileName") { change(value.copy(fileName = it)) }
    }
    HukoriReveal(value.storage == HukoriDownloadStorage.SAF, scene = HukoriDisclosureScene.FormSection) { FormBlocks {
        FormPreferences { ArrowPreference(title = "选择保存目录", onClick = { if (active && alive) { selectedFor=value.identity to value.storage;picker.launch(value.directory.takeIf { it.startsWith("content://") }?.let(Uri::parse)) } }) }
        HintText("系统选择器授予目录访问能力，不会自动把下载变成系统身份。持久授权只在父指令明确保存时取得；取消草稿不保留新的持久授权。SystemUI 保存需要显式转授，不能伪造权限。SAF 成功返回 URI，真实路径为空。")
    } }
    HintText("网络执行身份与保存身份独立，可组合选择。当前保存身份必须有该目录的实际写入权限；不会调用 DownloadManager 或 system_server 代为保存。覆盖只作用于明确配置的同名普通文件。不支持硬链接的文件系统以独占创建后复制发布，保存中可能看见目标文件；只有复制结束后才报告完成。SAF 命名与重命名的原子性由文档提供器决定。")
}

@Composable internal fun NetworkCollectionFields(vm: HukoriViewModel, node: ScriptNode, address: String, row: EditorCollections.Entry, change: (JsonObject) -> Unit) {
    when (row.type) {
        EditorCollections.Type.HTTP_REQUEST -> NetworkRequestFields(vm, node.id, "$address/${row.id}", Wire.json.decodeFromJsonElement(row.value)) { change(Wire.json.encodeToJsonElement(it).jsonObject) }
        EditorCollections.Type.HTTP_FIELD -> {
            val value = Wire.json.decodeFromJsonElement<HukoriHttpField>(row.value)
            fun set(next: HukoriHttpField) = change(Wire.json.encodeToJsonElement(next).jsonObject)
            FormFields {
                EditorField("字段名称", value.name, reference = true, referenceKey = "network.${row.id}.name") { set(value.copy(name = it)) }
                EditorField("字段值", value.value, reference = true, referenceKey = "network.${row.id}.value") { set(value.copy(value = it)) }
            }
            HukoriReveal(address.endsWith("headers"), scene = HukoriDisclosureScene.DependentField) {
                FormPreferences { FormSwitchPreference("敏感请求头 / 跨源重定向移除", value.sensitive, { set(value.copy(sensitive = it)) }) }
            }
        }
        EditorCollections.Type.HTTP_PART -> {
            val value = Wire.json.decodeFromJsonElement<HukoriHttpPart>(row.value)
            fun set(next: HukoriHttpPart) = change(Wire.json.encodeToJsonElement(next).jsonObject)
            EditorField("表单名称", value.name, reference = true, referenceKey = "network.${row.id}.name") { set(value.copy(name = it)) }
            FormPreferences { FormSwitchPreference("此部分上传文件", value.file, { set(value.copy(file = it)) }) }
            HukoriFormSwap(value.file) { file -> if (file) FormFields {
                NetworkInputFile("文件路径或 URI", value.value, "network.${row.id}.file") { set(value.copy(value = it)) }
                EditorField("上传文件名", value.fileName, reference = true, referenceKey = "network.${row.id}.filename") { set(value.copy(fileName = it)) }
                EditorField("Content-Type", value.contentType) { set(value.copy(contentType = it)) }
            } else EditorField("文本内容", value.value, multiline = true, reference = true, referenceKey = "network.${row.id}.value") { set(value.copy(value = it)) } }
        }
        EditorCollections.Type.HTTP_OUTPUT -> {
            val value = Wire.json.decodeFromJsonElement<HukoriHttpOutput>(row.value)
            fun set(next: HukoriHttpOutput) = change(Wire.json.encodeToJsonElement(next).jsonObject)
            EditorField("输出变量名", value.name) { set(value.copy(name = it)) }
            FormPreferences { NetworkChoice("响应字段", value.field, HukoriHttpOutputField.entries, { it.label }) { set(value.copy(field = it)) } }
            HukoriReveal(value.field == HukoriHttpOutputField.JSON_POINTER, scene = HukoriDisclosureScene.FormSection) { FormFields {
                EditorField("JSON Pointer / 例如 /data/items/0/id", value.pointer) { set(value.copy(pointer = it)) }
                HintText("空 Pointer 表示整个 JSON。斜线转义为 ~1，波浪号转义为 ~0；数组下标从 0 开始。保留数字、布尔、数组、对象和 null 原始类型。")
            } }
            HukoriReveal(value.field in setOf(HukoriHttpOutputField.JSON_POINTER, HukoriHttpOutputField.JSON), scene = HukoriDisclosureScene.DependentField) {
                FormPreferences { FormSwitchPreference("提取失败时标记此请求失败", value.required, { set(value.copy(required = it)) }) }
            }
        }
        EditorCollections.Type.DOWNLOAD_OUTPUT -> {
            val value = Wire.json.decodeFromJsonElement<HukoriDownloadOutput>(row.value)
            fun set(next: HukoriDownloadOutput) = change(Wire.json.encodeToJsonElement(next).jsonObject)
            EditorField("输出变量名", value.name) { set(value.copy(name = it)) }
            FormPreferences { NetworkChoice("任务字段", value.field, HukoriDownloadOutputField.entries, { it.label }) { set(value.copy(field = it)) } }
        }
        else -> Unit
    }
}

@Composable private fun NetworkInputFile(title: String, value: String, key: String, change: (String) -> Unit) {
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val update by rememberUpdatedState(change)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (alive && active && uri != null) update(uri.toString()) }
    FormFields { EditorField(title, value, reference = true, referenceKey = key, change = change) }
    FormPreferences { ArrowPreference(title = "选择文件", onClick = { if (alive && active) picker.launch(arrayOf("*/*")) }) }
}
@Composable private fun NetworkSecret(title: String, value: String, change: (String) -> Unit) {
    val editor = LocalReferenceEditor.current
    val clipboard = LocalClipboardManager.current
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val latestValue by rememberUpdatedState(value)
    val latestChange by rememberUpdatedState(change)
    var panel by remember { mutableStateOf("") }
    var retained by remember { mutableStateOf("tools") }
    if (panel.isNotEmpty()) retained = panel
    val shown = panel.ifEmpty { retained }
    fun insert(token: String) {
        if (active) latestChange(latestValue + token)
    }
    HukoriPasswordField(
        value = value,
        onValueChange = { if (active) latestChange(it) },
        modifier = Modifier.fillMaxWidth().formContent(FormContentKind.FIELD),
        label = title,
        trailingIcon = if (editor != null) {
            {
                IconButton(
                    onClick = { if (active) panel = "tools" },
                    backgroundColor = Color.Transparent,
                ) {
                    Icon(controlIcon("material:TextFields"), "输入工具 / 变量引用", Modifier.size(20.dp))
                }
            }
        } else {
            null
        },
    )
    if (editor != null) {
        FormDialog(
            show = active && panel.isNotEmpty(),
            onDismissRequest = { panel = "" },
        ) {
            ReferenceToolsContent(
                editor = editor,
                category = shown,
                active = active && panel.isNotEmpty(),
                select = { panel = it },
                dismiss = { panel = "" },
                canUndo = false,
                canRedo = false,
                undo = {},
                redo = {},
                paste = { clipboard.getText()?.text?.let(::insert) },
                insert = ::insert,
            )
        }
    }
}
@Composable private fun <T : Enum<T>> NetworkChoice(title: String, value: T, values: List<T>, label: (T) -> String, change: (T) -> Unit) {
    CapabilityChoice(title, value.name, values.map { it.name }, { name -> label(values.first { it.name == name }) }) { name -> change(values.first { it.name == name }) }
}
@Composable private fun NetworkNumber(title: String, value: Long, range: IntRange, key: String, invalid: Map<String, String>, change: (Long, Map<String, String>) -> Unit) {
    EditorField(
        label = title,
        value = invalid[key] ?: value.toString(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        imeAction = ImeAction.Next,
    ) { raw ->
        val next = raw.trim().toLongOrNull()?.takeIf { it >= range.first && it <= range.last }
        if (next == null) change(value, invalid + (key to raw)) else change(next, invalid - key)
    }
    HukoriReveal(key in invalid, scene = HukoriDisclosureScene.ValidationMessage) {
        HintText("请输入 ${range.first}–${range.last} 范围内的整数，无效输入尚未应用", true)
    }
}

@Composable private fun NetworkDurationNumber(title: String, valueMs: Long, rangeMs: LongRange, key: String, invalid: Map<String, String>, change: (Long, Map<String, String>) -> Unit) {
    var useSeconds by rememberSaveable(key) { mutableStateOf(valueMs == 0L || valueMs % 1000L == 0L) }
    val display = invalid[key] ?: if (useSeconds) (valueMs.toDouble() / 1000.0).toString().removeSuffix(".0") else valueMs.toString()
    var buffer by remember(key, useSeconds) { mutableStateOf(display) }
    LaunchedEffect(display) {
        val currentMs = if (useSeconds) buffer.trim().toDoubleOrNull()?.let { (it * 1000.0).toLong() } else buffer.trim().toLongOrNull()
        if (key !in invalid && currentMs != valueMs) buffer = display
    }
    FormPreferences {
        CapabilityChoice("$title / 单位", if (useSeconds) "SEC" else "MS", listOf("SEC", "MS"), { if (it == "SEC") "秒" else "毫秒" }) {
            useSeconds = it == "SEC"
            buffer = if (useSeconds) (valueMs.toDouble() / 1000.0).toString().removeSuffix(".0") else valueMs.toString()
            if (key in invalid) change(valueMs, invalid - key)
        }
    }
    EditorField(
        label = if (useSeconds) "$title（秒）" else "$title（毫秒）",
        value = buffer,
        keyboardOptions = KeyboardOptions(keyboardType = if (useSeconds) KeyboardType.Decimal else KeyboardType.Number),
        imeAction = ImeAction.Next,
    ) { raw ->
        buffer = raw
        val ms = if (useSeconds) {
            raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 1000.0).toLong() }
        } else {
            raw.trim().toLongOrNull()
        }
        val valid = ms != null && ms in rangeMs
        if (valid) change(ms!!, invalid - key) else change(valueMs, invalid + (key to raw))
    }
    HukoriReveal(key in invalid, scene = HukoriDisclosureScene.ValidationMessage) {
        val maxHint = if (useSeconds) "${rangeMs.first / 1000.0}–${rangeMs.last / 1000.0} 秒" else "${rangeMs.first}–${rangeMs.last} 毫秒"
        HintText("请输入 $maxHint 范围内的数值，无效输入尚未应用", true)
    }
}

@Composable private fun NetworkSizeNumber(title: String, valueBytes: Long, rangeBytes: LongRange, key: String, invalid: Map<String, String>, change: (Long, Map<String, String>) -> Unit) {
    var useMb by rememberSaveable(key) { mutableStateOf(valueBytes >= 1024L * 1024L && valueBytes % (1024L * 1024L) == 0L) }
    val display = invalid[key] ?: if (useMb) (valueBytes.toDouble() / 1_048_576.0).toString().removeSuffix(".0") else valueBytes.toString()
    var buffer by remember(key, useMb) { mutableStateOf(display) }
    LaunchedEffect(display) {
        val currentBytes = if (useMb) buffer.trim().toDoubleOrNull()?.let { (it * 1_048_576.0).toLong() } else buffer.trim().toLongOrNull()
        if (key !in invalid && currentBytes != valueBytes) buffer = display
    }
    FormPreferences {
        CapabilityChoice("$title / 单位", if (useMb) "MB" else "BYTES", listOf("MB", "BYTES"), { if (it == "MB") "MB" else "字节" }) {
            useMb = it == "MB"
            buffer = if (useMb) (valueBytes.toDouble() / 1_048_576.0).toString().removeSuffix(".0") else valueBytes.toString()
            if (key in invalid) change(valueBytes, invalid - key)
        }
    }
    EditorField(
        label = if (useMb) "$title（MB）" else "$title（字节）",
        value = buffer,
        keyboardOptions = KeyboardOptions(keyboardType = if (useMb) KeyboardType.Decimal else KeyboardType.Number),
        imeAction = ImeAction.Next,
    ) { raw ->
        buffer = raw
        val bytes = if (useMb) {
            raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let { (it * 1_048_576.0).toLong() }
        } else {
            raw.trim().toLongOrNull()
        }
        val valid = bytes != null && bytes in rangeBytes
        if (valid) change(bytes!!, invalid - key) else change(valueBytes, invalid + (key to raw))
    }
    HukoriReveal(key in invalid, scene = HukoriDisclosureScene.ValidationMessage) {
        val maxHint = if (useMb) "最多 4 MB" else "${rangeBytes.first}–${rangeBytes.last} 字节"
        HintText("请输入有效大小（$maxHint），无效输入尚未应用", true)
    }
}
