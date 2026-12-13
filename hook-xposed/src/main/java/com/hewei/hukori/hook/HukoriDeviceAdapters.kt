package com.hewei.hukori.hook

import com.hewei.hukori.model.DeviceDisplay
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/** Exact inherited members, resolved once during preparation, never by SDK or ROM identity. */
internal object HukoriDeviceMembers {
    fun field(type: Class<*>, name: String): Field? {
        var current: Class<*>? = type
        while(current!=null) {
            try { return current.getDeclaredField(name).apply {
                check(!Modifier.isStatic(modifiers)) { "field_owner_mismatch: $name" }; isAccessible=true
            } } catch(_:NoSuchFieldException) { current=current.superclass }
        }
        return null
    }
    fun method(type:Class<*>,name:String,static:Boolean=false,vararg args:Class<*>):Method? {
        var current:Class<*>?=type
        while(current!=null) {
            try { return current.getDeclaredMethod(name,*args).apply {
                check(Modifier.isStatic(modifiers)==static) { "method_owner_mismatch: $name" };isAccessible=true
            } } catch(_:NoSuchMethodException) { current=current.superclass }
        }
        return null
    }
    fun required(type:Class<*>,name:String,result:Class<*>,static:Boolean=false,vararg args:Class<*>):Method =
        (method(type,name,static,*args) ?: throw CapabilityUnavailable("系统接口缺失：${type.name}#$name"))
            .also { check(it.returnType==result) { "method_result_mismatch: $name" } }
}

/** A getter on Physical, StablePhysical, or their parent; no assumption about SDK/class naming. */
internal class HukoriPhysicalIds {
    private val readers=ConcurrentHashMap<Class<*>,(Any)->Long>()
    fun read(address:Any):Long = readers.getOrPut(address.javaClass) {
        val getter=HukoriDeviceMembers.method(address.javaClass,"getPhysicalDisplayId")
        if(getter!=null) {
            check(getter.returnType==java.lang.Long.TYPE) { "physical_address_result_mismatch" }
            val read:(Any)->Long={ getter.invoke(it) as Long };read
        } else {
            val field=HukoriDeviceMembers.field(address.javaClass,"mPhysicalDisplayId")
                ?: throw CapabilityUnavailable("屏幕缺少物理地址")
            check(field.type==java.lang.Long.TYPE) { "physical_address_field_mismatch" }
            val read:(Any)->Long={ field.getLong(it) };read
        }
    }(address).also { check(it!=-1L) { "屏幕物理地址无效" } }
    fun readPrepared(address:Any):Long = (readers[address.javaClass]
        ?: throw CapabilityUnavailable("物理地址布局已变化，等待重新准备"))(address)
    fun validateMapping(displays:List<DeviceDisplay>,addressFor:(Int)->Any?) {
        for(display in displays) {
            val logicalId=display.logicalId ?: throw CapabilityUnavailable("触摸目标缺少逻辑显示映射")
            val current=addressFor(logicalId) ?: throw CapabilityUnavailable("触摸目标屏幕已移除")
            if(readPrepared(current)!=display.physicalId)throw CapabilityUnavailable("触摸目标屏幕的物理映射已变化")
        }
    }
}

/** includeDisabled=true is used only on the verified boolean contract. No effectful probing. */
internal class HukoriDisplayIds(local:Any,legacy:()->Any?,fallback:()->IntArray) {
    private val query:()->IntArray
    init {
        val boolean=HukoriDeviceMembers.method(local.javaClass,"getDisplayIds",false,java.lang.Boolean.TYPE)
        val noArg=HukoriDeviceMembers.method(local.javaClass,"getDisplayIds")
        query=when {
            boolean!=null -> {
                check(boolean.returnType==IntArray::class.java) { "display_ids_result_mismatch" }
                val invoke:()->IntArray={ boolean.invoke(local,true) as IntArray };invoke
            }
            noArg!=null -> {
                if(noArg.returnType==IntArray::class.java) ({ noArg.invoke(local) as IntArray })
                else {
                    check(noArg.returnType.name=="android.util.IntArray") { "display_ids_result_mismatch" }
                    val array=HukoriDeviceMembers.required(noArg.returnType,"toArray",IntArray::class.java)
                    val invoke:()->IntArray={ array.invoke(requireNotNull(noArg.invoke(local))) as IntArray };invoke
                }
            }
            else -> {
                val owner=legacy()
                val ids=owner?.let { HukoriDeviceMembers.method(it.javaClass,"getDisplayIdsInternal",false,Integer.TYPE) }
                if(ids==null)fallback else {
                    check(ids.returnType==IntArray::class.java) { "display_ids_result_mismatch" }
                    // DMS filters by callingUid. This is the in-process SYSTEM_UID query.
                    val invoke:()->IntArray={ ids.invoke(owner,1000) as IntArray };invoke
                }
            }
        }
    }
    fun read():IntArray=query().also { check(it.size<=128 && it.toSet().size==it.size) { "显示列表不唯一或超出预算" } }
}

