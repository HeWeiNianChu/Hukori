package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriReveal
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable internal fun InputActionFields(vm:HukoriViewModel,edit:NodeEditSession,provider:String,values:Map<String,JsonElement>,change:(Map<String,JsonElement>)->Unit){
    fun value(key:String,default:String="")=(values[key] as? JsonPrimitive)?.content ?: default
    fun set(key:String,text:String){if(!edit.closed)change(values+(key to JsonPrimitive(text)))}
    val editing = provider in InputActions.editors
    val method=value("method",InputActions.defaultMethod(provider))
    val target=value("target",InputActions.defaultTarget(provider))
    @Composable fun field(key:String,label:String,default:String="",multiline:Boolean=false){
        Box(Modifier.testTag("input_$key")){EditorField(label,value(key,default),multiline=multiline,reference=key !in InputActions.literalKeys,referenceKey="input.$key"){set(key,it)}}
    }
    @Composable fun choice(key:String,title:String,default:String,options:List<String>,label:(String)->String){
        CapabilityChoice(title,value(key,default),options,label){set(key,it)}
    }
    @Composable fun toggle(key:String,title:String,default:Boolean=false,summary:String?=null){
        FormSwitchPreference(title=title,summary=summary,checked=value(key,default.toString()).toBoolean(),onCheckedChange={set(key,it.toString())})
    }
    if (editing) {
        FormPreferences { choice("editAction", "编辑操作", "COPY", InputActions.editOperations, InputActions::editLabel) }
        HintText("使用目标应用的真实输入连接。复制、剪切和粘贴使用当前剪贴板；操作后不恢复剪贴板。撤销和重做由目标编辑器提供。")
        if (provider == InputActions.EDIT_FOCUSED) return
    } else {
    FormPreferences {
        CapabilityChoice("执行方式",method,InputActions.methods.getValue(provider).map{it.name},{when(it){
            "AUTO"->"自动选择";"CONNECTION"->"实际输入连接";"SET_TEXT"->"控件设置文本";"PASTE"->"剪贴板粘贴";"KEYBOARD"->"模拟键盘";"NODE"->if(provider==InputActions.SWIPE)"控件滚动" else "控件行为";"TOUCH"->"模拟手指";"MOUSE"->"模拟鼠标点击";else->"模拟鼠标滚轮"}
        }){next->
            val updated=values+("method" to JsonPrimitive(next)) + if(next in setOf("TOUCH","WHEEL") && value("direction","UP") !in setOf("UP","DOWN","LEFT","RIGHT")) mapOf("direction" to JsonPrimitive("UP")) else emptyMap()
            if(!edit.closed)change(if(next=="NODE" && target=="POINT")updated+("target" to JsonPrimitive("NODE"))+("space" to JsonPrimitive("NODE_PERCENT")) else updated)
        }
    }
    com.hewei.hukori.ui.design.HukoriFormSwap(method) { shownMethod ->
    HintText(when{
        provider==InputActions.TEXT && shownMethod=="AUTO"->"优先使用目标应用当前输入连接；不可用时选择支持文本设置的控件。默认在光标处插入，有选区时替换选区。输入失败或结果未知时停止。"
        provider==InputActions.TEXT && shownMethod=="CONNECTION"->"使用目标应用当前真实输入连接，需要目标应用加载应弦模块并保持输入焦点。支持编辑器动作；不创建临时输入连接。"
        provider==InputActions.TEXT && shownMethod=="SET_TEXT"->"依据当前文字和选区构造新内容。密码及未提供可靠选区的控件无法安全重写；内容被应用转换后会停止后续分段。"
        provider==InputActions.TEXT && shownMethod=="KEYBOARD"->"使用系统键盘字符映射，无法表示的文字会在输入前报错。中文和复杂表情建议使用自动或文本方式。"
        provider==InputActions.TEXT && shownMethod=="PASTE"->"通过控件粘贴行为输入。可在粘贴确认后尝试恢复原剪贴板；同时有其他应用更改剪贴板时，建议关闭恢复。"
        provider==InputActions.LONG_PRESS && shownMethod=="NODE"->"触发控件的语义长按行为；控件自行决定响应，不设置按住时长。"
        provider==InputActions.SWIPE && shownMethod=="WHEEL"->"发送鼠标滚轮轴事件，支持上下左右方向。与手指拖动的页面响应可能不同。"
        else->"可通过控件 ID、文字、描述或坐标定位。图标使用其控件信息识别；图片内容不参与匹配。提交失败或结果未知时停止，不重复尝试其他方式。"
    })
    }
    }
    if(provider==InputActions.TEXT){
        FormSection("输入内容",initial=true){
            FormFields{field("text","输入文字",multiline=true)}
            FormPreferences{
                choice("operation","写入位置","INSERT",InputTextOperation.entries.map{it.name}){when(it){"INSERT"->"光标插入 / 替换选区";"REPLACE"->"替换全部";else->"追加到末尾"}}
                choice("chunks","输入节奏","ALL",InputTextChunks.entries.map{it.name}){when(it){"ALL"->"一次性输入";"GRAPHEME"->"逐个字符";"COUNT"->"每次若干字符";else->"逐行输入"}}
            }
            InputReveal(value("chunks","ALL")=="COUNT", scene = HukoriDisclosureScene.DependentField){FormFields{field("chunkSize","每次字符数","1")}}
            InputReveal(value("chunks","ALL")!="ALL", scene = HukoriDisclosureScene.DependentField){FormFields{field("intervalMinMs","最小间隔（毫秒）","100");field("intervalMaxMs","最大间隔（与最小相同为固定间隔）",value("intervalMinMs","100"))}}
        }
        FormSection("焦点与完成动作"){
            FormPreferences{
                toggle("focus","输入前请求焦点",true)
                choice("cursor","完成后的光标","AFTER",InputCursor.entries.map{it.name}){when(it){"AFTER"->"输入内容之后";"START"->"全文开头";"END"->"全文末尾";else->"选中输入内容"}}
                choice("editorAction","编辑器动作","NONE",if(method in setOf("AUTO","CONNECTION"))listOf("NONE","DONE","GO","NEXT","PREVIOUS","SEARCH","SEND","ENTER") else listOf("NONE","ENTER")){when(it){"NONE"->"无";"DONE"->"完成";"GO"->"前往";"NEXT"->"下一项";"PREVIOUS"->"上一项";"SEARCH"->"搜索";"SEND"->"发送";else->"回车"}}
                InputReveal(method=="PASTE", scene = HukoriDisclosureScene.DependentField){toggle("restoreClipboard","粘贴后恢复剪贴板",true)}
            }
        }
    }
    FormSection("目标",initial=provider!=InputActions.TEXT){
        FormPreferences {
            CapabilityChoice("定位方式",target,InputTargetKind.entries.map{it.name}.filter{if(editing) it in setOf("NODE","CONTEXT") else it!="POINT" || provider!=InputActions.TEXT && method!="NODE"},{when(it){"FOCUSED"->"当前焦点控件";"NODE"->"控件条件";"POINT"->"指定坐标";else->"上下文节点引用"}}){next->
                if(!edit.closed)change(values+("target" to JsonPrimitive(next))+("space" to JsonPrimitive(if(next=="POINT")"PERCENT" else "NODE_PERCENT")))
            }
        }
        key(edit.key) { InputPickerButtons(vm,edit,provider,values,change) }
        InputReveal(target=="CONTEXT", scene = HukoriDisclosureScene.DependentField) {FormFields{field("targetRef","节点引用，例如 {inputResult.target}")}}
        InputReveal(target=="NODE", scene = HukoriDisclosureScene.FormSection){
            FormFields {field("viewId","控件 ID（完整 ID 或短 ID）");field("matchText","控件文字（每行一项）",multiline=true)}
            FormPreferences {
                choice("matchTextMode","文字匹配","CONTAINS",TextMatchMode.entries.map{it.name},::inputMatchLabel)
                choice("matchTextCombination","多项文字","ANY",listOf("ANY","ALL")){if(it=="ANY")"任意一项" else "同一控件满足全部"}
            }
            FormFields{field("description","内容描述（每行一项）",multiline=true)}
            FormPreferences {
                choice("descriptionMode","描述匹配","CONTAINS",TextMatchMode.entries.map{it.name},::inputMatchLabel)
                choice("descriptionCombination","多项描述","ANY",listOf("ANY","ALL")){if(it=="ANY")"任意一项" else "同一控件满足全部"}
            }
        }
        InputReveal(target!="POINT", scene = HukoriDisclosureScene.FormSection){
            FormFields{field("packages","应用包名（每行一个，留空全部）",multiline=true);field("className","控件类名");if (!editing) field("nodeIndex","第几个匹配控件","1");field("waitMs","等待目标出现（毫秒，0 为不等待）","3000")}
            FormPreferences{if(provider in setOf(InputActions.CLICK,InputActions.LONG_PRESS))toggle("findParent","查找可操作的父控件")}
        }
        InputReveal(target=="POINT" || method in setOf("TOUCH","MOUSE","WHEEL") || provider==InputActions.CLICK && method=="AUTO", scene = HukoriDisclosureScene.FormSection){
            FormPreferences{choice("space","坐标单位",if(target=="POINT")"PERCENT" else "NODE_PERCENT",InputCoordinateSpace.entries.map{it.name}.filter{it!="NODE_PERCENT"||target!="POINT"}){when(it){"PIXEL"->"屏幕像素";"PERCENT"->"屏幕百分比";else->"控件内百分比"}}}
            FormFields{field("x","横坐标 X","50");field("y","纵坐标 Y","50");field("offsetX","横向偏移（像素）","0");field("offsetY","纵向偏移（像素）","0")}
        }
        FormSection("定位范围"){
            FormFields{field("displayId","显示屏 ID","0");field("region","筛选区域：左,上,右,下（像素）");field("enhancedPackages","应用增强（包名，每行一个）",multiline=true)}
            FormPreferences{MultiChoice(linkedMapOf("1" to "应用","2" to "输入法","3" to "系统","4" to "无障碍浮层","5" to "分屏分隔","6" to "放大浮层"),value("windowTypes").lines().filter(String::isNotBlank).toSet(),"窗口类型（不选为全部）"){set("windowTypes",it.joinToString("\n"))}}
        }
    }
    if (editing) { HintText("定位结果必须唯一且可编辑；密码输入框不支持复制或剪切。聚焦后再次核对目标，失败时不改用其他控件。"); return }
    if(provider==InputActions.CLICK){
        FormSection("点击设置",initial=true){
            FormPreferences{choice("clickKind","点击次数","SINGLE",listOf("SINGLE","DOUBLE","REPEAT")){when(it){"SINGLE"->"单击";"DOUBLE"->"双击";else->"重复点击"}}}
            InputReveal(value("clickKind","SINGLE")=="REPEAT", scene = HukoriDisclosureScene.DependentField){FormFields{field("count","重复次数","1")}}
            InputReveal(method!="NODE", scene = HukoriDisclosureScene.DependentField){FormFields{field("pressMs","每次按住（毫秒）","50")}}
            InputReveal(method=="MOUSE", scene = HukoriDisclosureScene.DependentField){FormPreferences{choice("mouseButton","鼠标按键","PRIMARY",listOf("PRIMARY","SECONDARY","TERTIARY")){when(it){"PRIMARY"->"左键";"SECONDARY"->"右键";else->"中键"}}}}
        }
    }
    if(provider==InputActions.LONG_PRESS){
        FormSection("长按设置",initial=true){FormFields{HukoriReveal(method!="NODE", scene = HukoriDisclosureScene.DependentField){field("durationMs","按住时长（毫秒）","1000")};field("count","重复次数","1")}}
    }
    if(provider==InputActions.SWIPE){
        FormSection(if(method=="TOUCH")"滑动轨迹" else "滚动设置",initial=true){
            FormPreferences{
                HukoriReveal(method=="TOUCH", scene = HukoriDisclosureScene.DependentField){choice("pathMode","轨迹方式","DIRECTION",listOf("DIRECTION","POINTS","PATH")){when(it){"DIRECTION"->"方向与距离";"POINTS"->"起点与终点";else->"多点轨迹"}}}
                HukoriReveal(method!="TOUCH" || value("pathMode","DIRECTION")=="DIRECTION", scene = HukoriDisclosureScene.DependentField){choice("direction","方向","UP",if(method=="NODE")InputDirection.entries.map{it.name} else listOf("UP","DOWN","LEFT","RIGHT")){when(it){"UP"->"向上";"DOWN"->"向下";"LEFT"->"向左";"RIGHT"->"向右";"FORWARD"->"向前翻页";"BACKWARD"->"向后翻页";"TOP"->"滚动到顶部";"BOTTOM"->"滚动到底部";else->"指定行列"}}}
            }
            InputReveal(method=="TOUCH", scene = HukoriDisclosureScene.FormSection){
                FormFields{
                    com.hewei.hukori.ui.design.HukoriFormSwap(value("pathMode","DIRECTION")) { path -> FormFields {
                        when(path){"DIRECTION"->field("distance","滑动距离（当前坐标单位）","60");"POINTS"->{field("startX","起点 X","50");field("startY","起点 Y","80");field("endX","终点 X","50");field("endY","终点 Y","20")};else->field("points","轨迹点（每行 x,y，至少两个）",multiline=true)}
                    } }
                    field("durationMs","单次滑动时长（毫秒）","300");field("sampleHz","采样频率（1–120 Hz）","60")
                }
                FormPreferences{choice("curve","速度曲线","LINEAR",InputCurve.entries.map{it.name}){when(it){"LINEAR"->"匀速";"EASE_IN"->"逐渐加速";"EASE_OUT"->"逐渐减速";else->"先加速后减速"}}}
            }
            InputReveal(method=="WHEEL", scene = HukoriDisclosureScene.DependentField){FormFields{field("wheelStep","每次滚轮幅度","3")}}
            InputReveal(method=="NODE" && value("direction","UP")=="POSITION", scene = HukoriDisclosureScene.DependentField){FormFields{field("row","目标行（从 0 开始）","0");field("column","目标列（从 0 开始）","0")}}
            InputReveal(method=="NODE" && value("direction","UP") in setOf("TOP","BOTTOM"), scene = HukoriDisclosureScene.FormSection){
                FormFields{field("maxScrolls","最大滚动次数","100");field("scrollTimeoutMs","滚动截止（毫秒）","30000")}
                HintText("每次滚动后等待真实内容变化。目标拒绝继续滚动时停止并记录原因，不能据此保证页面已到边界；次数或时间用尽会明确失败。")
            }
            InputReveal(method!="NODE" || value("direction","UP") !in setOf("TOP","BOTTOM"), scene = HukoriDisclosureScene.DependentField){FormFields{field("count","重复次数","1")}}
        }
    }
    if(provider!=InputActions.TEXT)FormSection("重复间隔"){
        FormFields{field("intervalMinMs","最小间隔（毫秒）","100");field("intervalMaxMs","最大间隔（与最小相同为固定间隔）",value("intervalMinMs","100"))}
    }
}
@Composable private fun InputReveal(visible:Boolean,scene:HukoriDisclosureScene,content:@Composable ()->Unit) {
    HukoriReveal(visible, scene = scene) { FormBlocks(content=content) }
}
private fun inputMatchLabel(value:String)=when(value){"EXACT"->"完全相等";"CONTAINS"->"包含";"REGEX_CONTAINS"->"正则包含";else->"正则全匹配"}
private tailrec fun inputActivity(context:Context):Activity?=when(context){is Activity->context;is ContextWrapper->inputActivity(context.baseContext);else->null}

