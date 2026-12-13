@file:Suppress("DEPRECATION", "MissingPermission")
package com.hewei.hukori.hook

import android.content.Context
import android.media.AudioManager
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlin.math.roundToInt

private class HukoriAndroidAudio(private val context:Context,private val access:SystemControlAccess) {
    private val vibrator by lazy { context.getSystemService(android.os.Vibrator::class.java) }
    private val serviceHolder=lazy { access.optionalService("audio","android.media.IAudioService") }
    private val audio by lazy { context.getSystemService(AudioManager::class.java) ?: throw CapabilityUnavailable("音频服务不可用") }
    private val policy by lazy {HukoriAudioPolicy(AudioManager::class.java)}
    val methods=HukoriAudioMethods({serviceHolder.value?.let { HukoriCallTarget(it.api,it.type) }},
        {serviceHolder.value;HukoriCallTarget(audio,AudioManager::class.java)},context.hukoriOpPackageName,{
            HukoriMethodContracts.optional(Context::class.java,"getAttributionTag",String::class.java)?.let { HukoriMethodContracts.invoke(it,context) as String? }
        },{policy.retainManager(it)})
    val valid get()=!serviceHolder.isInitialized() || serviceHolder.value?.valid!=false
    fun hasVibrator()=vibrator?.hasVibrator()==true
    fun close() {if(serviceHolder.isInitialized())serviceHolder.value?.close()}
}

internal class AudioControls(private val methods:HukoriAudioMethods,private val hasVibrator:()->Boolean,
    private val isValid:()->Boolean={true},private val dispose:()->Unit={}) : SystemControlBinding {
    constructor(context:Context,access:SystemControlAccess):this(HukoriAndroidAudio(context,access))
    private constructor(platform:HukoriAndroidAudio):this(platform.methods,platform::hasVibrator,{platform.valid},platform::close)
    override val valid get()=isValid()
    private fun stream(plan:SystemControlPlan)=when(plan.text("stream")) {
        "MUSIC"->AudioManager.STREAM_MUSIC;"RING"->AudioManager.STREAM_RING;"NOTIFICATION"->AudioManager.STREAM_NOTIFICATION
        "ALARM"->AudioManager.STREAM_ALARM;"VOICE_CALL"->AudioManager.STREAM_VOICE_CALL;"SYSTEM"->AudioManager.STREAM_SYSTEM;else->error("未知音频流")
    }
    private fun range(stream:Int):IntRange {
        val min=methods.minimum?.readInteger(stream) ?: 0
        val max=methods.maximum.readInteger(stream)
        if(min<0 || max<min)throw CapabilityUnavailable("音量范围未知")
        return min..max
    }
    private fun ringer(mode:String)=when(mode) {"NORMAL"->AudioManager.RINGER_MODE_NORMAL;"VIBRATE"->AudioManager.RINGER_MODE_VIBRATE;"SILENT"->AudioManager.RINGER_MODE_SILENT;else->error("未知铃声模式")}
    override fun execute(plan:SystemControlPlan,token:RunToken):Any {
        token.check();val flags=if(plan.text("showUi")=="SHOW")AudioManager.FLAG_SHOW_UI else 0
        when {
            plan.provider==SystemControls.RINGER -> {
                val set=methods.setRinger
                val target=if(plan.text("mode")=="CYCLE")ControlCycles.ringer(methods.ringer.integer(),hasVibrator()) else ringer(plan.text("mode"))
                token.check();set(target)
            }
            plan.provider==SystemControls.ADJUST && plan.text("stream")=="FOLLOW_SYSTEM" -> {
                val call=methods.followSystem
                repeat(plan.int("steps")) {token.check();call.integers(if(plan.text("direction")=="INCREASE")AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,flags)}
            }
            else -> {
                val stream=stream(plan)
                when(plan.provider) {
                    SystemControls.VOLUME -> {
                        val set=methods.set
                        val bounds=range(stream)
                        val target=if(plan.text("unit")=="INDEX")plan.int("value").coerceIn(bounds) else (bounds.first+(bounds.last-bounds.first)*plan.number("value")/100).roundToInt()
                        token.check();set.integers(stream,target,flags)
                    }
                    SystemControls.ADJUST -> {
                        val call=methods.adjust
                        repeat(plan.int("steps")) {token.check();call.integers(stream,if(plan.text("direction")=="INCREASE")AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,flags)}
                    }
                    SystemControls.MUTE -> {
                        val call=methods.adjust
                        val direction=when(plan.text("operation")) {"ENABLE"->AudioManager.ADJUST_MUTE;"DISABLE"->AudioManager.ADJUST_UNMUTE;else->AudioManager.ADJUST_TOGGLE_MUTE}
                        token.check();call.integers(stream,direction,flags)
                    }
                    else -> error("未知音频动作")
                }
            }
        }
        return mapOf("status" to "SUBMITTED")
    }
    override fun read(plan:SystemControlPlan,token:RunToken):Any {token.check();return when(plan.provider) {
        SystemControls.RINGER_MATCH->methods.ringer.integer().also {if(it !in 0..2)throw CapabilityUnavailable("铃声模式未知")}
        SystemControls.MUTE_MATCH->methods.muted.truth(stream(plan))
        SystemControls.VOLUME_MATCH->{val stream=stream(plan);val bounds=range(stream);val current=methods.current.readInteger(stream)
            if(current !in bounds)throw CapabilityUnavailable("音量值未知")
            listOf(current,bounds.first,bounds.last)
        }
        else->error("未知音频条件")
    }}
    override fun matches(plan:SystemControlPlan,value:Any):Boolean=when(plan.provider) {
        SystemControls.RINGER_MATCH->value==ringer(plan.text("mode"))
        SystemControls.MUTE_MATCH->plan.state(value as Boolean)
        else->{@Suppress("UNCHECKED_CAST") val sample=value as List<Int>
            val actual=if(plan.text("unit")=="INDEX")sample[0].toDouble() else if(sample[2]==sample[1])0.0 else (sample[0]-sample[1])*100.0/(sample[2]-sample[1])
            plan.compare(actual)
        }
    }
    override fun sampleKey(plan:SystemControlPlan)=plan.provider to plan.text("stream")
    override fun close()=dispose()
}
