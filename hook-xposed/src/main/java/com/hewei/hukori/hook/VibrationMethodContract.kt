package com.hewei.hukori.hook

/** Resolve exact layouts before submission. A failed call is never retried using another layout. */
internal object VibrationMethodContract {
    fun attributes(builder: Class<*>, audioType: Class<*>, audio: Any, effectType: Class<*>, result: Class<*>): (Any) -> Any {
        val build = builder.getMethod("build").also { check(it.returnType == result) }
        val simple = try { builder.getConstructor(audioType) } catch(_: NoSuchMethodException) { null }
        if(simple != null) {
            val value = requireNotNull(build.invoke(simple.newInstance(audio)))
            return { value }
        }
        // Android 11/12 apply effect-dependent haptic heuristics in this constructor.
        val withEffect = builder.getConstructor(audioType, effectType)
        return { effect -> requireNotNull(build.invoke(withEffect.newInstance(audio, effect))) }
    }

    fun legacy(target: HukoriCallTarget, effect: Class<*>, token: Class<*>, audioType: Class<*>, audio: Any,
        vibrationType: Class<*>?, attributes: () -> ((Any) -> Any), uid: Int, packageName: String, usage: Int): (Any, Any) -> Unit {
        if(vibrationType != null) target.optional("vibrate", Void.TYPE, Integer.TYPE, String::class.java, effect,
            vibrationType, String::class.java, token)?.let { call ->
            val make = attributes()
            return { value, owner -> call.invokeWithArguments(uid, packageName, value, make(value), "Hukori", owner); Unit }
        }
        target.optional("vibrate", Void.TYPE, Integer.TYPE, String::class.java, effect, audioType, String::class.java, token)?.let { call ->
            return { value, owner -> call.invokeWithArguments(uid, packageName, value, audio, "Hukori", owner); Unit }
        }
        target.optional("vibrate", Void.TYPE, Integer.TYPE, String::class.java, effect, Integer.TYPE, String::class.java, token)?.let { call ->
            return { value, owner -> call.invokeWithArguments(uid, packageName, value, usage, "Hukori", owner); Unit }
        }
        val call = target.required("vibrate", Void.TYPE, Integer.TYPE, String::class.java, effect, Integer.TYPE, token)
        return { value, owner -> call.invokeWithArguments(uid, packageName, value, usage, owner); Unit }
    }
}
