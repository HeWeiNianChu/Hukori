package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.store.SearchIndex
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.nav.core.*
import top.yukonga.miuix.kmp.nav.transition.*
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Serializable private sealed interface ShortcutStep : NavKey {
    @Serializable data object List : ShortcutStep
    @Serializable data object Apps : ShortcutStep
}

/** The chooser is a separate, file-backed node draft, never a SavedState shortcut/Parcel blob. */
@Composable internal fun ShortcutPickerPage(vm:HukoriViewModel,parent:NodeEditSession,template:ScriptNode?,back:()->Unit) {
    var key by rememberSaveable(parent.key){mutableStateOf("")}
    var child by remember(parent.key){mutableStateOf<NodeEditSession?>(null)}
    var error by remember{mutableStateOf("")}
    var alive by remember(parent.key){mutableStateOf(true)}
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    DisposableEffect(parent.key){onDispose{alive=false}}
    LaunchedEffect(parent.key) {
        try {
            if(key.isNotEmpty())child=withContext(Dispatchers.IO){vm.repo.edits.obtainNode(key)}
            else openCollectionDraft(vm,parent.key,parent.value,"",{alive && active && !parent.closed}) { created ->key=created.key;child=created}
            if(child==null)error="快捷方式草稿已结束，请返回重新选择"
        } catch(t:CancellationException){throw t}
        catch(t:Exception){error=t.message ?: "无法创建快捷方式草稿"}
    }
    HukoriFormSwap(child,Modifier.fillMaxSize(),contentKey={it?.key},animateHeight=false) { edit ->
        if(edit==null) {
            PageList("选择快捷方式",back) {item {
                HukoriFormSwap(error.isNotEmpty(),animateHeight=false) { failed ->
                    if(failed)HintText(error,true)
                    else Box(Modifier.fillMaxWidth().height(180.dp),contentAlignment=Alignment.Center){InfiniteProgressIndicator(size=26.dp,strokeWidth=2.4.dp)}
                }
            }}
        } else ShortcutSelectionPage(vm,edit,template,back)
    }
}

