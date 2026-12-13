package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.*
import org.objectweb.asm.Opcodes.*
import java.io.File

class TimeAlarmContractsTest {
    @Test fun actualSystemIdentityIsRequiredIndependentlyOfSampleVersions() {
        TimeAlarmContracts.validate(1000,1000,"android")
        assertThrows(IllegalArgumentException::class.java) { TimeAlarmContracts.validate(10123,1000,"android") }
        assertThrows(IllegalArgumentException::class.java) { TimeAlarmContracts.validate(1000,10123,"android") }
        assertThrows(IllegalArgumentException::class.java) { TimeAlarmContracts.validate(1000,1000,"com.hewei.hukori") }
    }

    @Test fun listenerLayoutWithoutPermissionQueryUsesLegacyClockRegistration() {
        val fixture = Fixture(query = Query.ABSENT, flags = false)
        val prepared = fixture.prepare()
        assertFalse(prepared.hasPermissionQuery)
        prepared.checkPermission(fixture.instance("android.app.AlarmManager"))
        fixture.register(prepared)
        assertNull(prepared.receiverFlags)
        assertEquals(1, fixture.counter("registered"))
        assertEquals(0, fixture.counter("lastFlags"))
        prepared.unregisterClock(fixture.context, fixture.receiver)
        assertEquals(1, fixture.counter("unregistered"))
    }

    @Test fun presentPermissionQueryPreservesAllowedDeniedAndExceptionResults() {
        for (query in listOf(Query.ALLOWED, Query.DENIED, Query.THROWS)) {
            val fixture = Fixture(query = query)
            val prepared = fixture.prepare()
            assertTrue(prepared.hasPermissionQuery)
            val alarms = fixture.instance("android.app.AlarmManager")
            when (query) {
                Query.ALLOWED -> prepared.checkPermission(alarms)
                Query.DENIED -> assertEquals("系统环境未允许准确闹钟",
                    assertThrows(IllegalStateException::class.java) { prepared.checkPermission(alarms) }.message)
                Query.THROWS -> assertEquals("permission probe failed",
                    assertThrows(SecurityException::class.java) { prepared.checkPermission(alarms) }.message)
                else -> error("unexpected fixture")
            }
        }
    }

    @Test fun malformedOptionalOrRequiredMethodsAreNotTreatedAsAbsent() {
        for (query in listOf(Query.WRONG_RETURN, Query.STATIC)) {
            assertThrows(IllegalStateException::class.java) { Fixture(query = query).prepare() }
        }
        assertThrows(NoSuchMethodException::class.java) { Fixture(missingCancel = true).prepare() }
        assertThrows(IllegalStateException::class.java) { Fixture(wrongSetReturn = true).prepare() }
        assertThrows(IllegalStateException::class.java) { Fixture(staticSet = true).prepare() }
    }

    @Test fun contextBindingUsesInheritedConcreteMethodsAndActualFlag() {
        val fixture = Fixture()
        val prepared = fixture.prepare()
        assertEquals(4, prepared.receiverFlags)
        fixture.register(prepared)
        assertEquals(4, fixture.counter("lastFlags"))
        assertEquals(1, fixture.counter("registered"))
        prepared.unregisterClock(fixture.context, fixture.receiver)
        assertEquals(1, fixture.counter("unregistered"))
    }

    @Test fun incompleteFlaggedContractSelectsLegacyBeforeRegistration() {
        val fixture = Fixture(flaggedMethod = false)
        val prepared = fixture.prepare()
        assertNull(prepared.receiverFlags)
        fixture.register(prepared)
        assertEquals(1, fixture.counter("registered"))
        assertEquals(0, fixture.counter("lastFlags"))
    }

    @Test fun brokenClockContractOrForeignLoadingFailsBeforeRegistering() {
        assertThrows(NoSuchMethodException::class.java) { Fixture(missingUnregister = true).prepare() }
        assertThrows(IllegalStateException::class.java) { Fixture(wrongClockReturn = true).prepare() }
        assertThrows(IllegalStateException::class.java) { Fixture(wrongFlagType = true).prepare() }
        val fixture = Fixture()
        assertThrows(IllegalStateException::class.java) {
            TimeAlarmContracts.prepare(fixture.loader, null, fixture.context.javaClass)
        }
        assertThrows(IllegalStateException::class.java) {
            TimeAlarmContracts.prepare(fixture.loader, fixture.loader, Any::class.java)
        }
        assertEquals(0, fixture.counter("registered"))
    }

