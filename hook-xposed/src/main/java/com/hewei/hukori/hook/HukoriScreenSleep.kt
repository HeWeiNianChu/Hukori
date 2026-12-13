package com.hewei.hukori.hook

import android.util.SparseArray
import com.hewei.hukori.model.DeviceDisplay
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.Field

/** Borrowed PMS state. Only a proven SINGLE layout is allowed to map every panel to group zero. */
internal class HukoriScreenSleep(private val owner:Any,private val groupForDisplay:(DeviceDisplay)->Int,
    groupType:()->Class<*> = { Class.forName("com.android.server.power.PowerGroup",false,owner.javaClass.classLoader) }) {
    private fun field(name:String)=HukoriDeviceMembers.field(owner.javaClass,name)
    private val monitor=requireNotNull(field("mLock")?.get(owner)) { "PMS 锁不可用" }
    private val groups=field("mPowerGroups")?.also { check(it.type==SparseArray::class.java) }
    private val mapperField=field("mDisplayGroupPowerStateMapper")
    private val mapper=mapperField?.get(owner)
    val profile:HukoriWakefulnessProfile
    private val single:Field?
    private val mappedGroups:Field?
    private val groupedRead:java.lang.reflect.Method?
    private val groupId:java.lang.reflect.Method?
    init {
        check(groups==null || mapperField==null) { "ambiguous_power_group_layout" }
        profile=when { groups!=null->HukoriWakefulnessProfile.GROUP;mapperField!=null->HukoriWakefulnessProfile.MAPPER;else->HukoriWakefulnessProfile.SINGLE }
        single=if(profile==HukoriWakefulnessProfile.SINGLE) {
            val fields=listOfNotNull(field("mWakefulness"),field("mWakefulnessRaw"))
            check(fields.size==1 && fields.single().type==Integer.TYPE) { "single_wakefulness_layout_unverified" };fields.single()
        } else null
        mappedGroups=mapperField?.let {
            check(mapper!=null && it.type.isInstance(mapper)) { "power_mapper_unavailable" }
            check(HukoriDeviceMembers.field(it.type,"mLock")?.get(mapper)===monitor) { "power_mapper_lock_mismatch" }
            requireNotNull(HukoriDeviceMembers.field(it.type,"mDisplayGroupInfos")).also { f -> check(f.type==SparseArray::class.java) }
        }
        groupedRead=if(single==null)HukoriDeviceMembers.required(owner.javaClass,"getWakefulnessLocked",Integer.TYPE,false,Integer.TYPE) else null
        groupId=if(groups!=null) {
            val type=groupType()
            HukoriDeviceMembers.required(type,"getGroupId",Integer.TYPE)
        } else null
    }
    fun group(display:DeviceDisplay):Int {
        if(display.logicalId==null)throw CapabilityUnavailable("屏幕缺少逻辑显示映射")
        val id=if(single!=null)0 else groupForDisplay(display)
        if(id<0)throw CapabilityUnavailable("屏幕缺少有效显示组")
        synchronized(monitor) { read(id) }
        return id
    }
    private fun read(id:Int):Int {
        check(Thread.holdsLock(monitor))
        if(single!=null) { check(id==0);return single.getInt(owner) }
        val values=(groups?.get(owner) ?: mappedGroups?.get(mapper)) as? SparseArray<*>
        if(values?.get(id)==null)throw CapabilityUnavailable("显示组已移除")
        return groupedRead!!.invoke(owner,id) as Int
    }
    fun requireInteractive(id:Int) = synchronized(monitor) {
        if(read(id) !in 1..2)throw CapabilityUnavailable("屏幕正在休眠，请在唤醒后开启息屏运行")
    }
    fun sleeping(id:Int):Boolean=synchronized(monitor) {
        when(read(id)) { 0,3->true;1,2->false;else->throw CapabilityUnavailable("显示组休眠状态未知") }
    }
    /** Called after the original setter while its caller still owns PMS.mLock. */
    fun committed(target:Any?,args:List<Any?>,result:Any?):Int? {
        val state=args[if(profile==HukoriWakefulnessProfile.MAPPER)1 else 0] as Int
        if(state!=0 && state!=3)return null
        if(profile!=HukoriWakefulnessProfile.SINGLE && result!=true)return null
        check(Thread.holdsLock(monitor)) { "power_commit_lock_mismatch" }
        val id=when(profile) {
            HukoriWakefulnessProfile.GROUP -> {
                val id=groupId!!.invoke(target) as Int
                if((groups!!.get(owner) as SparseArray<*>).get(id)!==target)return null
                id
            }
            HukoriWakefulnessProfile.MAPPER -> { if(target!==mapper)return null;args[0] as Int }
            HukoriWakefulnessProfile.SINGLE -> { if(target!==owner)return null;0 }
        }
        return id.takeIf { read(it)==state }
    }
}
