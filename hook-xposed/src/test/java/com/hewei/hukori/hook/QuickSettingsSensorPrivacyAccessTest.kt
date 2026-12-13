package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.Opcodes.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class QuickSettingsSensorPrivacyAccessTest {
    private class World {
        val loader = QuickSettingsFixtureLoader()
        private val controllerName = "com.android.server.sensorprivacy.SensorPrivacyStateController"
        private val stateName = "com.android.server.sensorprivacy.SensorState"
        private val serviceName = "com.android.server.sensorprivacy.SensorPrivacyService\$SensorPrivacyServiceImpl"
        private fun desc(name: String) = "L${name.replace('.', '/')};"
        val service: Any
        val controller: Any
        val enabled: Any
        val disabled: Any
        var currentService: Any? = null
        val lock = Any()
        var read: (Int, Int, Int) -> Any? = { _, _, _ -> disabled }
        var atomic: (Runnable) -> Unit = { synchronized(lock) { it.run() } }
        val queries = ArrayList<Triple<Int, Int, Int>>()
        val reader: QuickSettingsSensorPrivacyAccess
        init {
            val constants = loader.define("android.hardware.SensorPrivacyManager", mapOf("TOGGLE_TYPE_SOFTWARE" to "I", "TOGGLE_TYPE_HARDWARE" to "I"),
                staticFields = setOf("TOGGLE_TYPE_SOFTWARE", "TOGGLE_TYPE_HARDWARE"))
            constants.getField("TOGGLE_TYPE_SOFTWARE").setInt(null, 1); constants.getField("TOGGLE_TYPE_HARDWARE").setInt(null, 2)
            val sensors = loader.define("android.hardware.SensorPrivacyManager\$Sensors", mapOf("MICROPHONE" to "I", "CAMERA" to "I"), staticFields = setOf("MICROPHONE", "CAMERA"))
            sensors.getField("MICROPHONE").setInt(null, 1); sensors.getField("CAMERA").setInt(null, 2)
            loader.define(stateName, mapOf("enabled" to "Z"), mapOf("isEnabled()Z" to "enabled"))
            loader.define(controllerName, mapOf("read" to "Lkotlin/jvm/functions/Function3;", "atomic" to "Lkotlin/jvm/functions/Function1;"),
                methods = mapOf("getState(III)${desc(stateName)}" to { owner ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "read", "Lkotlin/jvm/functions/Function3;")
                    for (index in 1..3) { visitVarInsn(ILOAD, index); visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false) }
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function3", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, stateName.replace('.', '/')); visitInsn(ARETURN)
                }, "atomic(Ljava/lang/Runnable;)V" to { owner ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "atomic", "Lkotlin/jvm/functions/Function1;"); visitVarInsn(ALOAD, 1)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true); visitInsn(POP); visitInsn(RETURN)
                }))
            loader.define(serviceName, mapOf("mSensorPrivacyStateController" to desc(controllerName)))
            enabled = instance(stateName); put(enabled, "enabled", true); disabled = instance(stateName)
            controller = instance(controllerName)
            put(controller, "read", { toggle: Int, user: Int, sensor: Int ->
                assertTrue("both reads require the original atomic scope", Thread.holdsLock(lock))
                queries += Triple(toggle, user, sensor); read(toggle, user, sensor)
            })
            put(controller, "atomic", { work: Runnable -> atomic(work) })
            service = instance(serviceName); put(service, "mSensorPrivacyStateController", controller); currentService = service
            reader = QuickSettingsSensorPrivacyAccess(SystemBarMembers(loader)) {
                assertFalse("service lookup cannot happen under the original state lock", Thread.holdsLock(lock)); currentService
            }
        }
        fun instance(name: String): Any = loader.loadClass(name).getConstructor().newInstance()
        fun put(target: Any, field: String, value: Any?) = target.javaClass.getField(field).set(target, value)
    }
    @Test fun softwareAndHardwareAreBothReadForTheCapturedUserAndSensorUnderOneAtomicScope() {
        val w = World()
        for (user in listOf(0, 10)) for (sensor in listOf(1, 2)) for (software in listOf(false, true)) for (hardware in listOf(false, true)) {
            w.queries.clear()
            w.read = { type, _, _ -> if (if (type == 1) software else hardware) w.enabled else w.disabled }
            assertEquals(software || hardware, w.reader.read(user, sensor))
            assertEquals(listOf(Triple(1, user, sensor), Triple(2, user, sensor)), w.queries)
        }
    }
    @Test fun invalidIdentityAndMissingStateNeverBecomeUnblocked() {
        val w = World()
        assertThrows(IllegalArgumentException::class.java) { w.reader.read(-1, 1) }
        assertThrows(IllegalArgumentException::class.java) { w.reader.read(10, 3) }; assertTrue(w.queries.isEmpty())
        w.currentService = null; assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, 1) }
        w.currentService = w.service; w.put(w.service, "mSensorPrivacyStateController", null)
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, 1) }; assertTrue(w.queries.isEmpty())
        w.put(w.service, "mSensorPrivacyStateController", w.controller); w.read = { _, _, _ -> null }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, 1) }
        w.atomic = {}; assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, 1) }
    }
    @Test fun originalExceptionAndChangedServiceOrControllerCannotPublish() {
        val w = World(); val failure = IllegalStateException("original state failed")
        w.read = { _, _, _ -> throw failure }
        assertSame(failure, assertThrows(IllegalStateException::class.java) { w.reader.read(10, 1) })
        w.read = { _, _, _ -> w.currentService = Any(); w.disabled }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, 1) }
        w.currentService = w.service
        w.read = { _, _, _ -> w.put(w.service, "mSensorPrivacyStateController", null); w.disabled }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.read(10, 1) }
    }
    @Test fun concurrentStateUpdateCannotSplitTheTwoToggleReads() {
        val w = World(); val first = CountDownLatch(1); val updateAttempted = CountDownLatch(1); val allowReturn = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2); var hardware = false
        w.read = { type, _, _ ->
            if (type == 1) { first.countDown(); check(updateAttempted.await(5, TimeUnit.SECONDS)); check(allowReturn.await(5, TimeUnit.SECONDS)); w.disabled }
            else if (hardware) w.enabled else w.disabled
        }
        try {
            val result = executor.submit<Boolean> { w.reader.read(10, 1) }
            assertTrue(first.await(5, TimeUnit.SECONDS))
            val update = executor.submit { updateAttempted.countDown(); synchronized(w.lock) { hardware = true } }
            assertTrue(updateAttempted.await(5, TimeUnit.SECONDS)); assertFalse(update.isDone)
            allowReturn.countDown(); assertFalse(result.get(5, TimeUnit.SECONDS)); update.get(5, TimeUnit.SECONDS)
            assertTrue(w.reader.read(10, 1))
        } finally { allowReturn.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)) }
    }
}
