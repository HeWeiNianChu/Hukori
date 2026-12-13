package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import android.content.Intent
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriReveal
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.SliderPreference
import java.util.concurrent.atomic.AtomicBoolean

@Composable internal fun ScreenshotActionFields(vm: HukoriViewModel, node: ScriptNode, change: (ScriptNode) -> Unit) {
    val spec=runCatching { ScreenshotAction.parse(node) }.getOrDefault(ScreenshotSpec())
    val contentActive by rememberUpdatedState(LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    val active=remember(node.id) { AtomicBoolean(true) }
    fun acceptsInput()=active.get() && contentActive
    fun update(next: ScreenshotSpec) {
        if(acceptsInput())change(node.copy(configuration=ScreenshotAction.configuration(next.copy(version=2)),boundParameters=node.boundParameters-"screenshot"))
    }
    val current by rememberUpdatedState(spec)
    val applyCurrent by rememberUpdatedState<(ScreenshotSpec)->Unit>(::update)
    DisposableEffect(active) { onDispose { active.set(false) } }
    val context=LocalContext.current
    val runtime by vm.repo.runtime.collectAsState()
    val scope=rememberCoroutineScope()
    var state by remember { mutableStateOf<ScreenshotHostState?>(null) }
    var windows by remember { mutableStateOf<RuntimeWindowState?>(null) }
    var error by remember { mutableStateOf("") }
    var selecting by remember { mutableStateOf(false) }
    var resumeRevision by remember { mutableIntStateOf(0) }
    val caps=state?.capabilities ?: ScreenshotCapabilities()
    fun reason(feature:ScreenshotFeature)=if(state==null || caps.features.isEmpty())"截图后端尚未就绪，需加载新版模块" else caps.reason(feature,spec)
    val lifecycle=androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer=androidx.lifecycle.LifecycleEventObserver { _,event -> if(event==androidx.lifecycle.Lifecycle.Event.ON_RESUME)resumeRevision++ }
        lifecycle.addObserver(observer);onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(runtime,spec.uiHost,spec.displayId,resumeRevision) {
        state=withContext(Dispatchers.IO) {
            runCatching { runtime?.takeIf { it.protocolVersion>=RuntimeWindows.MIN_RUNTIME_VERSION }
                ?.getScreenshotHostState(spec.uiHost==ScreenshotUiHost.APPLICATION)?.let { Wire.json.decodeFromString<ScreenshotHostState>(it) } }.getOrNull()
        }
        windows=withContext(Dispatchers.IO) {
            val display=spec.displayId.toIntOrNull()
            if(display==null)RuntimeWindowState(error="显示屏 ID 在运行时解析，实际可用性届时检查。")
            else runCatching { runtime?.takeIf { it.protocolVersion>=RuntimeWindows.MIN_RUNTIME_VERSION }
                ?.getRuntimeWindowState(Wire.json.encodeToString(RuntimeWindowQuery(RuntimeWindowPurpose.SCREENSHOT_SELECTION,display,spec.uiHost==ScreenshotUiHost.APPLICATION)))
                ?.let { Wire.json.decodeFromString<RuntimeWindowState>(it) } }.getOrNull()
        }
    }
    FormBlocks {
        FormSection("截图范围",true,collapsible=false) { FormBlocks {
            FormPreferences {
                CapabilityChoice("模式",spec.mode.name,ScreenshotMode.entries.map { it.name },{ScreenshotMode.valueOf(it).label},
                    disabledReason={if(spec.captureMode==ScreenshotCaptureMode.REQUIRE_OPTIMIZED && it!=ScreenshotMode.FULL.name)"请先将捕获方式设为自动" else null}) { update(spec.copy(mode=ScreenshotMode.valueOf(it))) }
            }
            EditorField("显示屏 ID",spec.displayId,reference=true,referenceKey="screenshot.${node.id}.display") { update(spec.copy(displayId=it)) }
            HukoriReveal(spec.mode==ScreenshotMode.SELECT, scene = HukoriDisclosureScene.DependentField) {
                FormPreferences { FormSwitchPreference(title="框选后确认",summary="调整边角或移动选区后确认；关闭时松手截图",checked=spec.confirmSelection,onCheckedChange={update(spec.copy(confirmSelection=it))}) }
            }
            HukoriReveal(spec.mode==ScreenshotMode.RECTANGLE, scene = HukoriDisclosureScene.FormSection) { FormBlocks {
                val selectionActive by rememberUpdatedState(com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
                val selectionAlive=remember { AtomicBoolean(true) }
                var selectionJob by remember { mutableStateOf<Job?>(null) }
                LaunchedEffect(selectionActive) { if(!selectionActive)selectionJob?.cancel() }
                DisposableEffect(Unit) { onDispose { selectionAlive.set(false);selectionJob?.cancel() } }
                FormFields {
                    EditorField("左坐标",spec.left,reference=true,referenceKey="screenshot.${node.id}.left") { update(spec.copy(left=it)) }
                    EditorField("上坐标",spec.top,reference=true,referenceKey="screenshot.${node.id}.top") { update(spec.copy(top=it)) }
                    EditorField("右坐标",spec.right,reference=true,referenceKey="screenshot.${node.id}.right") { update(spec.copy(right=it)) }
                    EditorField("下坐标",spec.bottom,reference=true,referenceKey="screenshot.${node.id}.bottom") { update(spec.copy(bottom=it)) }
                }
                TextButton("选择区域",enabled=!selecting,onClick=select@{
                    if(!acceptsInput() || !selectionActive || !selectionAlive.get())return@select
                    selecting=true;error=""
                    selectionJob=scope.launch {
                        var requestId: String?=null
                        val target=runtime
                        try {
                            check(target!=null && withContext(Dispatchers.IO) { target.protocolVersion }>=RuntimeWindows.MIN_RUNTIME_VERSION) { "选择区域需要加载新版系统模块（协议 ${RuntimeWindows.MIN_RUNTIME_VERSION}）" }
                            require(spec.displayId.toIntOrNull()!=null) { "选择区域时请先填写具体显示屏 ID" }
                            val result=CompletableDeferred<Pair<String,ScreenshotReply>>()
                            val callback=object:IHukoriScreenshotResult.Stub() {
                                override fun retired(requestId:String) {}
                                override fun complete(id: String, payload: String) {
                                    DialogCaller.enforceUid(Process.SYSTEM_UID)
                                    runCatching {
                                        require(payload.toByteArray().size<=ScreenshotAction.MAX_PAYLOAD_BYTES) { "选区返回数据过大" }
                                        result.complete(id to Wire.json.decodeFromString<ScreenshotReply>(payload))
                                    }.onFailure { result.completeExceptionally(it) }
                                }
                            }
                            withContext(NonCancellable+Dispatchers.IO) { requestId=target.selectScreenshotArea(Wire.json.encodeToString(spec.copy(mode=ScreenshotMode.SELECT,confirmSelection=true)),callback) }
                            if(acceptsInput() && selectionActive && selectionAlive.get())screenshotEditorActivity(context)?.moveTaskToBack(true)
                            val (id,reply)=result.await();check(id==requestId)
                            if(reply.status=="selected" && reply.rectangle!=null && acceptsInput() && selectionActive && selectionAlive.get()) {
                                val rect=requireNotNull(reply.rectangle)
                                if(current.displayId==spec.displayId && current.mode==ScreenshotMode.RECTANGLE)
                                    applyCurrent(current.copy(left=rect.left.toString(),top=rect.top.toString(),right=rect.right.toString(),bottom=rect.bottom.toString()))
                            } else if(reply.status!="cancelled")error(reply.error.ifBlank { "未返回有效选区" })
                        } catch(t: CancellationException) { throw t }
                        catch(t: Throwable) { if(acceptsInput() && selectionActive && selectionAlive.get())error=t.message ?: "选择区域失败" }
                        finally {
                            requestId?.let { id -> withContext(NonCancellable+Dispatchers.IO) { runCatching { target?.cancelScreenshotSelection(id) } } }
                            if(acceptsInput()) {
                                selecting=false
                                val activity=screenshotEditorActivity(context)
                                if(requestId!=null && selectionActive && selectionAlive.get())runCatching { activity?.getSystemService(ActivityManager::class.java)?.appTasks
                                    ?.firstOrNull { task -> task.taskInfo?.let { info ->
                                        val id=if(Build.VERSION.SDK_INT>=29)info.taskId else info.persistentId
                                        id==activity.taskId
                                    }==true }?.moveToFront() }
                            }
                        }
                    }
                })
                HintText("坐标按目标屏幕当前方向的像素填写，右、下边界不包含在区域内。选择区域只更新当前草稿。")
            } }
        } }
        FormSection("框选窗口",true) { FormBlocks {
            FormPreferences {
                CapabilityChoice("UI 宿主",spec.uiHost.name,ScreenshotUiHost.entries.map { it.name },{ScreenshotUiHost.valueOf(it).label}) { update(spec.copy(uiHost=ScreenshotUiHost.valueOf(it))) }
                val choices=ScreenshotAction.windowTypes.keys.toList()
                CapabilityChoice("窗口类型",spec.windowType.toString(),choices.map(Int::toString),{ key ->
                    val type=key.toInt();val level=windows?.levels?.firstOrNull { it.type==type }
                    "${ScreenshotAction.windowTypes[type] ?: "窗口"}（$type${level?.layer?.takeIf { it>=0 }?.let { " / 层级 $it" }.orEmpty()}）"+if(level?.available==false)" / 不可用" else ""
                },disabledReason={key->windows?.levels?.firstOrNull { it.type==key.toInt() }?.takeIf { !it.available }?.reason}) { update(spec.copy(windowType=it.toInt())) }
            }
            val level=windows?.levels?.firstOrNull { it.type==spec.windowType }
            val hostHint=buildString {
                append(if(spec.uiHost==ScreenshotUiHost.SYSTEM_SERVER) "框选和截图反馈由 system_server 显示。窗口层级、锁屏和通知栏内的交互以当前系统策略为准。" else "普通宿主依赖应弦应用存活，需要悬浮窗权限；可用窗口类型为 2038。")
                if(level!=null)append("\n\n"+if(level.available)"当前策略层级：${level.layer.takeIf { it>=0 } ?: "应用悬浮窗"}" else "不可用：${level.reason}")
                windows?.error?.takeIf { it.isNotEmpty() }?.let { append("\n\n$it") }
                if(state==null || state?.connected!=true)append("\n\n截图窗口宿主尚未就绪，需要加载新版模块。")
                else if(state?.error?.isNotEmpty()==true)append("\n\n${state?.error}")
            }
            com.hewei.hukori.ui.design.HukoriFormSwap(hostHint){HintText(it)}
            HukoriReveal(spec.uiHost==ScreenshotUiHost.APPLICATION, scene = HukoriDisclosureScene.DependentField) {
                TextButton("悬浮窗权限",onClick={if(acceptsInput())context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:${context.packageName}")))})
            }
        } }
        FormSection("截图反馈",true) { FormBlocks {
            FormPreferences {
                FormSwitchPreference(title="全部静默",summary="关闭声音、震动、闪屏、预览和保存提示，保留各项设置",checked=spec.feedback.silent,onCheckedChange={update(spec.copy(feedback=spec.feedback.copy(silent=it)))})
            }
            HukoriReveal(!spec.feedback.silent, scene = HukoriDisclosureScene.FormSection) { FormPreferences {
                FormSwitchPreference(title="声音",checked=spec.feedback.sound,onCheckedChange={update(spec.copy(feedback=spec.feedback.copy(sound=it)))})
                FormSwitchPreference(title="震动",checked=spec.feedback.vibration,onCheckedChange={update(spec.copy(feedback=spec.feedback.copy(vibration=it)))})
                FormSwitchPreference(title="闪屏",checked=spec.feedback.flash,onCheckedChange={update(spec.copy(feedback=spec.feedback.copy(flash=it)))})
                FormSwitchPreference(title="预览",summary="到位后停留 3 秒，左右滑动可关闭，按住暂停计时",checked=spec.feedback.preview,onCheckedChange={update(spec.copy(feedback=spec.feedback.copy(preview=it)))})
                FormSwitchPreference(title="保存提示",checked=spec.feedback.saveNotice,onCheckedChange={update(spec.copy(feedback=spec.feedback.copy(saveNotice=it)))})
            } }
            HukoriReveal(!spec.feedback.silent && spec.feedback.preview, scene = HukoriDisclosureScene.FormSection) { FormPreferences {
                val previewActive by rememberUpdatedState(com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
                CapabilityChoice("预览位置",spec.feedback.corner.name,ScreenshotCorner.entries.map { it.name },{ScreenshotCorner.valueOf(it).label}) {
                    update(spec.copy(feedback=spec.feedback.copy(corner=ScreenshotCorner.valueOf(it))))
                }
                SliderPreference(title="水平边距",value=spec.feedback.marginX,valueText="${spec.feedback.marginX.toInt()} dp",valueRange=0f..128f,steps=127,
                    onValueChange={if(previewActive)update(spec.copy(feedback=spec.feedback.copy(marginX=it)))})
                SliderPreference(title="垂直边距",value=spec.feedback.marginY,valueText="${spec.feedback.marginY.toInt()} dp",valueRange=0f..128f,steps=127,
                    onValueChange={if(previewActive)update(spec.copy(feedback=spec.feedback.copy(marginY=it)))})
            } }
            HintText("交互框选仍会显示选区；全屏和预设区域可静默生成图片。")
        } }
        FormSection("内容保护",false) { FormBlocks {
            FormPreferences {
                CapabilityChoice("安全图层",spec.secureContent.name,ScreenshotProtection.entries.filter { it!=ScreenshotProtection.DEFAULT || spec.secureContent==it }.map { it.name },{ScreenshotProtection.valueOf(it).label},
                    disabledReason={caps.unsupportedSecurePolicies[ScreenshotProtection.valueOf(it)] ?: when(ScreenshotProtection.valueOf(it)) { ScreenshotProtection.CAPTURE->reason(ScreenshotFeature.SECURE_CAPTURE);ScreenshotProtection.THROW_EXCEPTION->reason(ScreenshotFeature.SECURE_THROW);else->null }}) { update(spec.copy(secureContent=ScreenshotProtection.valueOf(it))) }
                CapabilityChoice("硬件受保护内容",spec.protectedContent.name,ScreenshotProtection.entries.filter { it!=ScreenshotProtection.DEFAULT || spec.protectedContent==it }.map { it.name },{ScreenshotProtection.valueOf(it).label},
                    disabledReason={when(ScreenshotProtection.valueOf(it)) { ScreenshotProtection.THROW_EXCEPTION->reason(ScreenshotFeature.PROTECTED_THROW);else->null }}) { update(spec.copy(protectedContent=ScreenshotProtection.valueOf(it))) }
            }
            HintText("安全图层与硬件受保护内容是两项独立策略。硬件受保护内容常见于 DRM 视频。选择请求特权捕获时，支持则先尝试捕获；不支持时自动遮蔽，捕获或图像读回失败时遮蔽重试一次。取消、超时或提交结果未知时不会重试，也不会改写已保存的选项。")
        } }
        FormSection("图层与高级捕获",false) { FormBlocks {
            FormPreferences {
                CapabilityChoice("捕获方式",spec.captureMode.name,ScreenshotCaptureMode.entries.map { it.name },{ScreenshotCaptureMode.valueOf(it).label},
                    disabledReason={if(it==ScreenshotCaptureMode.REQUIRE_OPTIMIZED.name)reason(ScreenshotFeature.OPTIMIZED) else null}) { update(spec.copy(captureMode=ScreenshotCaptureMode.valueOf(it))) }
                val layerReason=reason(ScreenshotFeature.EXCLUDE_LAYERS)
                MultiChoice(ScreenshotLayer.entries.associate { it.name to it.label },spec.excludeLayers.map { it.name }.toSet(),"排除窗口图层",
                    enabled=layerReason==null || spec.excludeLayers.isNotEmpty(),disabledReason={layerReason},unavailable=layerReason) {
                    update(spec.copy(excludeLayers=it.map(ScreenshotLayer::valueOf).toSet()))
                }
                val maskReason=reason(ScreenshotFeature.EXCLUSION_MASK)
                MultiChoice(ScreenshotExclusion.entries.associate { it.name to it.label },spec.exclusionMask.map { it.name }.toSet(),"系统排除标记",
                    enabled=maskReason==null || spec.exclusionMask.isNotEmpty(),disabledReason={maskReason},unavailable=maskReason) {
                    update(spec.copy(exclusionMask=it.map(ScreenshotExclusion::valueOf).toSet()))
                }
                FormSwitchPreference(title="包含系统覆盖层",checked=spec.includeSystemOverlays,summary=reason(ScreenshotFeature.SYSTEM_OVERLAYS),
                    enabled=reason(ScreenshotFeature.SYSTEM_OVERLAYS)==null || spec.includeSystemOverlays,onCheckedChange={update(spec.copy(includeSystemOverlays=it))})
                CapabilityChoice("内容范围",spec.uidMode.name,ScreenshotUidMode.entries.map { it.name },{ScreenshotUidMode.valueOf(it).label},
                    disabledReason={if(it==ScreenshotUidMode.ALL.name)null else reason(ScreenshotFeature.UID_FILTER)}) { update(spec.copy(uidMode=ScreenshotUidMode.valueOf(it))) }
            }
            HukoriReveal(spec.uidMode!=ScreenshotUidMode.ALL, scene = HukoriDisclosureScene.DependentField) {
                com.hewei.hukori.ui.design.HukoriFormSwap(spec.uidMode,animateHeight=false) { mode->FormFields {
                    if(mode==ScreenshotUidMode.APPLICATION) {
                        val editKey=LocalNodeEditKey.current;val open=LocalOpenApplicationPicker.current
                        val pickerActive by rememberUpdatedState(com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
                        FormPreferences { top.yukonga.miuix.kmp.preference.ArrowPreference(title="选择应用",summary=spec.application.ifEmpty { "请选择" },
                            modifier=androidx.compose.ui.Modifier.formPreferenceInteraction(),
                            enabled=reason(ScreenshotFeature.UID_FILTER)==null && editKey.isNotEmpty(),onClick={if(acceptsInput() && pickerActive)open(editKey)}) }
                        EditorField("应用包名",spec.application,reference=true,referenceKey="screenshot.${node.id}.application") {update(spec.copy(application=it))}
                    } else EditorField("UID",spec.uid,reference=true,referenceKey="screenshot.${node.id}.uid") {update(spec.copy(uid=it))}
                } }
            }
            FormPreferences {
                FormSwitchPreference(title="灰度",checked=spec.grayscale,summary=reason(ScreenshotFeature.GRAYSCALE),
                    enabled=reason(ScreenshotFeature.GRAYSCALE)==null || spec.grayscale,onCheckedChange={update(spec.copy(grayscale=it))})
                FormSwitchPreference(title="保留显示色彩",checked=spec.preserveDisplayColors,summary=reason(ScreenshotFeature.PRESERVE_COLORS),
                    enabled=reason(ScreenshotFeature.PRESERVE_COLORS)==null || spec.preserveDisplayColors,onCheckedChange={update(spec.copy(preserveDisplayColors=it))})
                FormSwitchPreference(title="使用安装方向",checked=spec.installationOrientation,summary=reason(ScreenshotFeature.INSTALLATION_ORIENTATION),
                    enabled=reason(ScreenshotFeature.INSTALLATION_ORIENTATION)==null || spec.installationOrientation,onCheckedChange={update(spec.copy(installationOrientation=it))})
            }
            HintText("窗口图层排除会移除所选窗口及其子图层，不改变截图区域。系统排除标记对应 setExclusionMask，按系统给图层设置的标记过滤；与窗口类型排除可同时使用。要求优化捕获在无法满足时直接失败。")
        } }
        FormSection("缩放",false) { FormBlocks {
            FormPreferences {
                FormSwitchPreference(title="锁定比例",checked=spec.lockAspectRatio,enabled=reason(ScreenshotFeature.FRAME_SCALE)==null,
                    summary=reason(ScreenshotFeature.FRAME_SCALE),onCheckedChange={update(spec.copy(lockAspectRatio=it,scaleY=if(it)spec.scaleX else spec.scaleY))})
            }
            val scaleEnabled=reason(ScreenshotFeature.FRAME_SCALE)==null
            com.hewei.hukori.ui.design.HukoriFormSwap(scaleEnabled) { enabled ->
            if(enabled)FormFields {
                EditorField("横向缩放比例",spec.scaleX,reference=true,referenceKey="screenshot.${node.id}.scaleX") {
                    if(scaleEnabled)update(spec.copy(scaleX=it,scaleY=if(spec.lockAspectRatio)it else spec.scaleY))
                }
                EditorField("纵向缩放比例",spec.scaleY,reference=true,referenceKey="screenshot.${node.id}.scaleY") {
                    if(scaleEnabled)update(spec.copy(scaleY=it,scaleX=if(spec.lockAspectRatio)it else spec.scaleX))
                }
            } else FormFields {
                com.hewei.hukori.ui.design.HukoriTextField(spec.scaleX,{},label="横向缩放比例",enabled=false)
                com.hewei.hukori.ui.design.HukoriTextField(spec.scaleY,{},label="纵向缩放比例",enabled=false)
            }
            }
            HintText("1 为原始尺寸，支持 0.05–4。结果宽高表示缩放后的图片尺寸；rectangle 保留源屏幕区域。")
        } }
        FormSection("图片输出",true) { FormBlocks {
            FormPreferences {
                CapabilityChoice("保存方式",spec.storage.name,ScreenshotStorage.entries.map { it.name },{ScreenshotStorage.valueOf(it).label}) { update(spec.copy(storage=ScreenshotStorage.valueOf(it))) }
                CapabilityChoice("图片格式",spec.format.name,ScreenshotFormat.entries.map { it.name }) { update(spec.copy(format=ScreenshotFormat.valueOf(it))) }
            }
            HukoriReveal(spec.format==ScreenshotFormat.JPEG, scene = HukoriDisclosureScene.DependentField) {
                val qualityActive by rememberUpdatedState(com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
                FormPreferences { SliderPreference(title="JPEG 质量",value=spec.jpegQuality.toFloat(),valueText=spec.jpegQuality.toString(),valueRange=1f..100f,steps=98,onValueChange={if(qualityActive)update(spec.copy(jpegQuality=it.toInt()))}) }
            }
            HukoriReveal(spec.storage==ScreenshotStorage.GALLERY, scene = HukoriDisclosureScene.FormSection) { FormBlocks {
                val preset=spec.directoryPreset ?: ScreenshotDirectory.entries.firstOrNull { it.path==spec.directory } ?: ScreenshotDirectory.CUSTOM
                FormPreferences {
                    CapabilityChoice("存储位置",preset.name,ScreenshotDirectory.entries.map { it.name },{ScreenshotDirectory.valueOf(it).label}) {
                        val value=ScreenshotDirectory.valueOf(it)
                        update(spec.copy(directoryPreset=value,directory=if(value==ScreenshotDirectory.CUSTOM)spec.directory else value.path))
                    }
                    FormSwitchPreference(title="加入媒体索引",summary="让相册和其他应用发现图片",checked=spec.mediaIndex,onCheckedChange={update(spec.copy(mediaIndex=it))})
                }
                HukoriReveal(preset==ScreenshotDirectory.CUSTOM, scene = HukoriDisclosureScene.DependentField) {
                    EditorField("自定义目录",spec.directory,reference=true,referenceKey="screenshot.${node.id}.directory") { update(spec.copy(directory=it)) }
                }
            } }
            EditorField("文件名（空白为自动命名）",spec.fileName,reference=true,referenceKey="screenshot.${node.id}.filename") { update(spec.copy(fileName=it)) }
            com.hewei.hukori.ui.design.HukoriFormSwap(spec.storage){storage->
                HintText(if(storage==ScreenshotStorage.TEMPORARY) "临时图片供本次指令的后续节点使用，整次执行结束后释放。" else "支持相对公共目录或任意实际可写的绝对路径，包括存储卡；无法写入时会说明失败，不更换目录。文件名自动追加唯一后缀。媒体索引失败仍保留已保存图片；关闭索引只停止主动发布和扫描，不创建 .nomedia。")
            }
        } }
        HukoriReveal(error.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage){HintText(error,true)}
    }
}

private tailrec fun screenshotEditorActivity(context:Context):Activity?=when(context) {
    is Activity->context
    is ContextWrapper->screenshotEditorActivity(context.baseContext)
    else->null
}
