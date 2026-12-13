package com.hewei.hukori.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.ShareActions
import com.hewei.hukori.data.GestureImportResources
import com.hewei.hukori.data.loadGesturePreview
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.UUID

internal fun CapabilityKind.label() = when(this) { CapabilityKind.TRIGGER -> "触发器"; CapabilityKind.CONDITION -> "条件"; CapabilityKind.ACTION -> "动作" }
internal fun ParameterType.label() = when(this) { ParameterType.TEXT->"文本";ParameterType.INTEGER->"整数";ParameterType.DECIMAL->"小数";ParameterType.BOOLEAN->"开关";ParameterType.CHOICE->"单选";ParameterType.MULTI_CHOICE->"多选" }
internal fun TriggerSpec.title(): String = when(provider) {
    Providers.AUTHENTICATION -> "锁屏身份验证结果"; Providers.CREDENTIAL -> "锁屏凭据变更"
    ScreenContent.WATCH -> ScreenContent.title(provider)
    in TimeTriggers.ids -> TimeTriggers.title(provider)
    in ApplicationTriggers.ids -> ApplicationTriggers.title(provider)
    in StateTriggers.ids -> StateTriggers.title(provider)
    in DeviceTriggers.ids -> DeviceTriggers.title(provider)
    in TelephonyTriggers.ids -> TelephonyTriggers.title(provider)
    in ExternalTriggers.ids -> ExternalTriggers.title(provider)
    in FileMediaTriggers.ids -> FileMediaTriggers.names.getValue(provider)
    ScreenshotTriggers.ID -> "截图事件"
    in KeyTriggers.ids -> KeyTriggers.title(provider)
    VariableTriggers.ID -> "全局变量变更"
    NfcTriggers.ID -> "NFC 标签"
    TouchIdleTriggers.ID -> "无操作"
    in ScreenTriggers.ids -> ScreenTriggers.title(provider)
    Providers.BROADCAST -> "广播"; Providers.SETTING -> "系统设置项变更"; else -> "Method Hook"
}
internal fun TriggerSpec.summary(): String = (when(provider) {
    Providers.AUTHENTICATION -> authentication.methods.joinToString("、") { authLabels[it] ?: it } + " / " + authentication.results.joinToString("、") { resultLabels[it] ?: it } +
        (authentication.failureThreshold?.takeIf { "FAILURE" in authentication.results }?.let { " / 连续失败 $it 次" } ?: "")
    Providers.CREDENTIAL -> credential.changes.joinToString("、") { changeLabels[it] ?: it }
    ScreenContent.WATCH -> ScreenContent.summary(this)
    in TimeTriggers.ids -> TimeTriggers.summary(this)
    in ApplicationTriggers.ids -> ApplicationTriggers.summary(this)
    in StateTriggers.ids -> StateTriggers.summary(this)
    in DeviceTriggers.ids -> DeviceTriggers.summary(this)
    in TelephonyTriggers.ids -> TelephonyTriggers.summary(this)
    in ExternalTriggers.ids -> ExternalTriggers.summary(this)
    in FileMediaTriggers.ids -> FileMediaTriggers.summary(this)
    ScreenshotTriggers.ID -> ScreenshotTriggers.summary(this)
    in KeyTriggers.ids -> KeyTriggers.summary(this)
    VariableTriggers.ID -> VariableTriggers.name(this).ifEmpty { "任意全局变量" }
    NfcTriggers.ID -> (configuration["uid"] as? JsonPrimitive)?.content.orEmpty().ifEmpty { "任意 NFC 标签" }
    TouchIdleTriggers.ID -> TouchIdleTriggers.summary(this)
    in ScreenTriggers.ids -> ScreenTriggers.summary(this)
    Providers.BROADCAST -> (if (broadcast.mode == BroadcastMode.RECEIVER) "普通接收" else "高权限监听") + " / " +
        TriggerTextMatching.effective(this, "action").patterns.filter(String::isNotBlank).joinToString("、")
            .ifEmpty { if (broadcast.mode == BroadcastMode.RECEIVER) "待填写 Action" else "任意广播" }
    Providers.SETTING -> "${setting.namespace} / ${setting.key}"
    else -> "${hook?.className.orEmpty()}\n${hook?.methodName.orEmpty()}"
}) + textMatchers.entries.filter { (key, match) ->
    !(provider == Providers.BROADCAST && key == "action") && match.patterns.any(String::isNotBlank)
}.joinToString(separator="",prefix="") { (key,match) ->
    val label=TriggerTextMatching.fields(provider).find {it.key==key}?.label ?: key
    " / $label：${match.patterns.filter(String::isNotBlank).joinToString(" / ").take(96)}"
}

