package com.hewei.hukori.hook

import android.content.Context
import android.media.AudioAttributes
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.VibrationEffect
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*

/** Every request owns its Binder token. Never cancel a Context's shared Vibrator token. */
internal class VibrationControls(private val context: Context, private val access: SystemControlAccess) : InteractionAction() {
    private data class Route(val service: SystemControlAccess.Service, val send: (VibrationEffect, IBinder) -> Unit, val cancel: (IBinder) -> Unit, val available: () -> Boolean)
    private val audio by lazy { AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build() }
    private fun attributes(type: Class<*>) = VibrationMethodContract.attributes(
        access.type("android.os.VibrationAttributes\$Builder"), AudioAttributes::class.java, audio, VibrationEffect::class.java, type)
    private var bound: Route? = null
    override val valid get() = bound?.service?.valid != false
    private fun prepare(): Route {
        bound?.let { return it }
        var manager: SystemControlAccess.Service? = null
        try { manager = access.optionalService("vibrator_manager", "android.os.IVibratorManagerService") } catch(_: CapabilityUnavailable) { /* old service registry */ }
        if(manager != null) {
            try {
                val target = HukoriCallTarget(manager.api, manager.type)
                val combined = access.type("android.os.CombinedVibration")
                val attributeType = access.type("android.os.VibrationAttributes")
                val makeAttributes = attributes(attributeType)
                val parallel = combined.getMethod("createParallel", VibrationEffect::class.java)
                val modern = target.optional("vibrate", Void.TYPE, Integer.TYPE, Integer.TYPE, String::class.java, combined, attributeType, String::class.java, IBinder::class.java)
                val legacy = if(modern == null) target.optional("vibrate", Void.TYPE, Integer.TYPE, String::class.java, combined, attributeType, String::class.java, IBinder::class.java) else null
                val cancel = target.optional("cancelVibrate", Void.TYPE, Integer.TYPE, IBinder::class.java)
                val ids = target.optional("getVibratorIds", IntArray::class.java)
                if((modern != null || legacy != null) && cancel != null && ids != null) {
                    val service = manager
                    return Route(service, { effect, token ->
                        val value = parallel.invoke(null, effect)
                        val attrs = makeAttributes(effect)
                        if(modern != null) modern.invokeWithArguments(Process.myUid(), 0, context.packageName, value, attrs, "Hukori", token)
                        else legacy!!.invokeWithArguments(Process.myUid(), context.packageName, value, attrs, "Hukori", token)
                    }, { cancel.invokeWithArguments(-1, it) }, { (ids.invokeWithArguments() as IntArray).isNotEmpty() }).also { bound = it }
                }
                manager.close()
            } catch(t: Throwable) { manager.close(); throw t }
        }
        val service = access.service("vibrator", "android.os.IVibratorService")
        try {
            val target = HukoriCallTarget(service.api, service.type)
            val attributeType = try { access.type("android.os.VibrationAttributes") } catch(_: ClassNotFoundException) { null }
            val send = VibrationMethodContract.legacy(target, VibrationEffect::class.java, IBinder::class.java,
                AudioAttributes::class.java, audio, attributeType, { attributes(requireNotNull(attributeType)) },
                Process.myUid(), context.packageName, AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            val cancel = target.required("cancelVibrate", Void.TYPE, IBinder::class.java)
            val has = target.required("hasVibrator", java.lang.Boolean.TYPE)
            return Route(service, { effect, token -> send(effect, token) }, { cancel.invokeWithArguments(it) }, { has.invokeWithArguments() as Boolean }).also { bound = it }
        } catch(t: Throwable) { service.close(); throw t }
    }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        val route = prepare()
        if(!route.available()) throw CapabilityUnavailable("设备没有可用振动器")
        val pattern = if(plan.text("mode") == "WAVEFORM") DeviceInteractions.waveform(plan.text("pattern")) else longArrayOf(0, plan.text("durationMs").toLong())
        val effect = VibrationEffect.createWaveform(pattern, -1)
        val owner = Binder(); token.check()
        try { route.send(effect, owner) } finally { if(token.cancelled) route.cancel(owner) }
        return mapOf("status" to "SUBMITTED", "durationMs" to pattern.sum())
    }
    override fun close() { bound?.service?.close(); bound = null }
}
