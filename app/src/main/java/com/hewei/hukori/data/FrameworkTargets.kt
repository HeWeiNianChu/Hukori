package com.hewei.hukori.data

import android.os.Bundle
import com.hewei.hukori.ipc.Protocol
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.HotReloadResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

/** The opaque framework handles are held only in memory; PID is never used as identity. */
class FrameworkTargets(private val repository: Repository) {
    val targets=MutableStateFlow<List<HookedTarget>>(emptyList())
    val notice=MutableStateFlow("")
    val supported=MutableStateFlow(false)
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    suspend fun refresh()=withContext(Dispatchers.IO){
        val service=repository.frameworkConnection.value
        if(service==null){targets.value=emptyList();supported.value=false;return@withContext}
        try{
            supported.value=service.apiVersion>=XposedService.API_102
            if(supported.value){
                val snapshot=service.runningTargets
                if(repository.frameworkConnection.value===service)targets.value=snapshot
            }else targets.value=emptyList()
        }catch(e:Exception){targets.value=emptyList();notice.value=e.message ?: "框架进程列表暂不可用"}
    }
    fun reload(target:HookedTarget,explicitSystem:Boolean=false){
        val critical=requiresSystemReloadConfirmation(target.processName)
        check(!critical||explicitSystem){"系统进程需要显式重载"}
        val service=repository.frameworkConnection.value ?: return
        scope.launch{
            try{
                check(service.apiVersion>=102)
                check(target.state!=HookedTarget.State.RELOADING){"该进程正在重载"}
                val data=Bundle().apply{putBoolean(Protocol.HOT_RELOAD_EXPLICIT,explicitSystem);putInt("hukori.reloadProtocol",1)}
                service.hotReloadModule(target,data){_,result->
                    notice.value=when(result.status()){
                        HotReloadResult.Status.SUCCEEDED->"模块已重载：${target.processName}"
                        HotReloadResult.Status.FAILED->result.message()?.let{"重载失败：$it；若清理或恢复失败，请正常重新启动目标进程"} ?: "当前实例拒绝重载：可能仍在忙碌、等待协议升级，或已停止接收任务而需要正常重新启动目标进程"
                        HotReloadResult.Status.UNSUPPORTED->"框架无法重载此进程，正常重新启动目标后生效"
                        HotReloadResult.Status.IN_PROGRESS->"该进程正在重载"
                        HotReloadResult.Status.PROCESS_DIED->"目标进程已退出，下次启动加载新版本"
                    }
                    scope.launch{refresh()}
                }
            }catch(e:Exception){notice.value=e.message ?: "重载请求未提交"}
        }
    }
}
