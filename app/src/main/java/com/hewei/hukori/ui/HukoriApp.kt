package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.rememberIsWideScreen
import android.content.Intent
import android.os.Build
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.drop
import top.yukonga.miuix.kmp.glass.GlassNavigationRail
import top.yukonga.miuix.kmp.glass.GlassNavigationRailDefaults
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.glass.rememberGlassNavigationRailState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hewei.hukori.data.fragment
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.R
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import com.hewei.hukori.ui.design.glass.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.serialization.Serializable
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.nav.core.*
import top.yukonga.miuix.kmp.nav.transition.*
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.theme.*

@Serializable sealed interface Route : NavKey {
    @Serializable data class Capabilities(val kind: CapabilityKind? = null, val draftKey: String = "", val insertion: InsertionTarget? = null, val variableScope: String = "") : Route
    @Serializable data class CapabilityEditor(val id: String = "", val version: Int = 0) : Route
    @Serializable data class CapabilityInstance(val draftKey: String, val instanceId: String, val kind: CapabilityKind, val branchId:String = "") : Route
    @Serializable data class NodeReference(val editKey: String, val topic: NodeReferenceTopic) : Route
    @Serializable data class NodeCollection(val editKey:String,val address:String,val itemId:String="",val orderOnly:Boolean=false):Route
    @Serializable data class NotificationOrder(val editKey:String,val nodeId:String,val collection:String,val title:String):Route
    @Serializable data class NotificationIcon(val editKey:String,val nodeId:String,val field:String):Route
    // A reopened child gets fresh UI state even while its prior visit is still exiting.
    @Serializable data class ApplicationPicker(
        val editKey: String,
        val visitId: String = java.util.UUID.randomUUID().toString(),
        val preparedDraftKey: String? = null,
    ) : Route
    @Serializable data class ApplicationFieldPicker(val editKey:String,val fieldKey:String,val multi:Boolean):Route
    @Serializable data class ApplicationSetManager(val draftKey:String):Route
    @Serializable data class ApplicationSetItem(val draftKey:String,val setId:String,val create:Boolean=false):Route
    @Serializable data class BuiltinApplicationSetDetail(val setId:String):Route
    @Serializable data class ComponentIconPicker(val draftKey: String) : Route
    @Serializable data object Home : Route
    @Serializable data class Editor(val id: String, val command: Boolean = false, val visitId: String = java.util.UUID.randomUUID().toString()) : Route
    @Serializable data class ContextMenus(val key:String="context-menu:${java.util.UUID.randomUUID()}",val section:String="",val itemId:String="",val packageName:String=""):Route
    @Serializable data object Theme : Route
    @Serializable data class Logs(val ruleId: String = "", val actionsOnly: Boolean = false) : Route
    @Serializable data object Engines : Route
    @Serializable data object Downloads : Route
    @Serializable data class DownloadTask(val taskId:String) : Route
    @Serializable data object GlobalClipboard : Route
    @Serializable data object GlobalClipboardSettings : Route
    @Serializable data object Storage : Route
    @Serializable data class Clipboard(val kind: CapabilityKind? = null, val draftKey: String = "", val target: InsertionTarget? = null) : Route
    @Serializable data class ActionOrder(val draftKey: String) : Route
    @Serializable data class FlowOrder(val editKey:String,val nodeId:String,val collection:String,val branchId:String="",val groupId:String="") : Route
    @Serializable data class DialogOrder(val editKey:String,val nodeId:String,val collection:String,val title:String) : Route
    // Decode an old saved navigation stack, then leave the removed management screen.
    @Serializable data object ScreenInstances : Route
    @Serializable data object Gestures : Route
    @Serializable data class GestureDetail(val id:String) : Route
    @Serializable data object NotificationHiding : Route
    @Serializable data object Variables : Route
    @Serializable data class CommandParameters(val draftKey:String) : Route
    @Serializable data object Hook : Route
    @Serializable data class IconPicker(val draftKey: String) : Route
    @Serializable data class HookEditor(val draftKey: String, val triggerId: String = "") : Route
    @Serializable data class CommandOptions(val draftKey: String) : Route
    @Serializable data object EditorSettings : Route
    @Serializable data object ShortcutSettings : Route
    @Serializable data class NodeRunSettings(val draftKey: String, val nodeId: String, val condition: Boolean) : Route
    @Serializable data class ScriptEditor(val draftKey: String, val nodeId: String? = null, val condition: Boolean = false, val expressionIndex: Int = -1, val triggerId: String = "", val visitId: String = java.util.UUID.randomUUID().toString()) : Route
    @Serializable data class ExecutionResult(val requestId: String, val executionId: String = "", val actionsOnly: Boolean = false) : Route
}
/** Old saved navigation can contain removed pages, including as its only entry. */
internal fun retireLegacyRoutes(stack: MutableList<NavKey>) {
    stack.removeAll { it is Route.NodeRunSettings || it is Route.ScreenInstances }
    if (stack.isEmpty()) stack.add(Route.Home)
}

