package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class VibrationMethodContractTest {
    class Audio
    class Effect
    class Token
    class Attributes(val audio: Audio, val effect: Effect?)
    class WithEffect(private val audio: Audio, private val effect: Effect) { fun build() = Attributes(audio, effect) }
    class WithoutEffect(private val audio: Audio) { fun build() = Attributes(audio, null) }
    open class Record {
        var calls = 0
        var values: List<Any?> = emptyList()
        fun record(vararg args: Any?) { calls++; values = args.toList() }
    }
    class Original : Record() { fun vibrate(uid: Int, pkg: String, effect: Effect, usage: Int, token: Token) = record(uid, pkg, effect, usage, token) }
    class WithReason : Record() { fun vibrate(uid: Int, pkg: String, effect: Effect, usage: Int, reason: String, token: Token) = record(uid, pkg, effect, usage, reason, token) }
    class WithAudio : Record() { fun vibrate(uid: Int, pkg: String, effect: Effect, audio: Audio, reason: String, token: Token) = record(uid, pkg, effect, audio, reason, token) }
    class WithVibration : Record() { fun vibrate(uid: Int, pkg: String, effect: Effect, attributes: Attributes, reason: String, token: Token) = record(uid, pkg, effect, attributes, reason, token) }
    class Failed : Record() {
        fun vibrate(uid: Int, pkg: String, effect: Effect, audio: Audio, reason: String, token: Token) { record(uid, pkg, effect, audio, reason, token); error("reply lost") }
        fun vibrate(uid: Int, pkg: String, effect: Effect, usage: Int, token: Token) { error("must not fall back") }
    }
    private val audio = Audio()
    private fun attributes(builder: Class<*>) = VibrationMethodContract.attributes(builder, Audio::class.java, audio, Effect::class.java, Attributes::class.java)
    private fun prepare(value: Record) = VibrationMethodContract.legacy(HukoriCallTarget(value, value.javaClass), Effect::class.java,
        Token::class.java, Audio::class.java, audio, Attributes::class.java, { attributes(WithEffect::class.java) }, 1000, "android", 13)

    @Test fun attributesKeepTheActualEffectOnOlderBuildersAndReuseIndependentAttributes() {
        val one = Effect(); val two = Effect(); val old = attributes(WithEffect::class.java)
        assertSame(one, (old(one) as Attributes).effect); assertSame(two, (old(two) as Attributes).effect)
        val modern = attributes(WithoutEffect::class.java)
        assertSame(modern(one), modern(two)); assertSame(audio, (modern(one) as Attributes).audio)
    }
    @Test fun allLegacyLayoutsPreserveOwnerIdentityAndArgumentsWithoutProbing() {
        val effect = Effect(); val token = Token()
        for(value in listOf(Original(), WithReason(), WithAudio(), WithVibration())) {
            val call = prepare(value); assertEquals(0, value.calls)
            call(effect, token)
            assertEquals(1, value.calls); assertEquals(1000, value.values[0]); assertEquals("android", value.values[1])
            assertSame(effect, value.values[2]); assertSame(token, value.values.last())
            when(value) {
                is WithAudio -> assertSame(audio, value.values[3])
                is WithVibration -> { val attrs = value.values[3] as Attributes; assertSame(audio, attrs.audio); assertSame(effect, attrs.effect) }
                else -> assertEquals(13, value.values[3])
            }
            if(value !is Original) assertEquals("Hukori", value.values[4])
        }
    }
    @Test fun unknownSubmissionNeverFallsBackToAnotherSignature() {
        val value = Failed(); val call = prepare(value)
        assertThrows(IllegalStateException::class.java) { call(Effect(), Token()) }
        assertEquals(1, value.calls)
    }
}