@Composable private fun InputPickerButtons(vm:HukoriViewModel,edit:NodeEditSession,provider:String,values:Map<String,JsonElement>,change:(Map<String,JsonElement>)->Unit){
    val scope=rememberCoroutineScope();val context=LocalContext.current
    val currentValues by rememberUpdatedState(values);val currentChange by rememberUpdatedState(change)
    var busy by remember{mutableStateOf(false)};var error by remember{mutableStateOf("")}
    fun pick(mode:InputPickMode){if(busy||edit.closed)return
        scope.launch{
            busy=true;error="";val runtime=vm.repo.runtime.value;var id:String?=null
            val reply=CompletableDeferred<Pair<String,InputPickReply>>()
            val callback=object:IHukoriPickResult.Stub(){override fun complete(requestId:String,result:String){
                runCatching{Wire.json.decodeFromString<InputPickReply>(result)}.onSuccess{reply.complete(requestId to it)}.onFailure{reply.completeExceptionally(it)}
            }}
            try{
                val api=requireNotNull(runtime){"系统模块尚未连接"}
                val request=InputPickRequest(mode,(currentValues["displayId"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0)
                id=withContext(NonCancellable+Dispatchers.IO){check(api.protocolVersion>=RuntimeWindows.MIN_RUNTIME_VERSION){"屏幕拾取需要加载新版 system_server 模块"};api.startInputPick(Wire.json.encodeToString(request),callback)}
                inputActivity(context)?.moveTaskToBack(true)
                val (returned,result)=reply.await();check(returned==id){"拾取结果不属于当前会话"}
                if(!edit.closed){
                    if(result.error.isNotEmpty())error=result.error
                    else if(!result.cancelled)currentChange(currentValues+result.values+if(mode==InputPickMode.SWIPE)mapOf("method" to JsonPrimitive("TOUCH"))else emptyMap())
                    val activity=inputActivity(context)
                    runCatching{activity?.getSystemService(ActivityManager::class.java)?.appTasks?.firstOrNull{task ->
                        task.taskInfo?.let { info ->
                            @Suppress("DEPRECATION")
                            val taskId=if(Build.VERSION.SDK_INT>=29)info.taskId else info.persistentId
                            taskId==activity.taskId
                        }==true
                    }?.moveToFront()}
                }
            }catch(t:CancellationException){throw t}catch(t:Throwable){if(!edit.closed)error=t.message ?: "拾取失败"}
            finally{val pending=id;if(pending!=null)withContext(NonCancellable+Dispatchers.IO){runCatching{runtime?.cancelInputPick(pending)}};busy=false}
        }
    }
    val tools=buildList {
        add(Triple(InputPickMode.NODE,"拾取控件","TouchApp"))
        if(provider!=InputActions.TEXT && provider !in InputActions.editors && (values["method"] as? JsonPrimitive)?.content!="NODE")add(Triple(InputPickMode.POINT,"拾取坐标","MyLocation"))
        add(Triple(InputPickMode.REGION,"拾取范围","CropFree"))
        if(provider==InputActions.SWIPE)add(Triple(InputPickMode.SWIPE,"拾取起终点","Swipe"))
    }
    com.hewei.hukori.ui.design.HukoriFormSwap(tools) { shownTools ->
    val active by rememberUpdatedState(com.hewei.hukori.ui.design.LocalHukoriContentActive.current && !edit.closed)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns=(maxWidth.value/(110f*LocalDensity.current.fontScale)).toInt().coerceIn(1,3)
        Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            shownTools.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    row.forEach { (mode,title,icon) ->
                        IconButton(onClick={if(active)pick(mode)},enabled=!busy && active,backgroundColor=Color.Transparent,
                            modifier=Modifier.weight(1f).heightIn(min=64.dp).testTag("input_pick_${mode.name.lowercase()}")) {
                            Column(Modifier.padding(8.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                val tint=if(busy)MiuixTheme.colorScheme.disabledOnSecondaryVariant else MiuixTheme.colorScheme.onSurface
                                Icon(controlIcon("material:$icon"),null,Modifier.size(22.dp),tint=tint)
                                Text(title,style=MiuixTheme.textStyles.footnote1,color=tint,textAlign=TextAlign.Center)
                            }
                        }
                    }
                    repeat(columns-row.size){Spacer(Modifier.weight(1f))}
                }
            }
        }
    }
    }
    HukoriReveal(error.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage){HintText(error,true)}
}