/** A rejected child can be retired only while no current navigation owner uses it. */
internal fun canRetireRejectedNodeDraft(key: String, openingKey: String?, sheetKey: String?, stack: List<NavKey>): Boolean {
    if (key == openingKey || key == sheetKey) return false
    return stack.none { route ->
        key == when (route) {
            is Route.Capabilities -> route.draftKey
            is Route.CapabilityInstance -> route.draftKey
            is Route.ScriptEditor -> route.draftKey
            is Route.HookEditor -> route.draftKey
            is Route.NodeCollection -> route.editKey
            is Route.NodeReference -> route.editKey
            is Route.ApplicationPicker -> route.editKey
            is Route.ApplicationFieldPicker -> route.editKey
            is Route.NotificationOrder -> route.editKey
            is Route.NotificationIcon -> route.editKey
            is Route.DialogOrder -> route.editKey
            is Route.FlowOrder -> route.editKey
            is Route.Clipboard -> route.draftKey
            is Route.ActionOrder -> route.draftKey
            is Route.ComponentIconPicker -> route.draftKey
            is Route.CommandParameters -> route.draftKey
            is Route.IconPicker -> route.draftKey
            is Route.CommandOptions -> route.draftKey
            is Route.NodeRunSettings -> route.draftKey
            else -> null
        }
    }
}

/** Only the owning visible sheet/page may open its selector, once per stack entry. */
internal fun canOpenNodeApplicationPicker(key: String, sheetKey: String?, stack: List<NavKey>): Boolean {
    if(key.isBlank() || stack.any { it is Route.ApplicationPicker && it.editKey == key }) return false
    if(sheetKey != null) return key == sheetKey
    return (stack.lastOrNull() as? Route.CapabilityInstance)?.draftKey == key
}

internal fun canOpenNodeApplicationFieldPicker(key: String, field: String, sheetKey: String?, stack: List<NavKey>): Boolean {
    if(field.isBlank() || stack.any { it is Route.ApplicationFieldPicker && it.editKey == key && it.fieldKey == field }) return false
    return canOpenNodeApplicationPicker(key, sheetKey, stack)
}

/** Logical route identity used to suppress duplicate pushes from rapid double taps. */
internal fun isSameLogicalRoute(current: NavKey?, next: Route): Boolean {
    if (current == null) return false
    if (current == next) return true
    return when {
        current is Route.ApplicationSetManager && next is Route.ApplicationSetManager -> true
        current is Route.ContextMenus && next is Route.ContextMenus ->
            current.section == next.section && current.itemId == next.itemId && current.packageName == next.packageName
        current is Route.Editor && next is Route.Editor ->
            current.id == next.id && current.command == next.command
        current is Route.Logs && next is Route.Logs ->
            current.ruleId == next.ruleId && current.actionsOnly == next.actionsOnly
        current is Route.ExecutionResult && next is Route.ExecutionResult ->
            current.requestId == next.requestId && current.executionId == next.executionId && current.actionsOnly == next.actionsOnly
        current is Route.DownloadTask && next is Route.DownloadTask ->
            current.taskId == next.taskId
        current is Route.GestureDetail && next is Route.GestureDetail ->
            current.id == next.id
        else -> false
    }
}

