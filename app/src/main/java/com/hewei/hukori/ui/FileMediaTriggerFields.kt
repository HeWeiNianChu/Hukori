package com.hewei.hukori.ui

import androidx.compose.runtime.Composable
import com.hewei.hukori.model.FileMediaTriggers as F
import com.hewei.hukori.model.TriggerSpec
import com.hewei.hukori.ui.design.*
import kotlinx.serialization.json.*

@Composable internal fun FileMediaTriggerFields(spec:TriggerSpec,change:(TriggerSpec)->Unit) {
    val active=LocalHukoriContentActive.current
    fun set(key:String,value:JsonElement){if(active)change(spec.copy(configuration=spec.configuration+(key to value)))}
    fun text(key:String,default:String="")=F.text(spec,key,default)
    when(spec.provider) {
        in F.files -> {
            EditorField("监听路径",text("watchPath")) { set("watchPath",JsonPrimitive(it)) }
            FormPreferences {
                CapabilityChoice("监听对象",text("watchKind","DIRECTORY"),F.kinds.keys.toList(),valueLabel={F.kinds.getValue(it)}) { set("watchKind",JsonPrimitive(it)) }
                HukoriReveal(text("watchKind","DIRECTORY")=="DIRECTORY",scene=HukoriDisclosureScene.DependentField) {
                    FormSwitchPreference(title="包含子目录",checked=(spec.configuration["recursive"] as? JsonPrimitive)?.booleanOrNull==true,
                        onCheckedChange={set("recursive",JsonPrimitive(it))})
                }
                if(spec.provider==F.FILE_CHANGED)MultiChoice(F.changes,F.selected(spec,"changes",F.changes.keys),"变化类型") {
                    set("changes",JsonArray(it.map(::JsonPrimitive)))
                } else CapabilityChoice("完成依据",text("completion","STRICT"),F.completionModes.keys.toList(),valueLabel={F.completionModes.getValue(it)}) {
                    set("completion",JsonPrimitive(it))
                }
            }
            if(spec.provider==F.FILE_CHANGED)HintText("从启用后开始监听可访问的本地路径，不补发已有文件。移动到范围外时，新路径可能为空；目录递归不跟随符号链接。")
            else HukoriFormSwap(text("completion","STRICT")) { mode ->
                HintText(if(mode=="STRICT")"观察到本次写入句柄关闭，或可关联的关闭后移动时触发。关闭不保证其他句柄或未来重开不会继续写入。未观察到关闭凭据的外部移入不触发。"
                    else "写入关闭或文件移入时触发。移入的文件可能仍在写入，此模式存在提前处理半成品的风险。")
            }
        }
        in F.media -> {
            FormPreferences {
                MultiChoice(F.mediaTypes,F.selected(spec,"types",F.mediaTypes.keys),"媒体类型") { set("types",JsonArray(it.map(::JsonPrimitive))) }
                if(spec.provider==F.MEDIA_ADDED)CapabilityChoice("触发时机",text("addition","PUBLISHED"),F.additions.keys.toList(),valueLabel={F.additions.getValue(it)}) {set("addition",JsonPrimitive(it))}
                else CapabilityChoice("删除方式",text("deletion","PERMANENT"),F.deletions.keys.toList(),valueLabel={F.deletions.getValue(it)}) {set("deletion",JsonPrimitive(it))}
            }
            if(spec.provider==F.MEDIA_ADDED)HukoriFormSwap(text("addition","PUBLISHED")) { stage ->
                HintText(if(stage=="PUBLISHED")"媒体记录正式对外发布后触发。发布与字节写完是不同阶段；普通元数据修改、回收站恢复和启用前已有记录不触发。音频包含录音和音乐。"
                    else "媒体记录成功插入后触发，此时文件可能尚未写完或发布。音频包含录音和音乐。")
            } else HintText("媒体库操作成功后触发，恢复不算删除。按 URI、路径、文件名或存储卷筛选指定媒体；删除后的字段来自旧记录，无法确认的值为空。")
        }
        F.DOWNLOAD -> {
            FormPreferences {
                CapabilityChoice("任务结果",text("result","SUCCESS"),F.downloadResults.keys.toList(),valueLabel={F.downloadResults.getValue(it)}) {set("result",JsonPrimitive(it))}
            }
            HintText("适用于系统下载管理器任务，包括其他应用提交的任务。暂停、等待网络、重试和取消请求不作为完成；应用自建下载器不在此范围。")
        }
        F.SCREEN_RECORD -> HintText("系统自带录屏结束且实际保存成功后触发。失败、取消及第三方录屏不触发；输出最终内容 URI，无法确认的文件信息为空。")
    }
}