private val authLabels = mapOf("PASSWORD" to "密码（文字密码）", "PIN" to "PIN（数字密码）", "PATTERN" to "图案", "FINGERPRINT" to "指纹", "FACE" to "面部")
private val resultLabels = mapOf("SUCCESS" to "验证成功", "FAILURE" to "验证失败")
private val changeLabels = mapOf("SET" to "首次设置", "CHANGE" to "修改或切换类型", "REMOVE" to "移除")

@Composable internal fun CapabilityCatalogPage(vm: HukoriViewModel, route: Route.Capabilities, back: () -> Unit, open: (Route) -> Unit) {
    if (route.draftKey.isNotEmpty()) {
        key(route.kind, route.draftKey, route.insertion) { CapabilityPickerPage(vm, route, back, open) }
        return
    }
    var text by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf(route.kind) }
    var origin by rememberSaveable { mutableStateOf("ALL") }
    var category by rememberSaveable { mutableStateOf("") }
    var view by rememberSaveable { mutableStateOf("全部") }
    var filtersExpanded by rememberSaveable { mutableStateOf(false) }
    val filterMotion = com.hewei.hukori.ui.design.rememberHukoriDisclosureState(filtersExpanded, HukoriDisclosureScene.FormSection)
    var rows by remember { mutableStateOf(emptyList<CapabilityCard>()) }
    var next by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<ImportPreview?>(null) }
    var importAlive by remember { mutableStateOf(true) }
    var readingImport by remember { mutableStateOf(false) }
    val importActive by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    DisposableEffect(Unit) { onDispose { importAlive=false } }
    val resourceOwner=remember(preview) { GestureImportResources(preview) }
    DisposableEffect(resourceOwner) { onDispose { resourceOwner.close() } }
    var importing by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope();val context=LocalContext.current
    val generation by vm.repo.generation.collectAsState()
    val runtime by vm.state.collectAsState()
    val query=remember(kind,text,origin,category,view) { CapabilityQuery(kind,text,category,origin,view=="已归档",
        ids=when(view){"最近使用"->vm.repo.catalogPreference("recent");else->null}) }
    val latestQuery by rememberUpdatedState(query)
    val latestGeneration by rememberUpdatedState(generation)
    suspend fun load(cursor:String) {
        val requested=query;val requestedGeneration=generation
        loading=true
        try { val page=withContext(Dispatchers.IO){vm.repo.capabilityQuery(query.copy(cursor=cursor))};if(requested!=latestQuery || requestedGeneration!=latestGeneration)return;rows=if(cursor.isEmpty())page.items else (rows+page.items).distinctBy{it.id};next=page.next;error="" }
        catch(e:Exception){if(e is CancellationException)throw e;error=e.message.orEmpty()}
        finally{if(requested==latestQuery && requestedGeneration==latestGeneration)loading=false}
    }
    LaunchedEffect(query,generation){rows=emptyList();next="";delay(150);load("")}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null && importAlive && importActive && !readingImport && !importing) {
            readingImport=true
            scope.launch {
                try {
                    val loaded=loadGesturePreview{ShareActions.readPreview(context,uri)}
                    if(importAlive && importActive)preview=loaded else GesturePackage.discard(loaded)
                } catch(cancelled:CancellationException) { throw cancelled }
                catch(e:Exception) { if(importAlive && importActive)error=e.message.orEmpty() }
                finally { readingImport=false }
            }
        }
    }
    var browseRows by remember { mutableStateOf(emptyList<CapabilityCard>()) }
    var browseNext by remember { mutableStateOf("") }
    val browseQuery=remember(kind,origin,category,view) { CapabilityQuery(kind,"",category,origin,view=="已归档",
        ids=when(view){"最近使用"->vm.repo.catalogPreference("recent");else->null}) }
    val latestBrowseQuery by rememberUpdatedState(browseQuery)
    LaunchedEffect(browseQuery,generation) {
        val requested=browseQuery;val requestedGen=generation
        try {
            val page=withContext(Dispatchers.IO){vm.repo.capabilityQuery(requested)}
            if(requested==latestBrowseQuery && requestedGen==latestGeneration){browseRows=page.items;browseNext=page.next}
        } catch(cancelled:CancellationException){throw cancelled} catch(_:Exception){}
    }
    OverlaySearchList("组件库",text,{text=it},searchLabel="搜索名称、说明或关键词",back=back,actions={
        EditorIcon("Add","创建组件",click={open(Route.CapabilityEditor())})
        EditorIcon("FileOpen","导入文件",enabled=!readingImport && !importing,click={picker.launch(arrayOf("application/json","text/plain","application/octet-stream"))})
    }){ searching ->
        val activeRows = if (searching) rows else browseRows
        val activeNext = if (searching) next else browseNext
        if (!searching) {
            item { Column {
                DisclosureHeading("筛选", filterMotion, { filtersExpanded = !filtersExpanded },
                    summary = listOfNotNull(kind?.label(), when(origin){"BUILTIN"->"内置";"CUSTOM"->"自定义";else->null},
                        view.takeUnless{it=="全部"}, category.takeIf{it.isNotBlank()}).joinToString(" / ").ifBlank{"全部组件"})
                com.hewei.hukori.ui.design.HukoriReveal(filterMotion) { FormBlocks(Modifier.padding(top=4.dp)) {
                    FormPreferences {
                        if(route.kind==null)CapabilityChoice("类型",kind?.label() ?: "全部",listOf("全部")+CapabilityKind.entries.map{it.label()}){value->kind=CapabilityKind.entries.find{it.label()==value}}
                        CapabilityChoice("来源",when(origin){"BUILTIN"->"内置";"CUSTOM"->"自定义";else->"全部"},listOf("全部","内置","自定义")){origin=when(it){"内置"->"BUILTIN";"自定义"->"CUSTOM";else->"ALL"}}
                        CapabilityChoice("查看",view,listOf("全部","最近使用","已归档")){view=it}
                    }
                    EditorField("分类筛选（留空为全部）",category){category=it}
                } }
            } }
        }
        if(error.isNotBlank())item { HintText(error,true) }
        items(activeRows,key={it.id}) { card -> Card {
            ArrowPreference(title=card.name,summary="${card.category} / v${card.version}\n${card.description}",startAction={Icon(ruleIcon(card.icon),null,Modifier.padding(end=12.dp).size(26.dp),tint=ruleColor(card.color))},onClick={
                open(Route.CapabilityEditor(card.id,card.version))
            })
            SystemEventAvailability.warning(card, runtime)?.let { warning ->
                MetaText(warning.detail, error = warning is SystemEventAvailability.Warning.SourceFailure,
                    modifier = Modifier.padding(start=16.dp,end=16.dp,bottom=12.dp))
            }
        } }
        if(!loading&&activeNext.isNotEmpty())item{TextButton("加载更多",{scope.launch{
            if (searching) load(activeNext) else {
                val page=withContext(Dispatchers.IO){vm.repo.capabilityQuery(browseQuery.copy(cursor=activeNext))}
                browseRows=(browseRows+page.items).distinctBy{it.id};browseNext=page.next
            }
        }})}
        if(!loading&&activeRows.isEmpty()&&error.isEmpty())item{HintText("没有匹配的组件")}
        preview?.let { p -> item { FormBlocks {
            HintText("导入预览：${p.components.size} 个组件版本，${p.rules.size} 条规则")
            p.issues.forEach { HintText(it,true) }
            HukoriReveal(p.gestures.isNotEmpty(),scene=HukoriDisclosureScene.DependentField) { HintText("携带 ${p.gestures.size} 个手势；冲突内容保留为新 ID，静态引用同步重映射。") }
            HukoriReveal(p.dynamicGestures.isNotEmpty(),scene=HukoriDisclosureScene.ValidationMessage) { HintText("动态手势依赖需核对，表达式不会改写：\n"+p.dynamicGestures.joinToString("\n"),true) }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                TextButton("取消",{preview=null},Modifier.weight(1f),enabled=!importing)
                TextButton("确认导入",{
                    if(importAlive && importActive && preview===p && !importing) {
                        val lease=resourceOwner.acquire();importing=true
                        scope.launch { try {
                            withContext(Dispatchers.IO) { val incoming=CommandTransfer.materialize(p);vm.repo.importRules(incoming.rules,incoming.collections,incoming.components,incoming.contextMenus,images=incoming.images,gestures=incoming.gestures) }
                            if(importAlive && preview===p)preview=null
                        } catch(cancelled:CancellationException) { throw cancelled }
                        catch(e:Exception) { if(importAlive && preview===p)error=e.message.orEmpty() }
                        finally { lease.close();importing=false }
                        }.invokeOnCompletion { lease.close() }
                    }
                },Modifier.weight(1f),enabled=p.canImport && !importing)
            }
        } } }
    }
}