@Composable private fun ShortcutSelectionPage(vm:HukoriViewModel,edit:NodeEditSession,template:ScriptNode?,back:()->Unit) {
    val observed by edit.child.working.collectAsState()
    val target=observed.let{edit.shortcutTarget()}
    val provider=template?.provider ?: requireNotNull(edit.value.node).provider
    val pinned=provider==ShortcutCapabilities.PINNED
    val stepStack = remember(edit.key) {
        mutableStateListOf<NavKey>().apply {
            add(ShortcutStep.List)
            if (target.packageName.isBlank()) add(ShortcutStep.Apps)
        }
    }
    val showingApps = stepStack.lastOrNull() == ShortcutStep.Apps
    var query by rememberSaveable(edit.key){mutableStateOf("")}
    var ask by remember{mutableStateOf(false)}
    var saving by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf("")}
    var alive by remember(edit.key){mutableStateOf(true)}
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val scope=rememberCoroutineScope()
    val recovery by edit.child.recovery.collectAsState()
    val listing by edit.shortcutList.state.collectAsState()
    val capture by edit.capabilityCapture.state.collectAsState()
    val appCatalog by vm.repo.applicationCatalog.collectAsState()
    val targetAppLabel = remember(target.packageName, appCatalog) {
        if (target.packageName.isBlank()) ""
        else appCatalog.entries.firstOrNull { it.application.packageName == target.packageName }?.application?.label.orEmpty()
    }
    val appearance = LocalAppearance.current
    val direction = LocalLayoutDirection.current
    val transition = remember(appearance.swipeBack, direction) {
        object : NavTransition by NavTransitions.MiuixDefault {
            override val dismissDirection = if (!appearance.swipeBack) NavSwipeDirection.None
            else if (direction == LayoutDirection.Rtl) NavSwipeDirection.RightToLeft
            else NavSwipeDirection.LeftToRight
        }
    }
    // Reads are owned above navigation/animation; no duplicate Binder call for an outgoing page.
    LaunchedEffect(target.packageName,target.userId,target.profile,pinned){edit.shortcutList.load(target,pinned)}
    DisposableEffect(edit.key){onDispose{alive=false}}
    fun accepts()=alive && active && !edit.closed && !saving
    fun discard() {if(accepts()){saving=true;scope.launch{try{edit.discard();back()}finally{saving=false}}}}
    fun popApps() {
        if (!accepts()) return
        if (edit.shortcutTarget().packageName.isBlank()) {
            discard()
        } else if (stepStack.size > 1) {
            stepStack.removeLastOrNull()
        }
    }
    fun leave() {if(accepts()){if(edit.modified)ask=true else discard()}}
    fun save() {
        if(!accepts())return
        saving=true
        scope.launch {
            try {edit.confirm();back()}
            catch(t:CancellationException){throw t}
            catch(t:Exception){error=t.message ?: "无法保存快捷方式"}
            finally{saving=false}
        }
    }
    RecoveryDialog(recovery!=null && active,
        {if(accepts())scope.launch{edit.restoreRecovery()}},{if(accepts())scope.launch{edit.child.declineRecovery()}})
    val needle=remember(query){SearchIndex.fold(query)}
    val choices=remember(listing.listing.items,needle){listing.listing.items.filter{SearchIndex.fold(it.target.label+" "+it.target.id).contains(needle)}}
    NavDisplay(
        backStack = stepStack,
        onBack = { if (stepStack.size > 1) popApps() else leave() },
        transition = transition,
        effects = NavDisplayEffects(
            cornerClipRadius = rememberNavSystemCornerRadius(),
            dimAmount = .15f,
            blockInputDuringTransition = false,
            backdropColor = MiuixTheme.colorScheme.background,
        ),
    ) {
        entry<ShortcutStep.Apps> {
            SingleApplicationPickerPage(vm,edit,::popApps,template,"选择快捷方式应用",shortcut=true,scoped=true)
        }
        entry<ShortcutStep.List> {
            val contentActive by rememberUpdatedState(LocalHukoriContentActive.current)
            fun acceptsList() = contentActive && !showingApps && accepts()
            TransientBackHandler(!ask && !showingApps) { leave() }
            SearchPage(if (pinned) "固定的快捷方式" else "应用快捷方式", query, { if (acceptsList()) query = it },
                searchLabel = "搜索名称或 ID", stationary = true, back = { if (acceptsList()) leave() }, actions = {
                    TopBarIconButton(
                        icon = AppSymbols.Ok,
                        contentDescription = "确定选择",
                        enabled = target.id.isNotBlank() && !saving,
                        modifier = Modifier.testTag("shortcut_save"),
                        onClick = { if (acceptsList()) save() },
                    )
                }) { padding, _ ->
                // Controls and choices scroll together so short windows/IME cannot hide all choices.
                // The shared SearchPage owns the fixed search bar; load state never repositions it.
                LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
                    contentPadding=PaddingValues(horizontal=12.dp,vertical=12.dp)) {
                    item("controls") {
                        FormBlocks {
                            FormPreferences {
                                val appSummary = when {
                                    target.packageName.isBlank() -> "请选择应用"
                                    targetAppLabel.isNotBlank() -> "$targetAppLabel（${target.packageName}）"
                                    else -> target.packageName
                                }
                                PreferenceSurface { ArrowPreference(title = "应用", summary = appSummary, onClick = { if (acceptsList()) { edit.capabilityCapture.cancel(); if (stepStack.lastOrNull() != ShortcutStep.Apps) stepStack.add(ShortcutStep.Apps) } }) }
                                PreferenceSurface {
                                    BasicComponent(
                                        title = if (listing.loading) "正在刷新列表..." else "刷新列表",
                                        enabled = target.packageName.isNotBlank() && !listing.loading,
                                        modifier = Modifier.formPreferenceInteraction(),
                                        onClick = { if (acceptsList()) edit.shortcutList.load(target, pinned, true) },
                                    )
                                }
                                if (pinned) PreferenceSurface {
                                    BasicComponent(
                                        title = if (capture.running) "取消临时采集" else "临时采集固定请求",
                                        enabled = target.packageName.isNotBlank(),
                                        modifier = Modifier.testTag("shortcut_capture").formPreferenceInteraction(),
                                        endActions = { if (capture.running) Box(Modifier.size(24.dp)) { InfiniteProgressIndicator() } },
                                        onClick = { if (acceptsList()) { if (capture.running) edit.capabilityCapture.cancel() else edit.captureShortcut() } },
                                    )
                                }
                            }
                            if(pinned)HintText("临时采集只接收所选应用的固定请求。开始后可切到目标应用操作，再返回确认；不自动固定到桌面，也不改变桌面的处理。退出此草稿或 5 分钟到期即结束。")
                            HukoriReveal(target.id.isNotEmpty(),scene=HukoriDisclosureScene.DependentField){
                                val selectedSummary = if (target.label.isNotBlank()) "已选择：${target.label}" else "已选择：${target.id}"
                                HintText(selectedSummary)
                            }
                            HukoriReveal(error.isNotEmpty() || capture.error.isNotEmpty(),scene=HukoriDisclosureScene.ValidationMessage){HintText(listOf(error,capture.error).filter(String::isNotEmpty).joinToString("\n"),true)}
                        }
                    }
                    item("status") {
                        val phase=when{listing.loading->"loading";listing.listing.error.isNotEmpty()->"error";choices.isEmpty()->"empty";else->"ready"}
                        HukoriReveal(phase!="ready",scene=HukoriDisclosureScene.DependentField) {
                            HukoriFormSwap(phase,animateHeight=false) { state ->
                                Box(Modifier.fillMaxWidth().heightIn(min=180.dp),contentAlignment=Alignment.Center) {
                                    when(state) {
                                        "loading"->InfiniteProgressIndicator(size=26.dp,strokeWidth=2.4.dp)
                                        "error"->HintText(listing.listing.error,true)
                                        "empty"->HintText(if(needle.isEmpty())"此应用暂无可选快捷方式" else "没有匹配的快捷方式")
                                    }
                                }
                            }
                        }
                    }
                    items(choices,key={"shortcut:${it.target.id}"}) { choice ->
                        val hasLabel = choice.target.label.isNotBlank()
                        val rowSummary = when {
                            !choice.enabled -> choice.disabledReason.ifBlank { "已被应用停用" }
                            hasLabel && choice.target.id.length <= 24 -> choice.target.id
                            else -> null
                        }
                        FormPreferences(Modifier.animateItem(),outlined=false){PreferenceSurface {
                            RadioButtonPreference(title=choice.target.label.ifBlank{choice.target.id},summary=rowSummary,selected=choice.target.id==target.id,
                                enabled=choice.enabled,onClick={if(acceptsList() && choice.enabled){edit.capabilityCapture.cancel();edit.setShortcutTarget(choice.target)}})
                        }}
                    }
                    if(listing.listing.truncated)item("truncated"){HintText("此应用的快捷方式超过显示预算，仅显示部分项目。",true)}
                }
                DiscardNodeDialog(ask && active,{if(acceptsList())ask=false},::discard)
            }
        }
    }
}
