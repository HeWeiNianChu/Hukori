package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriFormSwap
import com.hewei.hukori.ui.design.HukoriReveal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable internal fun CommandControlFields(vm: HukoriViewModel, provider: String, values: Map<String, JsonElement>, change: (Map<String, JsonElement>) -> Unit) {
    fun value(key: String, fallback: String = "") = (values[key] as? JsonPrimitive)?.content ?: fallback
    val definition = requireNotNull(SystemControls.definition(provider))
    var choices by remember(provider) { mutableStateOf(emptyMap<String, String>()) }
    var problem by remember(provider) { mutableStateOf<String?>(null) }
    var loading by remember(provider) { mutableStateOf(false) }
    var showSpinner by remember(provider) { mutableStateOf(false) }
    var picker by rememberSaveable(provider) { mutableStateOf(false) }
    var query by rememberSaveable(provider) { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive=false } }
    val active by rememberUpdatedState(LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    val update by rememberUpdatedState(change)
    val current by rememberUpdatedState(values)
    if (provider != CommandControls.STOP_ALL) {
        val generation by vm.repo.generation.collectAsState()
        val connection by vm.repo.connection.collectAsState()
        var retry by remember(provider) { mutableIntStateOf(0) }
        LaunchedEffect(picker, loading, choices.isEmpty()) {
            showSpinner=false
            if (picker && loading && choices.isEmpty()) { delay(150); showSpinner=true }
        }
        // Resolve saved selections when this form opens, not only after opening the picker.
        // The metadata snapshot is shared with the picker and refreshed by store events;
        // typing an ID/reference or filtering the choices never starts another query.
        LaunchedEffect(vm.repo,provider,generation,connection,active,retry) {
            if (!active) return@LaunchedEffect
            loading=true; problem=null
            try {
                choices=withContext(Dispatchers.IO) {
                    // Only list metadata; opening a selector must not load every rule body.
                    val rows=ArrayList<com.hewei.hukori.store.proto.StoreProto.Card>()
                    var page=com.hewei.hukori.store.proto.StoreProto.Query.newBuilder()
                        .setKind(if(provider==CommandControls.ENABLED) 2 else 0).setLimit(200).build()
                    do {
                        ensureActive()
                        val result=vm.repo.query(page)
                        rows.addAll(result.cardsList)
                        page=page.toBuilder().setCursor(result.nextCursor).build()
                    } while(!page.cursor.isEmpty)
                    ensureActive()
                    val duplicates=rows.groupingBy { it.name }.eachCount()
                    rows.associate { it.id to (it.name + if(duplicates[it.name]!!>1) " / ${it.id}" else "") }
                }
                problem=null
            } catch(error:kotlinx.coroutines.CancellationException) { throw error }
            catch(error:Exception) { problem=error.message ?: "指令列表读取失败" }
            finally { loading=false }
        }
        FormPreferences { PreferenceSurface {
            ArrowPreference(title=if(provider==CommandControls.ENABLED) "自动指令" else "指定指令",
                modifier=Modifier.testTag("command_control_selected"),
                summary=choices[value("ruleId")] ?: value("ruleId").ifEmpty { "请选择" },
                onClick={ if(alive && active) { query=""; if(problem!=null)retry++; picker=true } })
        } }
        EditorField("指令稳定 ID / 引用", value("ruleId"), reference=true, referenceKey="$provider.ruleId") {
            if(alive && active)update(current+("ruleId" to JsonPrimitive(it)))
        }
        FormDialog(show=picker,title="选择指令",scrollHeader=true,onDismissRequest={picker=false}) {
            FormDialogCandidateBody(actions={ TextButton("取消",{picker=false},Modifier.fillMaxWidth()) },heading={
                AppSearchBar(query,{query=it},expanded,{expanded=it},"搜索指令名称或 ID",{}, {query="";expanded=false})
            }) {
                val rows=remember(choices,query) { choices.entries.filter { it.value.contains(query,true) || it.key.contains(query,true) } }
                HukoriFormSwap(if(loading && choices.isEmpty()) "loading" else "rows",animateHeight=false) { stage ->
                    if(stage=="loading") Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) { if(showSpinner) InfiniteProgressIndicator() }
                    else LazyColumn(Modifier.fillMaxSize()) {
                        problem?.let { error -> item { HintText(error,true) } }
                        items(rows,key={it.key}) { row -> PreferenceSurface {
                            ArrowPreference(title=row.value,onClick={ if(alive && active && picker) {
                                update(current+("ruleId" to JsonPrimitive(row.key))); picker=false
                            } })
                        } }
                        if(rows.isEmpty() && problem==null)item { HintText(if(query.isBlank()) "没有可选择的指令" else "没有匹配的指令") }
                    }
                }
            }
        }
    }
    if(provider==CommandControls.ENABLED) FormPreferences {
        CapabilityChoice("操作",value("operation","ENABLE"),listOf("ENABLE","DISABLE","TOGGLE"), { when(it) { "ENABLE"->"启用";"DISABLE"->"停用";else->"切换" } }) {
            if(alive && active)update(current+("operation" to JsonPrimitive(it)))
        }
    }
    HukoriReveal(problem!=null && !picker,scene=HukoriDisclosureScene.ValidationMessage) { problem?.let { HintText(it,true) } }
    HintText(definition.description)
}
