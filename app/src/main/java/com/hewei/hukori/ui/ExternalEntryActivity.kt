package com.hewei.hukori.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.ImmersiveActivity
import com.hewei.hukori.data.Repository
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriAppTheme
import com.hewei.hukori.ui.design.parseThemeModeOrDefault
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import top.yukonga.miuix.kmp.basic.*
import java.util.UUID

class ExternalEntryState : ViewModel() {
    val receipt=MutableStateFlow<ExternalReceipt?>(null)
    val url=MutableStateFlow("")
    val choices=MutableStateFlow<List<Pair<String,String>>>(emptyList())
    @Volatile var id:String?=null
    var autoAllowed=true
    var opened=false
    val navigation=BrowserContinuation()
    var choiceRequest:BrowserContinuation.Request?=null
    val automaticChoice=MutableStateFlow<Pair<BrowserContinuation.Request,String>?>(null)
    private var choicesJob:Job?=null
    private var observer:((ExternalReceipt)->Unit)?=null
    fun receive(repo:Repository,intent:Intent,source:String) {
        id=UUID.randomUUID().toString();autoAllowed=true;opened=false
        choicesJob?.cancel();automaticChoice.value=null
        receipt.value=null;choices.value=emptyList()
        url.value=intent.dataString.orEmpty().takeIf { intent.action==Intent.ACTION_VIEW && intent.data?.scheme in setOf("http","https") }.orEmpty()
        val occurrence=requireNotNull(id)
        navigation.begin(occurrence);choiceRequest=null
        val receive:(ExternalReceipt)->Unit={ next ->
            receipt.update { old ->
                if(id!=occurrence || old?.complete==true || old!=null && old.revision>next.revision)old else next
            }
        }
        observer=receive
        repo.external.receive(Intent(intent),source,receive,occurrence)
    }
    fun chooseBrowser(context:Context,preferred:String?,automatic:Boolean) {
        autoAllowed=false
        if(opened || url.value.isBlank())return
        val request=navigation.request(automatic) ?: return
        choiceRequest=request;automaticChoice.value=null;choices.value=emptyList()
        choicesJob?.cancel()
        val occurrence=id;val targetUrl=url.value;val app=context.applicationContext
        // The application context and ViewModel survive rotation; a stopped window
        // can revoke navigation without cancelling already accepted rule executions.
        choicesJob=viewModelScope.launch {
            try {
                val options=withContext(Dispatchers.IO) {
                    val target=Intent(Intent.ACTION_VIEW,Uri.parse(targetUrl)).addCategory(Intent.CATEGORY_BROWSABLE)
                    @Suppress("DEPRECATION")
                    app.packageManager.queryIntentActivities(target,0).filter { it.activityInfo.packageName!=app.packageName && it.activityInfo.exported }
                        .distinctBy { ComponentName(it.activityInfo.packageName,it.activityInfo.name) }.take(256)
                        .map { ComponentName(it.activityInfo.packageName,it.activityInfo.name).flattenToString() to it.loadLabel(app.packageManager).toString() }
                }
                if(!navigation.current(request) || id!=occurrence || url.value!=targetUrl || opened)return@launch
                val preferredChoice=preferred?.let { pkg -> options.filter { ComponentName.unflattenFromString(it.first)?.packageName==pkg }.singleOrNull() }
                if(automatic && preferredChoice!=null)automaticChoice.value=request to preferredChoice.first
                else {
                    choices.value=options
                    if(options.isEmpty())receipt.value=(receipt.value ?: ExternalReceipt(id.orEmpty())).copy(error="没有可打开此链接的应用",complete=true)
                    else if(preferred!=null && preferredChoice==null)receipt.value=receipt.value?.copy(error="指定浏览器不可用，请选择其他应用")
                }
            } catch(error:CancellationException) { throw error }
            catch(error:Exception) {
                if(navigation.current(request))receipt.value=(receipt.value ?: ExternalReceipt(occurrence.orEmpty())).copy(error=error.message ?: "无法读取浏览器",complete=true)
            }
        }
    }
    fun leave() { autoAllowed=false;navigation.leave();choiceRequest=null;choicesJob?.cancel();choicesJob=null;automaticChoice.value=null;choices.value=emptyList() }
    override fun onCleared() { leave();observer=null }
}