@Composable internal fun CapabilityChoice(label:String,selected:String,values:List<String>,valueLabel:(String)->String,change:(String)->Unit) =
    CapabilityChoice(label,selected,values,valueLabel,enabled=true,change=change)

@Composable internal fun CapabilityChoice(label:String,selected:String,values:List<String>,valueLabel:(String)->String={it},
    enabled:Boolean=true,summary:String?=null,disabledReason:(String)->String?={null},change:(String)->Unit) {
    val active by rememberUpdatedState(enabled && LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val update by rememberUpdatedState(change)
    val currentReason by rememberUpdatedState(disabledReason)
    val entries=DropdownEntry(values.map { value->DropdownItem(valueLabel(value),selected=value==selected,
        enabled=disabledReason(value)==null,summary=disabledReason(value),onClick={if(alive && active && currentReason(value)==null)update(value)}) })
    PreferenceSurface {
        HukoriDropdownPreference(title=label,entry=entries,enabled=enabled,summary=summary ?: disabledReason(selected),window=LocalFormWindow.current)
    }
}
@Composable internal fun MultiChoice(labels:Map<String,String>,selected:Set<String>,title:String="事件类型",enabled:Boolean=true,
    disabledReason:(String)->String?={null},unavailable:String?=null,change:(Set<String>)->Unit) {
    val active by rememberUpdatedState(enabled && LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val current by rememberUpdatedState(selected)
    val update by rememberUpdatedState(change)
    val currentReason by rememberUpdatedState(disabledReason)
    // Keep the popup anchor one line high while ticking weekdays; preserve map order.
    val summary=if(title=="星期")when {
        selected.containsAll(labels.keys)->"每天"
        selected.isEmpty()->"请选择"
        else->"周"+labels.keys.filter{it in selected}.joinToString("、"){labels.getValue(it).removePrefix("星期").removePrefix("周")}
    } else labels.filterKeys{it in selected}.values.joinToString("、").ifEmpty{"请选择"}
    val presetEntries = if (title == "星期" && labels.size == 7) {
        val allDays = labels.keys
        val workdays = labels.filterValues { label ->
            listOf("一", "二", "三", "四", "五").any { it in label }
        }.keys
        val weekend = labels.filterValues { label ->
            listOf("六", "日", "天").any { it in label }
        }.keys
        listOf(
            DropdownEntry(
                listOf(
                    DropdownItem("每天", selected = selected == allDays, onClick = { if (alive && active) update(allDays) }),
                    DropdownItem("工作日", selected = workdays.isNotEmpty() && selected == workdays, onClick = { if (alive && active) update(workdays) }),
                    DropdownItem("周末", selected = weekend.isNotEmpty() && selected == weekend, onClick = { if (alive && active) update(weekend) }),
                ),
            ),
        )
    } else {
        emptyList()
    }
    val entries = presetEntries + listOf(
        DropdownEntry(
            labels.map { (key, label) ->
                DropdownItem(
                    label,
                    selected = key in selected,
                    enabled = key in selected || disabledReason(key) == null,
                    summary = disabledReason(key),
                    onClick = { if (alive && active && (key in current || currentReason(key) == null)) update(if (key in current) current - key else current + key) },
                )
            },
        ),
    )
    PreferenceSurface {
        HukoriDropdownPreference(
            title = title,
            showValue = false,
            summary = unavailable ?: summary,
            entries = entries,
            collapseOnSelection = false,
            enabled = enabled,
            window = LocalFormWindow.current,
            dismissLabel = "完成",
        )
    }
}
@Composable internal fun TriggerFields(spec:TriggerSpec,includeMatches:Boolean=true,vm:HukoriViewModel?=null,edit:com.hewei.hukori.data.NodeEditSession?=null,description:String?=null,change:(TriggerSpec)->Unit) {
    when(spec.provider) {
        VariableTriggers.ID -> {
            EditorField("变量名称（留空为任意变量）",VariableTriggers.name(spec)){change(spec.copy(configuration=spec.configuration+("name" to JsonPrimitive(it))))}
            HintText("新增、值或类型改变、删除时触发；同值写入和启动加载不触发。动作再次改变变量仍会触发，可停止执行或禁用指令来结束反馈链。", continuation = description)
        }
        NfcTriggers.ID -> NfcTriggerFields(spec,edit,description,change)
        in ExternalTriggers.ids -> ExternalTriggerFields(spec,change)
        ScreenContent.WATCH -> ScreenContentFields(spec.provider,spec.configuration,description=description) { change(spec.copy(configuration=it)) }
        in TimeTriggers.ids -> TimeTriggerFields(spec, change)
        in ApplicationTriggers.ids -> ApplicationTriggerFields(spec, change)
        in StateTriggers.ids -> StateTriggerFields(spec, change)
        in DeviceTriggers.ids -> DeviceTriggerFields(spec, change)
        in TelephonyTriggers.ids -> TelephonyTriggerFields(spec, change)
        in FileMediaTriggers.ids -> FileMediaTriggerFields(spec, change)
        ScreenshotTriggers.ID -> ScreenshotTriggerFields(spec, change)
        TouchIdleTriggers.ID -> TouchIdleTriggerFields(requireNotNull(vm),spec,change)
        in ScreenTriggers.ids -> ScreenTriggerFields(spec, change)
        Providers.AUTHENTICATION -> {
            val current by rememberUpdatedState(spec)
            fun update(value: AuthenticationSpec) = change(current.copy(authentication = value))
            FormPreferences {
                MultiChoice(authLabels, spec.authentication.methods, "验证方式") { update(current.authentication.copy(methods = it)) }
                MultiChoice(resultLabels, spec.authentication.results, "验证结果") {
                    update(current.authentication.copy(results = it,
                        failureThreshold = current.authentication.failureThreshold.takeIf { _ -> "FAILURE" in it }))
                }
            }
            HukoriReveal("FAILURE" in spec.authentication.results, scene = HukoriDisclosureScene.DependentField) {
                FormFields {
                    FormPreferences {
                        CapabilityChoice("失败触发方式", if (spec.authentication.failureThreshold == null) "EVERY" else "COUNT",
                            listOf("EVERY", "COUNT"), valueLabel = { if (it == "EVERY") "每次失败" else "连续失败达到次数" }) {
                            update(current.authentication.copy(failureThreshold = if (it == "EVERY") null else current.authentication.failureThreshold ?: 3))
                        }
                    }
                    HukoriReveal(spec.authentication.failureThreshold != null, scene = HukoriDisclosureScene.DependentField) {
                        val threshold = spec.authentication.failureThreshold
                        var input by remember { mutableStateOf(threshold?.takeIf { it > 0 }?.toString().orEmpty()) }
                        LaunchedEffect(threshold) {
                            if (threshold != null && threshold > 0 && input.toIntOrNull() != threshold) input = threshold.toString()
                        }
                        EditorField("连续失败次数（1–1000）", input) { value ->
                            input = value
                            update(current.authentication.copy(failureThreshold = value.toIntOrNull()?.takeIf { it > 0 } ?: 0))
                        }
                    }
                }
            }
            HintText("连续失败按验证方式分别计数，达到指定次数只触发一次。任意成功验证或解锁后清零；息屏亮屏保留。停用、修改计数配置或重启后重新计数。")
        }
        Providers.CREDENTIAL -> FormPreferences { MultiChoice(changeLabels,spec.credential.changes,"变更类型"){change(spec.copy(credential=CredentialChangeSpec(it)))} }
        Providers.BROADCAST -> {
            val current by rememberUpdatedState(spec)
            FormPreferences {
                CapabilityChoice("接收模式", spec.broadcast.mode.name, BroadcastMode.entries.map { it.name }, valueLabel = {
                    if (it == BroadcastMode.RECEIVER.name) "普通接收" else "高权限监听"
                }) { mode -> change(current.copy(broadcast = current.broadcast.copy(mode = BroadcastMode.valueOf(mode)))) }
            }
            HukoriReveal(spec.broadcast.mode == BroadcastMode.RECEIVER, scene = HukoriDisclosureScene.DependentField) {
                FormFields {
                    EditorField("URI scheme（每行一条，可留空）", spec.broadcast.schemes.joinToString("\n"), multiline = true) {
                        if (current.broadcast.mode == BroadcastMode.RECEIVER) change(current.copy(broadcast = current.broadcast.copy(
                            schemes = it.lines().map(String::trim).filter(String::isNotBlank).toSet())))
                    }
                    EditorField("Category（每行一条，可留空）", spec.broadcast.categories.joinToString("\n"), multiline = true) {
                        if (current.broadcast.mode == BroadcastMode.RECEIVER) change(current.copy(broadcast = current.broadcast.copy(
                            categories = it.lines().map(String::trim).filter(String::isNotBlank).toSet())))
                    }
                }
            }
            EditorField("Extras 条件（每行 key=value）",spec.broadcast.extras.entries.joinToString("\n"){"${it.key}=${it.value}"},multiline=true){change(spec.copy(broadcast=spec.broadcast.copy(extras=it.lines().filter{line->'=' in line}.associate{line->line.substringBefore('=') to line.substringAfter('=')})))}
            HukoriFormSwap(spec.broadcast.mode) { mode ->
                HintText(if (mode == BroadcastMode.RECEIVER)
                    "系统筛选 Action 后，接收器收到广播时触发。忽略注册时的历史粘性广播；发给其他组件的显式广播不会送达。\n\nURI scheme 留空只接收不带数据的广播；暂不支持 MIME 筛选。Category 需包含广播携带的全部类别。平台未提供发送方身份时，不匹配发送方条件。"
                else "系统接受发送时触发；不表示接收方已处理。取消和发送拒绝不会触发。支持动态 Action、正则及指定目标的广播；设备管理员广播不保证每次解锁失败都发送，也不能用广播次数推算失败次数。")
            }
        }
        Providers.SETTING -> {
            CapabilityChoice("命名空间",spec.setting.namespace,listOf("System","Secure","Global")){change(spec.copy(setting=spec.setting.copy(namespace=it)))}
            EditorField("键名",spec.setting.key){change(spec.copy(setting=spec.setting.copy(key=it)))}
            FormPreferences { for(old in listOf(true,false)) {
                val absent = if(old) spec.setting.matchOld && spec.setting.oldValue == null else spec.setting.matchNew && spec.setting.newValue == null
                FormSwitchPreference(title=if(old)"旧值不存在" else "新值不存在",checked=absent,onCheckedChange={ value ->
                    change(spec.copy(setting=if(old)spec.setting.copy(matchOld=value,oldValue=null) else spec.setting.copy(matchNew=value,newValue=null),
                        textMatchers=if(value)spec.textMatchers-(if(old)"oldValue" else "newValue") else spec.textMatchers))
                })
            }
            }
            HintText("相同值重复写入不触发；首次启用时仅建立监听。")
        }
        Providers.HOOK -> {
            val h=spec.hook ?: HookSpec()
            fun update(value:HookSpec)=change(spec.copy(hook=value))
            FormFields {
            EditorField("包名",h.packageName){update(h.copy(packageName=it))};EditorField("进程名",h.processName){update(h.copy(processName=it))}
            EditorField("类名",h.className){update(h.copy(className=it))};EditorField("方法名",h.methodName){update(h.copy(methodName=it))}
            EditorField("参数类型（逗号分隔）",h.parameterTypes.joinToString(",")){update(h.copy(parameterTypes=it.split(',').map(String::trim).filter(String::isNotBlank)))}
            EditorField("返回类型",h.returnType){update(h.copy(returnType=it))}
            }
            FormPreferences { CapabilityChoice("阶段",if(h.phase==Phase.BEFORE)"调用前" else "调用后",listOf("调用前","调用后")){update(h.copy(phase=if(it=="调用前")Phase.BEFORE else Phase.AFTER))} }
            HintText("封装参数可在文本字段使用完整占位符 {{参数名}}。")
        }
    }
    if(includeMatches) TriggerMatchFields(spec, change)
}

@Composable internal fun ParameterInputs(fields:List<ParameterField>,values:Map<String,JsonElement>,choiceLabel:(String,String)->String={_,v->v},change:(Map<String,JsonElement>)->Unit) {
    fun preference(f:ParameterField)=f.type in setOf(ParameterType.BOOLEAN,ParameterType.CHOICE,ParameterType.MULTI_CHOICE)
    @Composable fun input(f:ParameterField) {
        key(f.key) {
            val value=values[f.key] ?: f.defaultValue
            val label=f.label+if(f.required)" *" else ""
            fun set(v:JsonElement)=change(values+(f.key to v))
            when(f.type) {
                ParameterType.BOOLEAN -> FormSwitchPreference(title=label,checked=(value as? JsonPrimitive)?.booleanOrNull==true,onCheckedChange={set(JsonPrimitive(it))})
                ParameterType.CHOICE -> CapabilityChoice(label,(value as? JsonPrimitive)?.contentOrNull.orEmpty(),f.choices,valueLabel={choiceLabel(f.key,it)}){set(JsonPrimitive(it))}
                ParameterType.MULTI_CHOICE -> MultiChoice(f.choices.associateWith{it},(value as? JsonArray)?.mapNotNull{(it as? JsonPrimitive)?.contentOrNull}?.toSet().orEmpty(),title=label){set(JsonArray(it.map(::JsonPrimitive)))}
                else -> EditorField(label,(value as? JsonPrimitive)?.contentOrNull.orEmpty(),multiline=f.multiline,reference=f.type==ParameterType.TEXT && f.key !in setOf("name","outputKey","key"),referenceKey=f.key){text->set(when(f.type){ParameterType.INTEGER->text.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(text);ParameterType.DECIMAL->text.toDoubleOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(text);else->JsonPrimitive(text)})}
            }
        }
    }
    val groups=fields.fold(mutableListOf<MutableList<ParameterField>>()) { groups,field ->
        if(groups.isEmpty() || preference(field) != preference(groups.last().last()))groups.add(mutableListOf())
        groups.last().add(field); groups
    }
    FormBlocks { groups.forEach { group -> key(group.first().key) {
        if(preference(group.first())) FormPreferences { group.forEach { input(it) } }
        else FormFields { group.forEach { input(it) } }
    } } }
}

@Composable internal fun CapabilityEditorPage(vm:HukoriViewModel,route:Route.CapabilityEditor,back:()->Unit,open:(Route)->Unit) {
    val id=rememberSaveable{route.id.ifBlank{UUID.randomUUID().toString()}}
    val key="capability:$id"
    var definition by remember { mutableStateOf<CapabilityDefinition?>(null) };var error by remember{mutableStateOf("")}
    var usage by remember{mutableStateOf(emptyList<CapabilityUsage>())};var selected by remember{mutableStateOf(emptySet<String>())}
    var versionInput by rememberSaveable{mutableStateOf(route.version.toString())}
    var latest by remember{mutableStateOf<CapabilityDefinition?>(null)};var loading by remember{mutableStateOf(true)}
    val scope=rememberCoroutineScope();val context=LocalContext.current
    LaunchedEffect(route){try{
        val saved=withContext(Dispatchers.IO){vm.repo.loadDraft(key)}
        val loaded=if(route.version>0)withContext(Dispatchers.IO){vm.repo.capability(CapabilityRef(id,route.version))}
            else saved?.let{Wire.json.decodeFromString<CapabilityDefinition>(it)} ?: CapabilityDefinition(id=id).also {
                vm.repo.writeDraft(key,Wire.json.encodeToString(it))
            }
        definition=loaded
        if(route.version>0&&!id.startsWith("builtin."))withContext(Dispatchers.IO){
            usage=vm.repo.capabilityUsage(CapabilityRef(id,route.version))
            val card=vm.repo.capabilityQuery(CapabilityQuery(ids=setOf(id))).items.firstOrNull()
            latest=card?.let{vm.repo.capability(CapabilityRef(it.id,it.version))}
        }
    }catch(e:Exception){error=e.message.orEmpty()}finally{loading=false}}
    val entryActive = LocalEntryActive.current
    LaunchedEffect(entryActive, key, route.version) {
        if (entryActive && route.version == 0) {
            vm.repo.readDraft(key)?.let { raw ->
                runCatching { Wire.json.decodeFromString<CapabilityDefinition>(raw) }.getOrNull()?.let { definition = it }
            }
        }
    }
    val lifecycle=androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycle,key){
        val observer=androidx.lifecycle.LifecycleEventObserver{_,event->if(event==androidx.lifecycle.Lifecycle.Event.ON_RESUME&&route.version==0)vm.repo.readDraft(key)?.let{definition=Wire.json.decodeFromString(it)}}
        lifecycle.lifecycle.addObserver(observer);onDispose{lifecycle.lifecycle.removeObserver(observer)}
    }
    val d=definition
    fun change(next:CapabilityDefinition){definition=next;vm.repo.writeDraft(key,Wire.json.encodeToString(next))}
    val editable=route.version==0
    var organizeParameters by rememberSaveable(id) { mutableStateOf(false) }
    var parameterGeneration by rememberSaveable(id) { mutableIntStateOf(0) }
    val formState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    com.hewei.hukori.ui.design.HukoriDirectorySwap(if(organizeParameters && d!=null)parameterGeneration else null,backwards=!organizeParameters) { managing ->
    if(managing!=null && d!=null) {
        formState.SaveableStateProvider("component-parameters-$managing") {
            ParameterManagementPage(vm,d,{
                formState.removeState("component-parameters-$managing")
                if(managing==parameterGeneration)organizeParameters=false
            }) { baseline,next ->
                change(next.applyTo(requireNotNull(definition),baseline))
            }
        }
    } else formState.SaveableStateProvider("component-form") {
    var publishing by remember { mutableStateOf(false) }
    fun publish(current: CapabilityDefinition) {
        if (publishing) return
        publishing = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    vm.repo.publishCapability(current)
                    vm.repo.clearDraft(key)
                }
                back()
            } catch (e: Exception) {
                error = e.message.orEmpty()
            } finally {
                publishing = false
            }
        }
    }
    PageList(
        title = if(editable)"编辑组件" else d?.name ?: "组件",
        back = back,
        actions = {
            if (editable && d != null) {
                TopBarIconButton(
                    icon = AppSymbols.Ok,
                    contentDescription = "发布 v${d.version}",
                    enabled = !publishing && d.name.isNotBlank(),
                    onClick = { publish(d) },
                )
            }
        },
    ){
        if(error.isNotBlank())item{HintText(error,true)}
        if(d!=null){
            if(editable){
                item{FormBlocks{
                    FormFields {
                    EditorField("名称",d.name){change(d.copy(name=it))};EditorField("说明",d.description,multiline=true){change(d.copy(description=it))}
                    EditorField("分类",d.category){change(d.copy(category=it))};EditorField("关键词（逗号分隔）",d.keywords.joinToString(",")){change(d.copy(keywords=it.split(',').map(String::trim).filter(String::isNotBlank)))}
                    }
                    FormPreferences {
                    CapabilityChoice("组件类型",d.kind.label(),CapabilityKind.entries.map{it.label()}){label->val kind=CapabilityKind.entries.first{it.label()==label};change(d.copy(kind=kind,trigger=if(kind==CapabilityKind.TRIGGER)d.trigger ?: TriggerSpec(hook=HookSpec()) else null,script=if(kind==CapabilityKind.TRIGGER)null else d.script ?: ScriptNode()))}
                    ArrowPreference(title="图标",summary=d.icon,startAction={Icon(ruleIcon(d.icon),null,Modifier.size(24.dp),tint=ruleColor(d.color))},onClick={
                        vm.repo.writeDraft(key,Wire.json.encodeToString(d))
                        open(Route.ComponentIconPicker(key))
                    })
                    }
                    EditorField("图标颜色",d.color){change(d.copy(color=it))}
                }}
                if(d.kind==CapabilityKind.TRIGGER)item{FormBlocks{
                    FormPreferences { CapabilityChoice("基础触发器",d.trigger?.title().orEmpty(),BuiltinCapabilities.definitions.filter{it.kind==CapabilityKind.TRIGGER}.map{it.name}){name->change(d.copy(trigger=BuiltinCapabilities.definitions.first{it.kind==CapabilityKind.TRIGGER&&it.name==name}.trigger))} }
                    d.trigger?.let{TriggerFields(it,vm=vm){spec->change(d.copy(trigger=spec))}}
                    HintText("在文本配置中填写 {{参数名}}，运行时按实例参数绑定；JS/MVEL 使用 hukori.params，Shell 使用 HUKORI_PARAMS_JSON。")
                }} else item{FormBlocks{
                    FormPreferences { CapabilityChoice("语言",d.script!!.language.displayName(),Language.entries.map{it.displayName()}){name->change(d.copy(script=d.script!!.copy(language=Language.entries.first{it.displayName()==name})))} }
                    EditorField("脚本",d.script!!.source,multiline=true){change(d.copy(script=d.script!!.copy(source=it)))}
                    HintText("参数：hukori.params；事件：hukori.event。Shell 使用 HUKORI_PARAMS_JSON 和 HUKORI_EVENT_JSON。")
                }}
                item { CollectionLink("参数表单",d.parameters.size,d.editor.collections["parameters"].orEmpty(),tag="component_parameter_link"){parameterGeneration++;organizeParameters=true} }
                fieldItem { EditorField("输出说明",d.outputs,multiline=true){change(d.copy(outputs=it))}}
                item {
                    Button(
                        onClick = { publish(d) },
                        enabled = !publishing && d.name.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColorsPrimary(),
                    ) {
                        Text(if (publishing) "正在发布…" else "发布 v${d.version}")
                    }
                }
            }else{
                item{Card{BasicComponent(title=d.name,summary="v${d.version} / ${d.kind.label()} / ${d.category}\n${d.description}",startAction={Icon(ruleIcon(d.icon),null,Modifier.padding(end=12.dp).size(28.dp),tint=ruleColor(d.color))})}}
                (d.trigger?.summary() ?: d.script?.source.orEmpty()).takeIf(String::isNotBlank)?.let { description -> item{HintText(description)} }
                d.outputs.takeIf(String::isNotBlank)?.let { outputs -> item{HintText(outputs)} }
                if(!d.builtin){
                    item{FormBlocks{EditorField("查看历史版本",versionInput){versionInput=it};TextButton("打开此版本",{versionInput.toIntOrNull()?.takeIf{it>0}?.let{open(Route.CapabilityEditor(d.id,it))}})}}
                    item{FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                        EditorIcon("Edit","编辑为新版本",click={scope.launch{try{val next=withContext(Dispatchers.IO){vm.repo.capabilityQuery(CapabilityQuery(ids=setOf(d.id))).items.firstOrNull()?.version ?: d.version};vm.repo.writeDraft(key,Wire.json.encodeToString(d.copy(version=maxOf(d.version,next)+1,createdAt=System.currentTimeMillis())));open(Route.CapabilityEditor(d.id,0))}catch(e:Exception){error=e.message.orEmpty()}}})
                        EditorIcon("Share","分享组件",click={vm.work{ShareActions.share(context,emptyList(),components=listOf(d))}})
                        EditorIcon("Archive","归档组件",click={vm.work{vm.repo.archiveCapability(d.id,true)}})
                        EditorIcon("Unarchive","恢复到组件目录",click={vm.work{vm.repo.archiveCapability(d.id,false)}})
                    }}
                    sectionTitle("使用此版本的规则（${usage.size}）")
                    items(usage,key={it.ruleId}){u->FormPreferences{FormSwitchPreference(title=u.ruleName,summary="${u.instances.size} 个实例",checked=u.ruleId in selected,onCheckedChange={checked->selected=if(checked)selected+u.ruleId else selected-u.ruleId})}}
                    latest?.takeIf{it.version>d.version}?.let{target->item{FormBlocks{
                        HintText("升级预览：v${d.version} → v${target.version}；已选择 ${selected.size} 条规则。新增必填参数缺失时会阻止升级。")
                        TextButton("升级所选规则",{scope.launch{try{withContext(Dispatchers.IO){vm.repo.upgradeCapability(CapabilityRef(d.id,d.version),target,selected)};usage=withContext(Dispatchers.IO){vm.repo.capabilityUsage(CapabilityRef(d.id,d.version))};selected=emptySet()}catch(e:Exception){error=e.message.orEmpty()}}},enabled=selected.isNotEmpty())
                    }}}
                }
            }
        }
    }
}
}
}
