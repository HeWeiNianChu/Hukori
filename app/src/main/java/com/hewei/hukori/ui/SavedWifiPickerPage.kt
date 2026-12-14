package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.store.SearchIndex
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.RadioButtonPreference

/** Selection only edits the child draft after explicit confirmation. No connection is made here. */
@Composable internal fun SavedWifiPickerPage(vm: HukoriViewModel, edit: NodeEditSession, back: () -> Unit,
    template: ScriptNode?, loadNetworks: () -> List<SavedWifiNetwork> = vm.repo::savedWifiNetworks) {
    fun current(): Pair<String, String> {
        val node = requireNotNull(edit.value.node)
        val values = SystemControls.values(if(template == null) node else template.copy(boundParameters = requireNotNull(node.component).arguments))
        fun text(key: String) = (values[key] as? JsonPrimitive)?.content.orEmpty()
        return text("networkId") to text("ssid")
    }
    val initial = remember(edit.key) { current() }
    var selectedId by rememberSaveable(edit.key) { mutableStateOf(initial.first) }
    var selectedSsid by rememberSaveable(edit.key) { mutableStateOf(initial.second) }
    var query by rememberSaveable(edit.key) { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    var networks by remember { mutableStateOf<List<SavedWifiNetwork>?>(null) }
    var error by remember { mutableStateOf("") }
    var alive by remember { mutableStateOf(true) }
    var leaving by remember(edit.key) { mutableStateOf(false) }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun acceptsInput() = alive && active && !leaving && !edit.closed
    fun finish() { if(acceptsInput()) { leaving = true; back() } }
    LaunchedEffect(edit.key, active, leaving) {
        if(!acceptsInput() || networks != null) return@LaunchedEffect
        try {
            val loaded = withContext(Dispatchers.IO) { loadNetworks() }
            if(acceptsInput()) networks = loaded
        }
        catch(t: kotlinx.coroutines.CancellationException) { throw t }
        catch(t: Exception) { if(acceptsInput()) { networks = emptyList(); error = t.message ?: "已保存 WiFi 读取失败" } }
    }
    fun leave() { if(acceptsInput()) { if((selectedId to selectedSsid) != initial) discard = true else finish() } }
    TransientBackHandler(acceptsInput() && !discard && (selectedId to selectedSsid) != initial, ::leave)
    fun save() {
        if(!acceptsInput()) return
        try {
            check(current() == initial) { "WiFi 选择已在其他位置修改" }
            require(networks.orEmpty().any { it.networkId.toString() == selectedId && it.ssid == selectedSsid }) { "请选择已保存的 WiFi" }
            val updates = mapOf("networkId" to JsonPrimitive(selectedId), "ssid" to JsonPrimitive(selectedSsid))
            val value = edit.value; val node = requireNotNull(value.node)
            edit.update(value.copy(node = if(template == null) node.copy(configuration = node.configuration + updates, boundParameters = node.boundParameters - updates.keys)
                else node.copy(component = requireNotNull(node.component).copy(arguments = requireNotNull(node.component).arguments + updates))))
            finish()
        } catch(t: Exception) { error = t.message ?: "网络选择无法保存" }
    }
    val needle = SearchIndex.fold(query)
    val shown = remember(networks, needle) { networks.orEmpty().filter { SearchIndex.fold(it.ssid).contains(needle) } }
    val browseList = rememberLazyListState()
    val searchList = rememberLazyListState()
    SearchPage("已保存的 WiFi", query, { if(acceptsInput()) query = it }, searchLabel = "搜索 WiFi", stationary = true, searchScrollOffset = { if (searchList.firstVisibleItemIndex > 0) Float.MAX_VALUE else searchList.firstVisibleItemScrollOffset.toFloat() }, back = ::leave, actions = {
        TopBarIconButton(onClick = ::save, icon = AppSymbols.Ok, contentDescription = "确定选择", modifier = Modifier.testTag("saved_wifi_confirm"), enabled = selectedId.isNotEmpty())
    }) { padding, searching ->
        LazyColumn(Modifier.fillMaxSize().testTag("saved_wifi_list").padding(if (searching) PaddingValues(0.dp) else padding).consumeWindowInsets(padding).imePadding(), state = if (searching) searchList else browseList, contentPadding = if (searching) searchResultPadding(padding) else PaddingValues(12.dp)) {
            item("loading") { HukoriReveal(networks == null, scene = HukoriDisclosureScene.DependentField) {
                Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) { InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) }
            } }
            items(shown, key = { it.networkId }) { network ->
                FormPreferences(Modifier.animateItem(), outlined = false) { PreferenceSurface {
                    RadioButtonPreference(modifier = Modifier.testTag("saved_wifi_network_${network.networkId}"), title = network.ssid, summary = "网络 ID ${network.networkId}", selected = selectedId == network.networkId.toString() && selectedSsid == network.ssid,
                        onClick = { if(acceptsInput()) { selectedId = network.networkId.toString(); selectedSsid = network.ssid } })
                } }
            }
            item("empty") { HukoriReveal(networks != null && shown.isEmpty() && error.isEmpty(), scene = HukoriDisclosureScene.DependentField) { HintText("没有匹配的已保存 WiFi") } }
            item("error") { HukoriReveal(error.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(error, true) } }
        }
        DiscardNodeDialog(discard && active, { if(acceptsInput()) discard = false }, { finish() })
    }
}
