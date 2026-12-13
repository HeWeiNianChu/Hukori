package com.hewei.hukori.data

import com.hewei.hukori.ipc.IHukoriRuntime
import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** At most one Binder read plus the latest pending selection. Rotation reuses this draft cache. */
class EditorShortcutList(private val runtime: StateFlow<IHukoriRuntime?>, dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate) : AutoCloseable {
    data class State(val loading:Boolean=false,val listing:ShortcutList=ShortcutList())
    private data class Query(val packageName:String,val user:Int,val profile:String,val pinned:Boolean,val revision:Long,val runtime:IHukoriRuntime?)
    val state=MutableStateFlow(State())
    private val owner=SupervisorJob()
    private val scope=CoroutineScope(owner+dispatcher)
    private val lock=Any()
    private val requests=Channel<Query>(Channel.CONFLATED)
    private var last:Query?=null
    private var revision=0L
    private var closed=false
    private var reader:Job?=null
    // Invalidate on the existing Binder/retirement events, never a timer. A live replacement also
    // invalidates the list, even when the selected package and user have not changed.
    init { scope.launch(start=CoroutineStart.UNDISPATCHED) {
        runtime.collect { service ->
            synchronized(lock) { last?.takeIf { it.runtime !== service } }?.let {
                load(ShortcutTarget(packageName=it.packageName,userId=it.user,profile=it.profile),it.pinned,refresh=true)
            }
        }
    } }
    fun load(target:ShortcutTarget,pinned:Boolean,refresh:Boolean=false):Unit = synchronized(lock) {
        if(closed)return
        val query=Query(target.packageName,target.userId,target.profile,pinned,revision+1,runtime.value)
        if(!refresh && last?.let{it.packageName==query.packageName && it.user==query.user && it.profile==query.profile && it.pinned==query.pinned && it.runtime===query.runtime}==true)return
        last=query;revision=query.revision
        state.value=State(loading=target.packageName.isNotBlank())
        if(target.packageName.isBlank())return
        if(reader==null)reader=scope.launch {
            for(request in requests) {
                val result=try {withContext(Dispatchers.IO) {
                    val service=request.runtime ?: error("系统运行时未连接")
                    check(service.protocolVersion>=ShortcutCapabilities.MIN_RUNTIME_VERSION){"快捷方式查询需要加载新版系统模块"}
                    val pkg = if (request.profile.isEmpty()) request.packageName else {
                        check(service.protocolVersion >= ApplicationSetCapabilities.PROFILE_RUNTIME_VERSION) { "此系统模块不支持所选资料" }
                        requireNotNull(ApplicationProfileKey.parse(request.profile)).qualify(request.packageName)
                    }
                    val text=service.queryShortcuts(pkg,request.user,request.pinned)
                    require(text.toByteArray().size<=Wire.MAX_BYTES){"快捷方式列表超过传输预算"}
                    DictionaryValues.checkJsonDepth(text,64)
                    Wire.json.decodeFromString<ShortcutList>(text).also { list ->
                        require(list.items.size<=200 && list.items.map{it.target.id}.distinct().size==list.items.size) { "快捷方式列表数量或身份无效" }
                        list.items.forEach { choice ->
                            ShortcutCapabilities.validate(choice.target)
                            require(choice.target.packageName==request.packageName && choice.target.profile==request.profile && (request.user<0 || choice.target.userId==request.user)) { "快捷方式列表所属应用或用户已改变" }
                        }
                    }
                }} catch(t:CancellationException){throw t}
                catch(t:Exception){ShortcutList(error=(t.message ?: "快捷方式列表不可用").take(512))}
                synchronized(lock) { if(!closed && last==request && runtime.value===request.runtime)state.value=State(listing=result) }
            }
        }
        requests.trySend(query)
    }
    override fun close(){synchronized(lock){closed=true;requests.close();owner.cancel();last=null;state.value=State()}}
    suspend fun awaitClosed(){owner.join()}
}