    @Test fun failedRegistrationNeverRetriesAnotherOverloadAndStillAllowsCleanup() {
        val fixture = Fixture(registrationThrows = true)
        val prepared = fixture.prepare()
        assertEquals("registration failed", assertThrows(SecurityException::class.java) { fixture.register(prepared) }.message)
        assertEquals(1, fixture.counter("registered"))
        assertEquals(4, fixture.counter("lastFlags"))
        prepared.unregisterClock(fixture.context, fixture.receiver)
        assertEquals(1, fixture.counter("unregistered"))
    }

    @Test fun absentReceiverResultKeepsItsOriginalExceptionForOwnedCleanup() {
        val fixture = Fixture(unregisterThrows = true)
        assertEquals("Receiver not registered", assertThrows(IllegalArgumentException::class.java) {
            fixture.prepare().unregisterClock(fixture.context, fixture.receiver)
        }.message)
    }

    @Test fun platformBindingHasNoDirectLinkToOptionalApiOrSdkAdmission() {
        val forbidden = mutableListOf<String>()
        for (name in listOf("TimeAlarmContracts", "TimeAlarmContracts\$Prepared", "AndroidTimeSession")) {
            val path = "com/hewei/hukori/hook/$name.class"
            javaClass.classLoader!!.getResourceAsStream(path)!!.use { source ->
                ClassReader(source).accept(object : ClassVisitor(ASM9) {
                    override fun visitMethod(access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor =
                        object : MethodVisitor(ASM9) {
                            override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                                if (owner == "android/os/Build\$VERSION" && name == "SDK_INT") forbidden += "$owner#$name"
                            }
                            override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                                if (owner == "android/app/AlarmManager" && name == "canScheduleExactAlarms") forbidden += "$owner#$name"
                            }
                        }
                }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            }
        }
        assertEquals(emptyList<String>(), forbidden)
    }
    @Test fun exportExactProductionContractsForSampleVerification() {
        fun SystemMethodDescriptor.json()=buildJsonObject {
            put("owner",owner);put("name",name);put("result",result)
            put("parameters",JsonArray(parameters.map(::JsonPrimitive)))
        }
        val value=buildJsonObject {
            put("formatVersion",2)
            put("methods",JsonArray(TimeAlarmContracts.methods.map {it.json()}))
            put("optionalMethods",JsonArray(listOf(TimeAlarmContracts.exactPermission.json())))
            put("clock",buildJsonObject {
                put("legacy",TimeAlarmContracts.clockRegister.json())
                put("flagged",TimeAlarmContracts.clockRegisterWithFlags.json())
                put("unregister",TimeAlarmContracts.clockUnregister.json())
                put("notExportedField",TimeAlarmContracts.notExportedField)
            })
            put("binderSet",TimeAlarmContracts.binderSet.json())
            put("actions",JsonArray(TimeAlarmContracts.actions.map(::JsonPrimitive)))
            put("providers",JsonArray(com.hewei.hukori.model.TimeTriggers.ids.map(::JsonPrimitive)))
        }
        File("build/reports/time-alarm-contracts.json").apply {requireNotNull(parentFile).mkdirs();writeText(value.toString())}
    }

    private enum class Query { ABSENT, ALLOWED, DENIED, THROWS, WRONG_RETURN, STATIC }

