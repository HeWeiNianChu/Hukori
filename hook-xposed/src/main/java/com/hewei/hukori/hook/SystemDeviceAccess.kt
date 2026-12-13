package com.hewei.hukori.hook

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.*
import android.view.MotionEvent
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.*

/** Independent, prepared device contracts. There are no build/SDK gates or input listeners. */
internal class SystemDeviceAccess(context:Context,private val loader:ClassLoader) : HukoriTouchAccess,AutoCloseable {
    private val fields=ConcurrentHashMap<Pair<Class<*>,String>,Field>()
    fun type(name:String):Class<*> = Class.forName(name,false,loader)
    val sources by lazy { SystemSourceMethods(loader) }
    fun field(owner:Any,name:String):Any?=fields.getOrPut(owner.javaClass to name) {
        HukoriDeviceMembers.field(owner.javaClass,name) ?: throw NoSuchFieldException("${owner.javaClass.name}.$name")
    }.get(owner)
    fun method(c:Class<*>,name:String,vararg args:Class<*>):Method=
        c.getDeclaredMethod(name,*args).apply { isAccessible=true }
    private val localService by lazy { HukoriDeviceMembers.required(type("com.android.server.LocalServices"),"getService",Any::class.java,true,Class::class.java) }
    fun local(name:String):Any {
        val target=type(name)
        return (localService.invoke(null,target) ?: throw CapabilityUnavailable("系统服务尚未就绪：$name"))
            .also { check(target.isInstance(it)) { "local_service_receiver_mismatch: $name" } }
    }
    fun outer(local:Any,owner:String):Any {
        val target=type(owner)
        val outer=HukoriDeviceMembers.field(local.javaClass,"this\$0") ?: throw CapabilityUnavailable("本地服务缺少已核对的所属对象")
        check(outer.type==target && local.javaClass.classLoader===target.classLoader) { "local_service_owner_mismatch: $owner" }
        return requireNotNull(outer.get(local)).also { check(target.isInstance(it)) }
    }
    private val dm=requireNotNull(context.getSystemService(DisplayManager::class.java))
    private var touchListener:DisplayManager.DisplayListener?=null
    private val topology=lazy { HukoriTouchTopology(::displays,{ changed ->
        val listener=object:DisplayManager.DisplayListener {
            override fun onDisplayAdded(id:Int)=changed()
            override fun onDisplayRemoved(id:Int)=changed()
            override fun onDisplayChanged(id:Int)=changed()
        }
        touchListener=listener;dm.registerDisplayListener(listener,uiHandler)
    },{ touchListener?.let(dm::unregisterDisplayListener);touchListener=null }) }
    private val displayManager by lazy { local("android.hardware.display.DisplayManagerInternal") }
    private val infoType by lazy { type("android.view.DisplayInfo") }
    private val displayInfo by lazy { HukoriDeviceMembers.required(displayManager.javaClass,"getDisplayInfo",infoType,false,Integer.TYPE) }
    private val address by lazy { requireNotNull(HukoriDeviceMembers.field(infoType,"address")).also { check(it.type==type("android.view.DisplayAddress")) } }
    private val displayName by lazy { requireNotNull(HukoriDeviceMembers.field(infoType,"name")).also { check(it.type==String::class.java) } }
    private val displayType by lazy { requireNotNull(HukoriDeviceMembers.field(infoType,"type")).also { check(it.type==Integer.TYPE) } }
    private val displayState by lazy { requireNotNull(HukoriDeviceMembers.field(infoType,"state")).also { check(it.type==Integer.TYPE) } }
    private val displayGroup by lazy { HukoriDeviceMembers.field(infoType,"displayGroupId")?.also { check(it.type==Integer.TYPE) } }
    private val groupReader by lazy { HukoriDeviceMembers.method(displayManager.javaClass,"getGroupIdForDisplay",false,Integer.TYPE)?.also { check(it.returnType==Integer.TYPE) } }
    fun groupId(display:DeviceDisplay):Int {
        val id=display.logicalId ?: throw CapabilityUnavailable("屏幕缺少逻辑显示映射")
        return groupReader?.invoke(displayManager,id) as? Int ?: run {
            val info=displayInfo.invoke(displayManager,id) ?: throw CapabilityUnavailable("屏幕已移除")
            displayGroup?.getInt(info) ?: throw CapabilityUnavailable("显示组字段不可用")
        }
    }
    private val physicalAddress=HukoriPhysicalIds()
    private val displayIds by lazy { HukoriDisplayIds(displayManager,
        { HukoriDeviceMembers.field(displayManager.javaClass,"this\$0")?.let { outer(displayManager,"com.android.server.display.DisplayManagerService") } },
        { dm.displays.map { it.displayId }.toIntArray() }) }
    val surface by lazy { type("android.view.SurfaceControl") }
    private fun physicalMethod(name:String,result:Class<*>,vararg args:Class<*>):Method {
        val modern=try { type("com.android.server.display.DisplayControl") } catch(_:ClassNotFoundException) { null }
        val owner=modern?.takeIf { HukoriDeviceMembers.method(it,name,true,*args)!=null } ?: surface
        return HukoriDeviceMembers.required(owner,name,result,true,*args)
    }
    private val physicalIds by lazy { physicalMethod("getPhysicalDisplayIds",LongArray::class.java) }
    private val physicalToken by lazy { physicalMethod("getPhysicalDisplayToken",IBinder::class.java,java.lang.Long.TYPE) }
    val setPower by lazy { HukoriDeviceMembers.required(surface,"setDisplayPowerMode",Void.TYPE,true,IBinder::class.java,Integer.TYPE) }
    private val staticInfo by lazy {
        val method=HukoriDeviceMembers.method(surface,"getStaticDisplayInfo",true,java.lang.Long.TYPE)
            ?: HukoriDeviceMembers.method(surface,"getStaticDisplayInfo",true,IBinder::class.java)
            ?: throw CapabilityUnavailable("物理显示信息接口不可用")
        check(method.returnType.name=="android.view.SurfaceControl\$StaticDisplayInfo") { "static_display_info_mismatch" };method
    }
    val uiHandler:Handler by lazy { HukoriDeviceMembers.required(type("com.android.server.UiThread"),"getHandler",Handler::class.java,true).invoke(null) as Handler }
    private val wms by lazy { outer(local("com.android.server.wm.WindowManagerInternal"),"com.android.server.wm.WindowManagerService") }
    private val touch by lazy { HukoriDispatchedTouch(wms,MotionEvent::class.java,
        { info -> physicalAddress.readPrepared(requireNotNull(address.get(info))) }) { (it as MotionEvent).eventTime } }
    private val raw by lazy {
        val names=listOf("com.android.server.input.InputManagerInternal","android.hardware.input.InputManagerInternal")
        val owners=names.mapNotNull { name ->
            val target=try { type(name) } catch(_:ClassNotFoundException) { return@mapNotNull null }
            val service=localService.invoke(null,target) ?: return@mapNotNull null
            check(target.isInstance(service)) { "input_service_receiver_mismatch" }
            outer(service,"com.android.server.input.InputManagerService")
        }
        check(owners.isNotEmpty() && owners.all { it===owners[0] }) { "原始输入服务布局缺失或不唯一" }
        HukoriRawInputDump(owners[0])
    }
    override fun prepareDispatched() { touch;uiHandler }
    override fun prepareRaw() { raw }
    override val ui:DeviceQueryDispatcher by lazy { val handler=uiHandler
        object:DeviceQueryDispatcher {
            override fun isCurrentThread()=Looper.myLooper()==handler.looper
            override fun post(task:Runnable)=handler.post(task)
            override fun remove(task:Runnable) { handler.removeCallbacks(task) }
        }
    }
    fun token(id:Long):IBinder=physicalToken.invoke(null,id) as? IBinder ?: throw CapabilityUnavailable("屏幕已离线：$id")
    fun powerMode(logicalId:Int?):Int {
        if(logicalId==null)throw CapabilityUnavailable("屏幕没有逻辑显示映射，无法安全恢复")
        val info=displayInfo.invoke(displayManager,logicalId) ?: throw CapabilityUnavailable("屏幕已离线")
        return when(displayState.getInt(info)) { 1->0;2,5->2;3->1;4->3;6->4;else->throw CapabilityUnavailable("屏幕电源状态未知") }
    }
    private fun describe(id:Int,info:Any):DeviceDisplay? {
        val kind=displayType.getInt(info)
        if(kind!=1 && kind!=2)return null // virtual / Wi-Fi displays have no physical panel token
        val value=address.get(info) ?: throw CapabilityUnavailable("屏幕缺少物理地址")
        val physical=physicalAddress.read(value)
        return DeviceDisplay("physical:$physical",displayName.get(info) as String,id,physical,id==0,kind==1,
            displayGroup?.getInt(info) ?: -1,displayState.getInt(info))
    }
    fun displays(mainOnly:Boolean=false):List<DeviceDisplay> {
        if(mainOnly) {
            val info=displayInfo.invoke(displayManager,0) ?: return emptyList()
            return listOf(describe(0,info) ?: throw CapabilityUnavailable("默认显示不是物理屏幕"))
        }
        val logical=LinkedHashMap<Long,DeviceDisplay>()
        for(id in displayIds.read()) displayInfo.invoke(displayManager,id)?.let { info -> describe(id,info)?.let {
            check(logical.put(it.physicalId,it)==null) { "物理显示存在多个逻辑映射" }
        } }
        val ids=physicalIds.invoke(null) as LongArray
        check(ids.size<=128 && ids.toSet().size==ids.size) { "物理显示列表不唯一或超出预算" }
        return ids.map { id -> logical[id] ?: run {
            val stat=staticInfo.invoke(null,if(staticInfo.parameterTypes.single()==java.lang.Long.TYPE)id else token(id))
                ?: throw CapabilityUnavailable("物理显示信息不可用")
            val internal=HukoriDeviceMembers.field(staticInfo.returnType,"isInternal") ?: throw CapabilityUnavailable("物理显示类型不可用")
            check(internal.type==java.lang.Boolean.TYPE)
            DeviceDisplay("physical:$id","物理屏幕 $id",null,id,false,internal.getBoolean(stat),-1,0)
        } }
    }
    override fun selected(selection:DisplaySelection):HukoriTouchTargets {
        selection.validate()
        val snapshot=topology.value.read(selection.scope==DisplayScope.MAIN)
        val selected=selection.select(snapshot.displays)
        if(selected.isEmpty())throw CapabilityUnavailable("没有可查询的目标屏幕")
        if(selection.scope==DisplayScope.SELECTED && selected.map { it.id }.toSet()!=selection.ids)throw CapabilityUnavailable("部分目标屏幕离线")
        if(selected.any { it.logicalId==null })throw CapabilityUnavailable("部分目标屏幕缺少逻辑显示映射")
        return snapshot.copy(displays=selected)
    }
    override fun validateSelection(targets:HukoriTouchTargets) {
        if(!topology.value.valid(targets))throw CapabilityUnavailable("触摸目标屏幕已变化")
    }
    override fun validateRawSelection(targets:HukoriTouchTargets) {
        validateSelection(targets)
        physicalAddress.validateMapping(targets.displays) { id ->
            displayInfo.invoke(displayManager,id)?.let { address.get(it) }
        }
        validateSelection(targets)
    }
    override fun close() { if(topology.isInitialized())topology.value.close() }
    override fun touchMillis(displays:List<DeviceDisplay>):Long {
        check(Looper.myLooper()==uiHandler.looper)
        val last=touch.latest(displays.map { requireNotNull(it.logicalId) },displays.map { it.physicalId })
        val now=SystemClock.uptimeMillis()
        if(last>now)throw CapabilityUnavailable("触摸事件时钟不一致")
        return now-last
    }
    override fun rawRecords():List<RawTouchSnapshot.Record> = RawTouchSnapshot.parse(raw.read())