/** The native receiver/pointer belongs to IMS. Never free it or substitute another source. */
internal class HukoriRawInputDump(owner:Any) {
    private val query:()->String
    init {
        val native=HukoriDeviceMembers.field(owner.javaClass,"mNative")
        val pointer=HukoriDeviceMembers.field(owner.javaClass,"mPtr")
        check(native==null || pointer==null) { "ambiguous_native_input_layout" }
        query=if(native!=null) {
            val target=requireNotNull(native.get(owner)) { "原生输入服务尚未就绪" }
            check(native.type.isInstance(target)) { "native_input_receiver_mismatch" }
            val dump=HukoriDeviceMembers.required(native.type,"dump",String::class.java)
            val invoke:()->String={ dump.invoke(target) as? String ?: throw CapabilityUnavailable("原生输入快照为空") };invoke
        } else {
            check(pointer?.type==java.lang.Long.TYPE) { "原始触摸接口不可用" }
            val dump=HukoriDeviceMembers.required(owner.javaClass,"nativeDump",String::class.java,true,java.lang.Long.TYPE)
            val invoke:()->String={ val ptr=pointer!!.getLong(owner);check(ptr!=0L) { "原生输入服务尚未就绪" };dump.invoke(null,ptr) as? String ?: throw CapabilityUnavailable("原生输入快照为空") };invoke
        }
    }
    fun read():String=query()
}

/** WMS/gesture objects are borrowed. All field and method discovery precedes the UI callback. */
internal class HukoriDispatchedTouch(wms:Any,private val eventType:Class<*>,
    private val physicalId:((Any)->Long)?=null,private val eventTime:(Any)->Long) {
    private fun field(type:Class<*>,name:String)=HukoriDeviceMembers.field(type,name)
        ?: throw CapabilityUnavailable("系统触摸字段缺失：${type.name}#$name")
    private val rootField=field(wms.javaClass,"mRoot")
    private val root=requireNotNull(rootField.get(wms))
    private val monitor=requireNotNull(field(wms.javaClass,"mGlobalLock").get(wms))
    private val content=HukoriDeviceMembers.method(rootField.type,"getDisplayContent",false,Integer.TYPE)
        ?: throw CapabilityUnavailable("系统显示内容接口不可用")
    private val policy=field(content.returnType,"mDisplayPolicy")
    private val info=if(physicalId==null)null else field(content.returnType,"mDisplayInfo")
    private val gestures=field(policy.type,"mSystemGestures")
    private val detector=field(gestures.type,"mGestureDetector")
    private val event=field(detector.type,"mCurrentMotionEvent").also { check(it.type==eventType) { "touch_event_type_mismatch" } }
    fun latest(ids:List<Int>,physicalIds:List<Long>?=null):Long = synchronized(monitor) {
        var latest:Long?=null
        for((index,id) in ids.withIndex()) {
            val display=content.invoke(root,id) ?: throw CapabilityUnavailable("目标屏幕已移除")
            if(physicalId!=null) {
                val actual=physicalId(requireNotNull(info!!.get(display)))
                if(physicalIds?.get(index)!=actual)throw CapabilityUnavailable("目标屏幕的物理映射已变化")
            }
            val displayPolicy=policy.get(display) ?: throw CapabilityUnavailable("显示策略不可用")
            val listener=gestures.get(displayPolicy) ?: throw CapabilityUnavailable("系统未启用现成手势对象")
            val gesture=detector.get(listener) ?: throw CapabilityUnavailable("系统手势对象尚未就绪")
            val current=event.get(gesture)
            if(current!=null) {
                val time=eventTime(current)
                if(time<0)throw CapabilityUnavailable("触摸事件时间无效")
                latest=maxOf(latest ?: time,time)
            }
        }
        latest ?: throw CapabilityUnavailable("目标屏幕尚无触摸记录")
    }
}
