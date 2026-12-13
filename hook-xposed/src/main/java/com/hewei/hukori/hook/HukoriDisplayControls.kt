@file:Suppress("MissingPermission")
package com.hewei.hukori.hook

import android.content.Context
import android.hardware.display.DisplayManager
import android.provider.Settings
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlin.math.roundToInt

internal interface HukoriDisplayPort : AutoCloseable {
    val valid:Boolean get()=true
    fun prepareBrightness(read:Boolean,write:Boolean)
    fun brightness():Double
    fun brightness(value:Double)
    fun setting(key:String):Int
    fun setting(key:String,value:Int)
    override fun close() {}
}

internal class HukoriAndroidDisplayPort(private val context:Context,access:SystemControlAccess):HukoriDisplayPort {
    private val service=lazy { access.optionalService("display","android.hardware.display.IDisplayManager") }
    private val display by lazy { context.getSystemService(DisplayManager::class.java) }
    private val methods=HukoriBrightnessMethods({service.value?.let { HukoriCallTarget(it.api,it.type) }},
        {display?.let { HukoriCallTarget(it,DisplayManager::class.java) }},0)
    override val valid get()=!service.isInitialized() || service.value?.valid!=false
    override fun prepareBrightness(read:Boolean,write:Boolean) {if(read)methods.read;if(write)methods.write}
    override fun brightness():Double {
        val get=methods.read
        return HukoriBrightnessScale.percent(if(get!=null)get.decimal().toDouble() else setting(Settings.System.SCREEN_BRIGHTNESS).toDouble()/255)
    }
    override fun brightness(value:Double) {
        val set=methods.write
        if(set!=null)set.decimal((value/100).toFloat()) else setting(Settings.System.SCREEN_BRIGHTNESS,(value*255/100).roundToInt())
    }
    override fun setting(key:String)=Settings.System.getInt(context.contentResolver,key)
    override fun setting(key:String,value:Int) {check(Settings.System.putInt(context.contentResolver,key,value)) {"系统拒绝写入 $key"}}
    override fun close() {if(service.isInitialized())service.value?.close()}
}

internal object HukoriBrightnessScale {
    fun percent(value:Double):Double {
        if(!value.isFinite() || value !in 0.0..1.0)throw CapabilityUnavailable("系统亮度未知或超出普通亮度范围")
        return (value*10000).roundToInt()/100.0
    }
}

internal class DisplayControls(private val port:HukoriDisplayPort):SystemControlBinding {
    constructor(context:Context,access:SystemControlAccess):this(HukoriAndroidDisplayPort(context,access))
    override val valid get()=port.valid
    private fun auto()=when(port.setting(Settings.System.SCREEN_BRIGHTNESS_MODE)) {
        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC->true
        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL->false
        else->throw CapabilityUnavailable("自动亮度状态未知")
    }
    override fun execute(plan:SystemControlPlan,token:RunToken):Any {
        token.check()
        when(plan.provider) {
            SystemControls.BRIGHTNESS -> {
                // Resolve every required call before the first possible write, including auto mode.
                port.prepareBrightness(plan.text("operation")!="SET",true)
                val target=when(plan.text("operation")) {"SET"->plan.number("value");"INCREASE"->port.brightness()+plan.number("value");else->port.brightness()-plan.number("value")}.coerceIn(0.0,100.0)
                token.check()
                if(plan.text("auto")=="DISABLE")port.setting(Settings.System.SCREEN_BRIGHTNESS_MODE,Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                token.check();port.brightness(target)
            }
            SystemControls.AUTO -> {
                val target=plan.target(::auto)
                token.check();port.setting(Settings.System.SCREEN_BRIGHTNESS_MODE,if(target)Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC else Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            }
            SystemControls.TIMEOUT -> port.setting(Settings.System.SCREEN_OFF_TIMEOUT,Math.multiplyExact(plan.int("seconds"),1000))
            else -> error("未知显示动作")
        }
        return mapOf("status" to "SUBMITTED")
    }
    override fun read(plan:SystemControlPlan,token:RunToken):Any {token.check();return when(plan.provider) {
        SystemControls.BRIGHTNESS_MATCH->{port.prepareBrightness(true,false);token.check();port.brightness()}
        SystemControls.AUTO_MATCH->auto()
        SystemControls.TIMEOUT_MATCH->port.setting(Settings.System.SCREEN_OFF_TIMEOUT).also {if(it<0)throw CapabilityUnavailable("自动息屏时间不可用")}.toDouble()/1000
        else->error("未知显示条件")
    }}
    override fun matches(plan:SystemControlPlan,value:Any)=when(plan.provider) {
        SystemControls.AUTO_MATCH->plan.state(value as Boolean)
        SystemControls.TIMEOUT_MATCH->plan.compare(value as Double,plan.number("seconds"))
        else->plan.compare(value as Double)
    }
    override fun sampleKey(plan:SystemControlPlan)=plan.provider
    override fun close()=port.close()
}