    /** Independent framework layouts; no Android process, service, SDK download or emulator. */
    private class Fixture(
        query: Query = Query.ALLOWED, flags: Boolean = true, flaggedMethod: Boolean = true,
        missingCancel: Boolean = false, wrongSetReturn: Boolean = false, staticSet: Boolean = false,
        missingUnregister: Boolean = false, wrongClockReturn: Boolean = false, wrongFlagType: Boolean = false,
        registrationThrows: Boolean = false, unregisterThrows: Boolean = false,
    ) {
        private val definitions = linkedMapOf<String, ByteArray>()
        private val concrete = "com/hewei/hukori/timefixture/SystemContext"
        private val leaf = "com/hewei/hukori/timefixture/InheritedContext"
        val loader: ClassLoader
        val context: Any
        val receiver: Any
        init {
            for (type in listOf("android/content/BroadcastReceiver", "android/content/IntentFilter", "android/content/Intent", "android/os/Handler", "android/app/AlarmManager\$OnAlarmListener")) {
                define(type)
            }
            define("android/app/AlarmManager") {
                method("setExact", "(IJLjava/lang/String;Landroid/app/AlarmManager\$OnAlarmListener;Landroid/os/Handler;)" + if (wrongSetReturn) "I" else "V",
                    ACC_PUBLIC or if (staticSet) ACC_STATIC else 0) {
                    if (wrongSetReturn) { visitInsn(ICONST_0); visitInsn(IRETURN) } else visitInsn(RETURN)
                }
                if (!missingCancel) method("cancel", "(Landroid/app/AlarmManager\$OnAlarmListener;)V") { visitInsn(RETURN) }
                if (query != Query.ABSENT) method("canScheduleExactAlarms", if (query == Query.WRONG_RETURN) "()I" else "()Z",
                    ACC_PUBLIC or if (query == Query.STATIC) ACC_STATIC else 0) {
                    if (query == Query.THROWS) fail("java/lang/SecurityException", "permission probe failed")
                    else { visitInsn(if (query == Query.DENIED) ICONST_0 else ICONST_1); visitInsn(IRETURN) }
                }
            }
            define("android/content/Context", access = ACC_PUBLIC or ACC_ABSTRACT) {
                if (flags) {
                    if (wrongFlagType) visitField(ACC_PUBLIC or ACC_STATIC or ACC_FINAL, "RECEIVER_NOT_EXPORTED", "J", null, 4L).visitEnd()
                    else visitField(ACC_PUBLIC or ACC_STATIC or ACC_FINAL, "RECEIVER_NOT_EXPORTED", "I", null, 4).visitEnd()
                }
            }
            define(concrete, "android/content/Context") {
                for (name in listOf("registered", "unregistered", "lastFlags")) visitField(ACC_PUBLIC or ACC_STATIC, name, "I", null, null).visitEnd()
                val parameters = "Landroid/content/BroadcastReceiver;Landroid/content/IntentFilter;Ljava/lang/String;Landroid/os/Handler;"
                fun ClassWriter.register(flagged: Boolean) {
                    method("registerReceiver", "($parameters${if (flagged) "I" else ""})" + if (wrongClockReturn) "I" else "Landroid/content/Intent;") {
                        increment("registered")
                        if (flagged) visitVarInsn(ILOAD, 5) else visitInsn(ICONST_0)
                        visitFieldInsn(PUTSTATIC, concrete, "lastFlags", "I")
                        if (registrationThrows) fail("java/lang/SecurityException", "registration failed")
                        else if (wrongClockReturn) { visitInsn(ICONST_0); visitInsn(IRETURN) }
                        else { visitInsn(ACONST_NULL); visitInsn(ARETURN) }
                    }
                }
                register(false)
                if (flaggedMethod) register(true)
                if (!missingUnregister) method("unregisterReceiver", "(Landroid/content/BroadcastReceiver;)V") {
                    increment("unregistered")
                    if (unregisterThrows) fail("java/lang/IllegalArgumentException", "Receiver not registered") else visitInsn(RETURN)
                }
            }
            define(leaf, concrete)
            loader = object : ClassLoader(TimeAlarmContractsTest::class.java.classLoader) {
                // This fixture is serial; Android's test API surface omits getClassLoadingLock.
                override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
                    val bytes = definitions[name]
                    val result = findLoadedClass(name) ?: if (bytes == null) super.loadClass(name, false) else defineClass(name, bytes, 0, bytes.size)
                    if (resolve) resolveClass(result)
                    result
                }
            }
            context = instance(leaf.replace('/', '.'))
            receiver = instance("android.content.BroadcastReceiver")
        }
        fun prepare() = TimeAlarmContracts.prepare(loader, loader, context.javaClass)
        fun instance(name: String): Any = loader.loadClass(name).getConstructor().newInstance()
        fun register(prepared: TimeAlarmContracts.Prepared) = prepared.registerClock(context, receiver,
            instance("android.content.IntentFilter"), instance("android.os.Handler"))
        fun counter(name: String) = context.javaClass.getField(name).getInt(null)
        private fun define(name: String, parent: String = "java/lang/Object", access: Int = ACC_PUBLIC, body: ClassWriter.() -> Unit = {}) {
            val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
            writer.visit(V1_8, access or ACC_SUPER, name, null, parent, null)
            writer.method("<init>", "()V") {
                visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, parent, "<init>", "()V", false); visitInsn(RETURN)
            }
            writer.body(); writer.visitEnd(); definitions[name.replace('/', '.')] = writer.toByteArray()
        }
        private fun ClassWriter.method(name: String, descriptor: String, access: Int = ACC_PUBLIC, body: MethodVisitor.() -> Unit) {
            visitMethod(access, name, descriptor, null, null).apply { visitCode(); body(); visitMaxs(0, 0); visitEnd() }
        }
        private fun MethodVisitor.increment(name: String) {
            visitFieldInsn(GETSTATIC, concrete, name, "I"); visitInsn(ICONST_1); visitInsn(IADD); visitFieldInsn(PUTSTATIC, concrete, name, "I")
        }
        private fun MethodVisitor.fail(type: String, message: String) {
            visitTypeInsn(NEW, type); visitInsn(DUP); visitLdcInsn(message)
            visitMethodInsn(INVOKESPECIAL, type, "<init>", "(Ljava/lang/String;)V", false); visitInsn(ATHROW)
        }
    }
}