@Composable fun HukoriApp(vm: HukoriViewModel = viewModel(), predictiveBackFallback: Boolean = false, initialRoute: Route = Route.Home) {
    val appearance by vm.repo.appearance.collectAsState()
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) { owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        withFrameNanos { }
        vm.repo.releaseStartupWorkGate()
        val observation = vm.executions.observe()
        try { kotlinx.coroutines.awaitCancellation() } finally { observation.close() }
    } }
    HukoriAppTheme(parseThemeModeOrDefault(appearance.themeMode), parseHexColorOrNull(appearance.accentColorHex), appearance) {
        val activity = androidx.activity.compose.LocalActivity.current
        val dark = MiuixTheme.colorScheme.background.luminance() < .5f
        SideEffect { (activity as? com.hewei.hukori.ImmersiveActivity)?.setSystemBarDarkMode(dark) }
        val stack = rememberNavBackStack<Route>(initialRoute)
        val showDownloads by vm.repo.openDownloadManager.collectAsState()
        LaunchedEffect(showDownloads) {
            if(showDownloads) { if(stack.lastOrNull()!=Route.Downloads)stack.add(Route.Downloads);vm.repo.openDownloadManager.value=false }
        }
        val sessions = remember { mutableMapOf<Route.ScriptEditor, com.hewei.hukori.ui.editor.EditorSession>() }
        val navigationScope = rememberCoroutineScope()
        var leaving by remember { mutableStateOf(false) }
        var nodeSheetKey by rememberSaveable { mutableStateOf<String?>(null) }
        var nodeSheet by remember { mutableStateOf<NodeEditSession?>(null) }
        LaunchedEffect(nodeSheetKey) { nodeSheet = nodeSheetKey?.let { key -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { vm.repo.edits.obtainNode(key) } } }
        var openingNode by remember { mutableStateOf<Route.CapabilityInstance?>(null) }
        var lastPushedRoute by remember { mutableStateOf<Route?>(null) }
        var lastPushedAtMs by remember { mutableLongStateOf(0L) }
        fun pushRoute(route: Route) {
            if (isSameLogicalRoute(stack.lastOrNull(), route)) return
            val now = android.os.SystemClock.uptimeMillis()
            if (lastPushedRoute?.let { isSameLogicalRoute(it, route) } == true && now - lastPushedAtMs < 350L) return
            lastPushedRoute = route
            lastPushedAtMs = now
            stack.add(route)
        }
        fun removeRoute(route: Route) {
            if (stack.size > 1 && stack.lastOrNull() == route) {
                lastPushedRoute = null
                stack.removeLastOrNull()
            }
        }
        fun finishNodeRoute(route: Route) {
            if(stack.lastOrNull() != route) return
            removeRoute(route)
            while(stack.size > 1 && stack.lastOrNull() is Route.Capabilities) stack.removeLastOrNull()
        }
        fun retireUnpresentedDraft(edit: NodeEditSession) {
            navigationScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { edit.discard() }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { if (isActive) vm.postNotice(error.message ?: "无法关闭配置草稿") }
            }
        }
        fun openRoute(route: Route) {
            if(route is Route.NodeCollection) {
                val child=vm.repo.edits.nodeEdit(route.editKey) ?: return
                val parentKey=when(val top=stack.lastOrNull()) {
                    is Route.CapabilityInstance->top.draftKey
                    is Route.NodeCollection->top.editKey
                    is Route.HookEditor->top.draftKey
                    is Route.DialogOrder->top.editKey
                    is Route.NotificationOrder->top.editKey
                    is Route.FlowOrder->top.editKey
                    else->null
                }
                if(parentKey!=child.request.parentKey) {
                    if(canRetireRejectedNodeDraft(child.key,openingNode?.draftKey,nodeSheetKey,stack)) retireUnpresentedDraft(child)
                    return
                }
            }
            if(route !is Route.CapabilityInstance) { pushRoute(route); return }
            val supplied = vm.repo.edits.nodeEdit(route.draftKey)?.takeIf { it.id == route.instanceId && it.kind == route.kind }
            if(supplied != null && !canRetireRejectedNodeDraft(supplied.key,openingNode?.draftKey,nodeSheetKey,stack)) return
            if(!navigationScope.isActive || openingNode != null || nodeSheetKey != null) {
                // A second picker click may already have made a distinct child draft.
                // Retire only an unpresented matching child; never a parent or the pending owner.
                if(supplied != null) retireUnpresentedDraft(supplied)
                return
            }
            openingNode = route
            val origin = stack.lastOrNull()
            navigationScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                try {
                    openEditorDraft(acquire = {
                        vm.repo.edits.obtainNode(route.draftKey)?.takeIf { it.id==route.instanceId && it.kind==route.kind } ?: run {
                            val parent = vm.repo.edits.obtain(route.draftKey)
                            vm.repo.edits.beginNode(route.draftKey, requireNotNull(parent.working.value.fragment(route.kind, route.instanceId)) { "节点已移除" })
                        }
                    }, discard = { it.discard() }) { edit ->
                        val definition = edit.value.component?.let { ref -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { vm.repo.capability(ref) } }
                        if (stack.lastOrNull() != origin) false else {
                            when(nodePresentation(edit.value, definition)) {
                                NodePresentation.CODE -> stack.add(Route.ScriptEditor(edit.key, edit.id, edit.kind == CapabilityKind.CONDITION))
                                NodePresentation.PAGE -> stack.add(Route.CapabilityInstance(edit.key, edit.id, edit.kind,route.branchId))
                                NodePresentation.SHEET -> { nodeSheet = edit; nodeSheetKey = edit.key }
                            }
                            true
                        }
                    }
                } catch(cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch(e: Exception) { if(isActive && stack.lastOrNull() == origin) vm.postNotice(e.message ?: "无法打开配置") }
                finally { if(openingNode == route) openingNode = null }
            }
        }

        fun pop() {
            if (leaving || stack.size <= 1) return
            lastPushedRoute = null
            val route = stack.lastOrNull()
            when(route) {
                is Route.ApplicationSetManager -> {
                    navigationScope.launch {
                        runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { vm.repo.discardApplicationSetManagementDraft(route.draftKey) } }
                            .onSuccess { removeRoute(route) }
                            .onFailure { vm.postNotice(it.message ?: "无法关闭应用集草稿") }
                    }
                    return
                }
                is Route.ApplicationSetItem -> {
                    navigationScope.launch {
                        runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { vm.repo.discardApplicationSetMemberDraft(route.draftKey,route.setId) } }
                            .onSuccess { removeRoute(route) }
                            .onFailure { vm.postNotice(it.message ?: "无法关闭应用集条目") }
                    }
                    return
                }
                else -> Unit
            }
            val nodeEdit = when(route) {
                is Route.CapabilityInstance -> vm.repo.edits.nodeEdit(route.draftKey)
                is Route.NodeCollection -> vm.repo.edits.nodeEdit(route.editKey)
                else -> null
            }
            if(nodeEdit != null) {
                val autoCommitCollection = route is Route.NodeCollection && route.itemId.isBlank()
                if(nodeEdit.modified && !autoCommitCollection) nodeEdit.confirmExit.value = true
                else navigationScope.launch {
                    try {
                        if (nodeEdit.modified && autoCommitCollection) {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { nodeEdit.confirm() }
                        } else {
                            nodeEdit.discard()
                        }
                        if(stack.lastOrNull() == route) stack.removeLastOrNull()
                    } catch (error: Exception) {
                        vm.postNotice(error.message ?: "请检查配置")
                    }
                }
                return
            }
            val session = (route as? Route.ScriptEditor)?.let(sessions::get)
            val command = (route as? Route.Editor)?.let { vm.repo.edits.find(it.id.ifBlank { if(it.command)"new-command" else "new-rule" }) }
            if (session == null && command == null) {stack.removeLastOrNull();return}
            leaving = true
            navigationScope.launch {
                try {
                    if(session != null) {
                        if(session.isModified()) {session.confirmExit.value=true;return@launch}
                        session.pendingResult.value=null
                        session.discard()
                    } else if(command != null) {
                        if(command.modified) {command.confirmExit.value=true;return@launch}
                        command.discard()
                    }
                    if(stack.lastOrNull()==route) stack.removeLastOrNull()
                } catch(cancelled: kotlinx.coroutines.CancellationException) {throw cancelled}
                catch(error: Exception) {vm.postNotice(error.message ?: "退出失败，修改仍保留")}
                finally {leaving=false}
            }
        }
        LaunchedEffect(stack.toList()) { sessions.keys.retainAll(stack.filterIsInstance<Route.ScriptEditor>().toSet()) }
        val direction = LocalLayoutDirection.current
        val transition = remember(appearance.swipeBack, direction) { object : NavTransition by NavTransitions.MiuixDefault {
            override val dismissDirection = if(!appearance.swipeBack) NavSwipeDirection.None else if(direction == LayoutDirection.Rtl) NavSwipeDirection.RightToLeft else NavSwipeDirection.LeftToRight
        } }
        val dispatcher = LocalNavigationEventDispatcherOwner.current!!.navigationEventDispatcher
        AppearanceNavigation(dispatcher, fallback = predictiveBackFallback) {
        CompositionLocalProvider(
            LocalEditorSessions provides sessions,
            LocalOpenApplicationPicker provides openPicker@{ key ->
                val edit = vm.repo.edits.nodeEdit(key)
                if (!navigationScope.isActive || edit == null || edit.closed ||
                    !canOpenNodeApplicationPicker(key, nodeSheetKey, stack)) return@openPicker

                val template = applicationActionPickerTemplate(vm, edit)
                if (!canPrepareApplicationActionPicker(vm, edit)) {
                    stack.add(Route.ApplicationPicker(key))
                    return@openPicker
                }

                var unpresented: com.hewei.hukori.data.CommandEditSession? = null
                try {
                    // The store mints a new identity and creates only memory state. Hand it to
                    // the route in this input turn; restored identities still acquire on IO.
                    val draft = vm.repo.edits.createLocalPicker { draftKey ->
                        applicationActionPickerDraft(edit.value, template, draftKey)
                    }
                    unpresented = draft
                    stack.add(Route.ApplicationPicker(key, preparedDraftKey = draft.key))
                    unpresented = null
                } catch (error: Exception) {
                    vm.postNotice(error.message ?: "无法打开应用选择")
                } finally {
                    unpresented?.let { draft ->
                        navigationScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
                                draft.discard()
                                vm.repo.edits.retireClosed(draft.key)
                            }
                        }
                    }
                }
            },
            LocalOpenApplicationFieldPicker provides { editKey, fieldKey, multi ->
                val edit = vm.repo.edits.nodeEdit(editKey)
                if(navigationScope.isActive && edit != null && !edit.closed &&
                    canOpenNodeApplicationFieldPicker(editKey, fieldKey, nodeSheetKey, stack))
                    stack.add(Route.ApplicationFieldPicker(editKey, fieldKey, multi))
            },
            LocalOpenApplicationSetManager provides { key ->
                if(navigationScope.isActive && key.isNotBlank() && stack.none { it is Route.ApplicationSetManager && it.draftKey == key })
                    stack.add(Route.ApplicationSetManager(key))
            },
        ) {
        HukoriPopupScaffold {
        NoticeHost(vm.notice, vm.noticeEvents) {
        GestureShareDialog(vm)
        Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
        NavigationInteractionHost(stack.lastOrNull()) {
        NavDisplay(backStack = stack, onBack = ::pop, transition = transition, effects = NavDisplayEffects(cornerClipRadius = rememberNavSystemCornerRadius(), dimAmount = .15f, blockInputDuringTransition = false, backdropColor = MiuixTheme.colorScheme.background)) {
            visibleEntry<Route.Capabilities> { route -> CapabilityCatalogPage(vm,route,::pop,::openRoute) }
            visibleEntry<Route.CapabilityEditor> { route -> CapabilityEditorPage(vm,route,::pop) { pushRoute(it) } }
            visibleEntry<Route.CapabilityInstance> { route ->
                var edit by remember(route) { mutableStateOf(vm.repo.edits.nodeEdit(route.draftKey)) }
                LaunchedEffect(route) {
                    if(edit == null) edit = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { vm.repo.edits.obtainNode(route.draftKey) }
                    if(edit == null && stack.lastOrNull() == route) { removeRoute(route); if(!route.draftKey.startsWith("node-edit:")) openRoute(route) }
                }
                edit?.let { NodeConfigurationPage(vm, it, { removeRoute(route) }, { finishNodeRoute(route) }, ::openRoute,route.branchId) }
            }
            visibleEntry<Route.NodeReference> { route -> NodeReferencePage(vm, route) { removeRoute(route) } }
            visibleEntry<Route.NodeCollection> { route -> NodeCollectionPage(vm,route,{ removeRoute(route) },::openRoute) }
            visibleEntry<Route.NotificationOrder> { route->NotificationOrderPage(vm,route,::pop,::openRoute) }
            visibleEntry<Route.NotificationIcon> { route->NotificationIconPage(vm,route,::pop) }
            visibleEntry<Route.ApplicationPicker> { route -> ApplicationPickerPage(vm, route.editKey, { removeRoute(route) }, ::openRoute, route.preparedDraftKey) }
            visibleEntry<Route.ApplicationFieldPicker> { route -> ApplicationFieldPickerPage(vm,route.editKey,route.fieldKey,route.multi) { removeRoute(route) } }
            visibleEntry<Route.ApplicationSetManager> { route -> ApplicationSetManagementPage(vm,route.draftKey,{removeRoute(route)},::openRoute) }
            visibleEntry<Route.ApplicationSetItem> { route -> ApplicationSetItemPage(vm,route.draftKey,route.setId,route.create) { removeRoute(route) } }
            visibleEntry<Route.BuiltinApplicationSetDetail> { route -> BuiltinApplicationSetDetailPage(vm, route.setId) { removeRoute(route) } }
            visibleEntry<Route.ComponentIconPicker> { route -> IconPickerPage(vm,route.draftKey,::pop,true) }
            visibleEntry<Route.Home> { MainPages(vm, ::pushRoute) }
            visibleEntry<Route.Editor> { route -> CommandEditor(vm, route, ::pop, ::openRoute) }
            visibleEntry<Route.Hook> { HookPage(vm, { stack.removeLastOrNull() }, ::pushRoute) }
            visibleEntry<Route.IconPicker> { route -> CommandEditHost(vm.repo, route.draftKey, { stack.removeLastOrNull() }) { IconPickerPage(vm,route.draftKey,{ stack.removeLastOrNull() }) } }
            visibleEntry<Route.HookEditor> { route -> CommandEditHost(vm.repo, route.draftKey, { stack.removeLastOrNull() }) { HookEditorPage(vm,route.draftKey,{ stack.removeLastOrNull() },route.triggerId) { pushRoute(it) } } }
            visibleEntry<Route.CommandOptions> { route -> CommandEditHost(vm.repo, route.draftKey, { stack.removeLastOrNull() }) { CommandOptionsPage(vm,route.draftKey,{ stack.removeLastOrNull() },{ pushRoute(it) }) } }
            visibleEntry<Route.ContextMenus> { route -> ContextMenuPage(vm,route,{stack.removeLastOrNull()}, ::pushRoute) }
            visibleEntry<Route.EditorSettings> { EditorSettingsPage({ stack.removeLastOrNull() }) { pushRoute(Route.ShortcutSettings) } }
            visibleEntry<Route.ShortcutSettings> { ShortcutSettingsPage { stack.removeLastOrNull() } }
            visibleEntry<Route.NodeRunSettings> { LaunchedEffect(Unit) { retireLegacyRoutes(stack) } }
            visibleEntry<Route.ScriptEditor> { route ->
                ScriptEditorRoute(vm.repo, route, ::pop, saved = { if(route.expressionIndex >= 0) removeRoute(route) else finishNodeRoute(route) }) { request -> pushRoute(Route.ExecutionResult(request)) }
            }
            visibleEntry<Route.ExecutionResult> { route ->
                ExecutionResultPage(vm.repo, route, ::pop, notify = vm::postNotice) { step ->
                    val editorRoute = stack.filterIsInstance<Route.ScriptEditor>().lastOrNull()
                    val session = editorRoute?.let(sessions::get)
                    if (session != null) navigationScope.launch {
                        session.showRuntimeError(step)?.let { target -> session.navigationTarget.value = target; pop() }
                    } else vm.postNotice("请从原编辑器的运行结果定位错误")
                }
            }
            visibleEntry<Route.Theme> { ThemeSettingsScreen(appearance, { stack.removeLastOrNull() }, vm.repo::setAppearance, preview = vm.repo::previewAppearance, commandTabIcon = controlIcon("material:Bolt")) }
            visibleEntry<Route.Logs> { route -> LogPage(vm, route.ruleId, { stack.removeLastOrNull() }, route.actionsOnly, openEditor = ::pushRoute) { pushRoute(Route.ExecutionResult("", it, route.actionsOnly)) } }
            visibleEntry<Route.Engines> { EnginePage(vm) { stack.removeLastOrNull() } }
            visibleEntry<Route.Downloads> { DownloadManagerPage(vm,::pop,::openRoute) }
            visibleEntry<Route.DownloadTask> { route -> DownloadManagerPage(vm,::pop,::openRoute,route.taskId) }
            visibleEntry<Route.Storage> { StoragePage(vm) { stack.removeLastOrNull() } }
            visibleEntry<Route.GlobalClipboard> { GlobalClipboardPage(vm, ::pop, ::openRoute) }
            visibleEntry<Route.GlobalClipboardSettings> { GlobalClipboardSettingsPage(vm, ::pop) }
            visibleEntry<Route.Clipboard> { route -> CommandClipboardPage(vm,route,::pop) }
            visibleEntry<Route.FlowOrder> { route -> FlowOrderPage(vm,route,{removeRoute(route)},::openRoute) }
            visibleEntry<Route.DialogOrder> { route -> DialogOrderPage(vm,route,{removeRoute(route)},::openRoute) }
            visibleEntry<Route.ActionOrder> { route -> CommandEditHost(vm.repo,route.draftKey,::pop) { ActionOrderPage(vm,route.draftKey,::pop,::openRoute) } }
            visibleEntry<Route.ScreenInstances> {
                LaunchedEffect(Unit) { retireLegacyRoutes(stack) }
            }
            visibleEntry<Route.Gestures> { GestureLibraryPage(vm,{stack.removeLastOrNull()}, ::pushRoute) }
            visibleEntry<Route.GestureDetail> { route -> GestureDetailPage(vm,route.id){stack.removeLastOrNull()} }
            visibleEntry<Route.NotificationHiding> { NotificationHidingPage(vm) { stack.removeLastOrNull() } }
            visibleEntry<Route.Variables> { VariablesPage(vm) { stack.removeLastOrNull() } }
            visibleEntry<Route.CommandParameters> { route -> CommandEditHost(vm.repo,route.draftKey,::pop) { VariableManagerPage(vm,route.draftKey,::pop) } }
        }
        val childRouteOwnsNodeDraft = when (stack.lastOrNull()) {
            is Route.ApplicationPicker, is Route.ApplicationFieldPicker,
            is Route.ApplicationSetManager, is Route.ApplicationSetItem -> true
            else -> false
        }
        RetainedPopup(nodeSheet) { edit, shown, finished ->
            NodeConfigurationSheet(vm, edit, visible = shown && !childRouteOwnsNodeDraft,
                childOwnsInput = childRouteOwnsNodeDraft, onDismissFinished = finished) { saved ->
                nodeSheet = null; nodeSheetKey = null
                if(saved) while(stack.size > 1 && stack.lastOrNull() is Route.Capabilities) stack.removeLastOrNull()
            }
        }
        }
        }
        }
        }
        }
        }
    }
}
@Composable internal fun MainPages(vm: HukoriViewModel, open: (Route) -> Unit) {
    val appearance by vm.repo.appearance.collectAsState()
    val pager = rememberHukoriMainPagerState(4)
    val reselectSignals = remember { mutableStateListOf(0, 0, 0, 0) }
    fun selectTab(index: Int, animate: Boolean = true) {
        if (index == pager.selectedIndex) {
            if (index in reselectSignals.indices) reselectSignals[index] = reselectSignals[index] + 1
        } else {
            pager.selectPage(index, animate = animate)
        }
    }
    val directPage = remember(vm) {
        CommandGridMemory().apply {
            val prefs = vm.repo.directLayout.value
            val sig = com.hewei.hukori.data.StartupSnapshotStore.homeSignature(prefs, true)
            vm.repo.cachedHome(true, sig)?.let { seed ->
                rules.value = seed.rules
                homeRules.value = seed.rules
                total.longValue = seed.total
                homeTotal.longValue = seed.total
                counts.value = seed.counts
                seededSignature = sig
            }
        }
    }
    val automaticPage = remember(vm) {
        CommandGridMemory().apply {
            val prefs = vm.repo.autoLayout.value
            val sig = com.hewei.hukori.data.StartupSnapshotStore.homeSignature(prefs, false)
            vm.repo.cachedHome(false, sig)?.let { seed ->
                rules.value = seed.rules
                homeRules.value = seed.rules
                total.longValue = seed.total
                homeTotal.longValue = seed.total
                counts.value = seed.counts
                seededSignature = sig
            }
        }
    }
    var prepareAdjacent by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        prepareAdjacent = true
    }
    var searching by remember { mutableStateOf(false) }
    val backdrop = rememberHukoriBackdrop()
    val density = LocalDensity.current
    val ime = WindowInsets.ime.getBottom(density) > 0
    val bottom = WindowInsets.navigationBars.union(WindowInsets.captionBar).asPaddingValues().calculateBottomPadding() + 12.dp
    val items = remember {
        listOf(
            HukoriNavigationItem("一键指令", controlIcon("material:Bolt")),
            HukoriNavigationItem("自动指令", AppSymbols.ControlCenter),
            HukoriNavigationItem("创意工坊", AppSymbols.CloudFill),
            HukoriNavigationItem("设置", AppSymbols.AppSettings),
        )
    }
    val wide = rememberIsWideScreen()
    val glassRail = wide && appearance.usesGlass
    val rail = if (glassRail) {
        rememberGlassNavigationRailState(appearance.navigationRailExpanded).also { state ->
            LaunchedEffect(appearance.navigationRailExpanded) { state.expanded = appearance.navigationRailExpanded }
            LaunchedEffect(state) {
                snapshotFlow { state.expanded }.drop(1).collect { expanded ->
                    if (vm.repo.appearance.value.navigationRailExpanded != expanded)
                        vm.repo.setAppearance { it.copy(navigationRailExpanded = expanded) }
                }
            }
        }
    } else null
    Box(Modifier.fillMaxSize()) {
        val floating = !wide && appearance.bottomBar.style != BottomBarStyle.STANDARD
        Row(Modifier.fillMaxSize()) {
            if(wide && !glassRail) HukoriNavigationRail(items, pager.selectedIndex, { selectTab(it, animate = !appearance.navigationRailExpanded) }, appearance.navigationRailExpanded, { vm.repo.setAppearance { p -> p.copy(navigationRailExpanded = it) } }, onReselect = { selectTab(it) })
            Scaffold(modifier = Modifier.weight(1f).then(if (glassRail && rail != null) Modifier.layout { measurable, constraints ->
                val inset = ((GlassNavigationRailDefaults.Margin + GlassNavigationRailDefaults.ExpandedWidth).toPx() * rail.progress)
                    .roundToInt().coerceIn(0, constraints.maxWidth)
                val child = measurable.measure(constraints.offset(horizontal = -inset))
                layout(constraints.maxWidth, child.height) { child.placeRelative(inset, 0) }
            } else Modifier), containerColor = MiuixTheme.colorScheme.background,
                contentWindowInsets = WindowInsets(0),
                bottomBar = { if(!wide && !floating && !searching) HukoriBottomBar(items, pager.selectedIndex, { selectTab(it) }, appearance.bottomBar, backdrop, Modifier.noticeObstruction(), onReselect = { selectTab(it) }) }) { padding ->
                Box(Modifier.fillMaxSize()) {
                    val capture = if(Build.VERSION.SDK_INT >= 33 && !ime && appearance.samplesBackdrop) backdrop?.captureModifier ?: Modifier else Modifier
                    CompositionLocalProvider(LocalFloatingBarInset provides if(floating) bottom + 82.dp else if(wide) pageBottomInset + 16.dp else padding.calculateBottomPadding() + 16.dp, LocalBarBackdrop provides backdrop, LocalSearchVisibility provides { searching = it },
                        LocalRailTitleAlpha provides { if (glassRail && rail != null && !searching) rail.progress else 1f }) {
                        HukoriRetainedTabs(pager, -1, Unit, Modifier.fillMaxSize(), capture = capture, prepareAdjacent = prepareAdjacent) { index ->
                            CompositionLocalProvider(LocalPageActive provides (pager.selectedIndex == index)) { when(index) {
                                0 -> CommandGrid(vm, true, open, directPage, onSwitchTab = { pager.selectPage(it) }, reselectSignal = reselectSignals[0])
                                1 -> CommandGrid(vm, false, open, automaticPage, onSwitchTab = { pager.selectPage(it) }, reselectSignal = reselectSignals[1])
                                2 -> WorkshopPage()
                                else -> SettingsPage(vm, open, reselectSignal = reselectSignals[3])
                            } }
                        }
                    }
                    if(floating && !ime && !searching) HukoriBottomBar(items, pager.selectedIndex, { selectTab(it) }, appearance.bottomBar, backdrop,
                        Modifier.align(Alignment.BottomCenter).noticeObstruction().windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal)).padding(bottom = bottom),
                        onReselect = { selectTab(it) })
                }
            }
        }
        if (glassRail && rail != null && !searching) GlassNavigationRail(
            items = items.map { GlassNavigationItem(it.icon, it.label, contentDescription = it.label) },
            selectedIndex = pager.selectedIndex, onSelect = { selectTab(it, animate = !rail.expanded) },
            backdrop = glassBackdrop(backdrop), state = rail,
            stroke = glassStroke(GlassNavigationRailDefaults.stroke()),
            modifier = Modifier.fillMaxSize(),
            expandContentDescription = "展开导航", collapseContentDescription = "收起导航",
        )
    }
}