/** Separate entry window: saved-state recreation must never resubmit an incoming intent. */
class ExternalEntryActivity : ImmersiveActivity() {
    private val state:ExternalEntryState by viewModels()
    private val repo get()=(application as HukoriApplication).repository
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        if(state.id==null) {
            if(savedInstanceState==null)receive(intent)
            else {
                state.id=savedInstanceState.getString("occurrence")
                state.navigation.begin(state.id.orEmpty());state.navigation.leave()
                state.url.value=savedInstanceState.getString("url").orEmpty()
                state.autoAllowed=false
                state.receipt.value=ExternalReceipt(state.id.orEmpty(),complete=true,error="接收窗口已恢复，可手动打开链接；原事件不会重复提交")
            }
        }
        setContent {
            val appearance by repo.appearance.collectAsState()
            val receipt by state.receipt.collectAsState()
            val url by state.url.collectAsState()
            val choices by state.choices.collectAsState()
            HukoriAppTheme(themeMode=parseThemeModeOrDefault(appearance.themeMode),appearance=appearance) {
                ExternalEntryPage(receipt,url,choices,{chooseBrowser()},{component->if(state.choices.value.any { it.first==component })state.choiceRequest?.let { openBrowser(component,it) }},{state.leave();finish()})
            }
        }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.RESUMED) {
          launch {
            state.receipt.filterNotNull().collect { receipt ->
                if(receipt.complete && state.autoAllowed && !state.opened) {
                    if(state.url.value.isBlank() && receipt.error==null) { finish() }
                    else if(receipt.error==null && receipt.browsers.isNotEmpty()) {
                        state.autoAllowed=false
                        val targets=receipt.browsers
                        chooseBrowser(if(targets.size==1)targets.single().takeIf { it.isNotBlank() } else null, automatic=true)
                    }
                }
            }
          }
          launch {
            state.automaticChoice.filterNotNull().collect { (request,component) -> openBrowser(component,request) }
          }
        } }
    }
    private fun receive(value:Intent) {
        val source=runCatching { referrer?.takeIf { it.scheme=="android-app" }?.host ?: callingPackage.orEmpty() }.getOrDefault("")
        state.receive(repo,value,source)
    }
    override fun onNewIntent(intent:Intent) { super.onNewIntent(intent);setIntent(intent);receive(intent) }
    override fun onSaveInstanceState(outState:Bundle) { outState.putString("occurrence",state.id);outState.putString("url",state.url.value);super.onSaveInstanceState(outState) }
    override fun onStop() { if(!isChangingConfigurations)state.leave();super.onStop() }
    private fun chooseBrowser(preferred:String?=null,automatic:Boolean=false) {
        state.chooseBrowser(applicationContext,preferred,automatic)
    }
    private fun openBrowser(flattened:String,request:BrowserContinuation.Request) {
        if(!state.navigation.current(request) || isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))return
        val component=ComponentName.unflattenFromString(flattened) ?: return
        check(component.packageName!=packageName)
        state.autoAllowed=false
        state.automaticChoice.value=null
        try {
            startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(state.url.value)).addCategory(Intent.CATEGORY_BROWSABLE).setComponent(component))
            state.navigation.opened(request);state.opened=true;finish()
        } catch(error:Exception) { state.receipt.value=(state.receipt.value ?: ExternalReceipt(state.id.orEmpty())).copy(error=error.message ?: "无法打开浏览器",complete=true) }
    }
}

@Composable internal fun ExternalEntryPage(receipt:ExternalReceipt?,url:String,choices:List<Pair<String,String>>,direct:()->Unit,open:(String)->Unit,cancel:()->Unit) {
    PageList(if(url.isBlank())"接收外部事件" else "浏览器链接",cancel) {
        item { HintText(if(url.isBlank())"通过已启用的自动指令处理收到的内容。" else "${url}\n\n执行完成后按命中的指令设置继续打开。取消等待或离开此页不会停止指令执行。") }
        item { Box(Modifier.fillMaxWidth().heightIn(min=64.dp),contentAlignment=androidx.compose.ui.Alignment.Center) {
            if(receipt?.complete!=true)InfiniteProgressIndicator()
            else Text(receipt.error ?: if(receipt.executions.isEmpty())"没有匹配的自动指令" else "本次执行已结束")
        } }
        item {
            com.hewei.hukori.ui.design.HukoriReveal(choices.isNotEmpty(),scene=com.hewei.hukori.ui.design.HukoriDisclosureScene.DependentField) {
                FormPreferences { choices.forEach { choice ->
                    top.yukonga.miuix.kmp.preference.ArrowPreference(title=choice.second,onClick={open(choice.first)})
                } }
            }
        }
        item { Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            TextButton("取消",onClick=cancel,modifier=Modifier.weight(1f))
            if(url.isNotBlank())TextButton("直接打开",onClick=direct,modifier=Modifier.weight(1f),colors=ButtonDefaults.textButtonColorsPrimary())
        } }
    }
}