    // Unrelated legacy diagnostic entry. It is not a prerequisite of any screen/touch path.
    fun dialogLevels():List<DialogWindowLevel> {
        check(SystemEventProfiles.builds.containsKey(Build.FINGERPRINT)) { "当前系统构建尚未适配窗口诊断" }
        val policy=field(wms,"mPolicy") ?: throw CapabilityUnavailable("窗口策略不可用")
        val query=type("com.android.server.policy.WindowManagerPolicy").getMethod("getWindowLayerFromTypeLw",Int::class.javaPrimitiveType,Boolean::class.javaPrimitiveType,Boolean::class.javaPrimitiveType)
        val usable=setOf(2002,2003,2007,2008,2009,2010,2020,2035,2038)
        return android.view.WindowManager.LayoutParams::class.java.fields.filter { it.name.startsWith("TYPE_") && it.type==Int::class.javaPrimitiveType }
            .mapNotNull { f -> val value=f.getInt(null);if(value !in 1..2999 || f.name=="TYPE_CHANGED")null else {
                val layer=runCatching { query.invoke(policy,value,true,false) as Int }.getOrDefault(-1)
                val available=value in usable && layer>=0
                DialogWindowLevel(value,f.name,layer,available,when { available->"";layer<0->"无法读取此窗口类型的实际层级";value in setOf(2006,2015,2005)->"系统强制为不可交互窗口";value<2000->"需要所属 Activity 的窗口 token";else->"系统专用窗口或需要专用 token" })
            } }.sortedWith(compareBy<DialogWindowLevel>{it.layer}.thenBy{it.type})
    }
}

internal fun unwrapDeviceFailure(t: Throwable): Throwable = if(t is InvocationTargetException && t.targetException != null) unwrapDeviceFailure(t.targetException) else t
internal fun <T> deviceCall(block: () -> T): T = try { block() } catch(t: Exception) {
    val cause = unwrapDeviceFailure(t)
    if(cause is CancellationException || cause is DeadlineExceeded || cause is CapabilityUnavailable) throw cause
    throw CapabilityUnavailable(cause.message ?: cause.javaClass.simpleName, cause)
}
