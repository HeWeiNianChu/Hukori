package com.hewei.hukori.hook

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type

/** Actual retained DEX declarations, with inert JVM bodies: preparation proof only. */
class QuickSettingsClickContractsTest {
    internal val source: JsonObject get() = requireNotNull(javaClass.classLoader)
        .getResourceAsStream("quick-settings-click-android16-declarations.json")!!.use {
            Json.parseToJsonElement(it.reader().readText()).jsonObject
        }
    internal class Loader(val source: JsonObject, val wrongState: Boolean = false, val omitted: String? = null, val hostCoroutines: Boolean = false) : ClassLoader(QuickSettingsClickContractsTest::class.java.classLoader) {
        private val classes = source.getValue("classes").jsonObject
        private val traits = source.getValue("traits").jsonObject
        private val parents = source.getValue("parents").jsonObject
        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
            findLoadedClass(name)?.let { return@synchronized it }
            val key = "L${name.replace('.', '/')};"
            if (name == "android.os.UserHandle") {
                val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
                writer.visit(V17, ACC_PUBLIC, "android/os/UserHandle", null, "java/lang/Object", null)
                writer.visitField(ACC_PUBLIC, "identifier", "I", null, null).visitEnd()
                writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
                    visitCode(); visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                    visitInsn(RETURN); visitMaxs(0, 0); visitEnd()
                }
                writer.visitMethod(ACC_PUBLIC, "getIdentifier", "()I", null, null).apply {
                    visitCode(); visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, "android/os/UserHandle", "identifier", "I")
                    visitInsn(IRETURN); visitMaxs(0, 0); visitEnd()
                }
                writer.visitEnd(); val bytes = writer.toByteArray()
                return@synchronized defineClass(name, bytes, 0, bytes.size)
            }
            if (name.startsWith("java.") || name.startsWith("kotlin.") || hostCoroutines && name.startsWith("kotlinx."))
                return@synchronized super.loadClass(name, resolve)
            if (key !in classes) {
                try { return@synchronized super.loadClass(name, resolve) } catch (missing: ClassNotFoundException) {
                    if (!name.startsWith("com.android.") && !name.startsWith("android.") && !name.startsWith("kotlinx.")) throw missing
                }
                // Non-target dependencies have no behavior. Target declarations below remain
                // exactly sample-backed; these placeholders cannot satisfy a missing method.
                val intf = traits.values.any { t -> t.jsonObject.getValue("interfaces").jsonArray.any { it.jsonPrimitive.content == key } }
                val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
                writer.visit(V17, ACC_PUBLIC or if (intf) ACC_INTERFACE or ACC_ABSTRACT else ACC_SUPER,
                    name.replace('.', '/'), null, "java/lang/Object", null)
                if (!intf) writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
                    visitCode(); visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                    visitInsn(RETURN); visitMaxs(0, 0); visitEnd()
                }
                writer.visitEnd(); val bytes = writer.toByteArray()
                return@synchronized defineClass(name, bytes, 0, bytes.size)
            }
            if (name == omitted) throw ClassNotFoundException(name)
            val owner = name.replace('.', '/')
            val trait = traits.getValue(key).jsonObject
            val intf = trait.getValue("access").jsonPrimitive.int and ACC_INTERFACE != 0
            val parent = if (intf) "java/lang/Object" else parents[key]?.jsonPrimitive?.contentOrNull
                ?.removePrefix("L")?.removeSuffix(";") ?: "java/lang/Object"
            val interfaces = trait.getValue("interfaces").jsonArray.map { it.jsonPrimitive.content.removePrefix("L").removeSuffix(";") }.toTypedArray()
            val access = ACC_PUBLIC or if (intf) ACC_INTERFACE or ACC_ABSTRACT else ACC_SUPER
            val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
            writer.visit(V17, access, owner, null, parent, interfaces)
            val members = trait.getValue("members").jsonObject
            classes.getValue(key).jsonArray.forEach { entry ->
                val signature = entry.jsonPrimitive.content
                val flags = members.getValue(signature).jsonPrimitive.int
                val static = flags and ACC_STATIC
                if ('(' !in signature) {
                    val field = signature.substringBefore(':')
                    val desc = if (wrongState && field == "state" && name.endsWith("QSTileViewModelImpl")) "Ljava/lang/Object;"
                        else signature.substringAfter(':')
                    writer.visitField(ACC_PUBLIC or static or if (intf) ACC_FINAL else 0, field, desc, null, null).visitEnd()
                } else if (!signature.startsWith("<clinit>")) {
                    val method = signature.substringBefore('('); val desc = signature.substringAfter(method)
                    val abstract = intf && static == 0
                    val visitor = writer.visitMethod(ACC_PUBLIC or static or if (abstract) ACC_ABSTRACT else 0, method, desc, null, null)
                    if (!abstract) {
                        visitor.visitCode()
                        if (method == "<init>") {
                            visitor.visitVarInsn(ALOAD, 0); visitor.visitMethodInsn(INVOKESPECIAL, parent, "<init>", "()V", false)
                        }
                        when (Type.getReturnType(desc).sort) {
                            Type.VOID -> visitor.visitInsn(RETURN)
                            Type.OBJECT, Type.ARRAY -> { visitor.visitInsn(ACONST_NULL); visitor.visitInsn(ARETURN) }
                            Type.LONG -> { visitor.visitInsn(LCONST_0); visitor.visitInsn(LRETURN) }
                            Type.FLOAT -> { visitor.visitInsn(FCONST_0); visitor.visitInsn(FRETURN) }
                            Type.DOUBLE -> { visitor.visitInsn(DCONST_0); visitor.visitInsn(DRETURN) }
                            else -> { visitor.visitInsn(ICONST_0); visitor.visitInsn(IRETURN) }
                        }
                        visitor.visitMaxs(0, 0)
                    }
                    visitor.visitEnd()
                }
            }
            // DEX constructor inlining can remove a base's constructor entirely. JVM inert
            // fixture subclasses still need a no-arg super constructor; this is fixture-only.
            if (!intf && classes.getValue(key).jsonArray.none { it.jsonPrimitive.content == "<init>()V" }) {
                writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
                    visitCode(); visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, parent, "<init>", "()V", false)
                    visitInsn(RETURN); visitMaxs(0, 0); visitEnd()
                }
            }
            writer.visitEnd(); val bytes = writer.toByteArray()
            defineClass(name, bytes, 0, bytes.size).also { if (resolve) resolveClass(it) }
        }
    }

    @Test fun allOriginalStagesPrepareAgainstActualR8DeclarationsAndVerifyTogether() {
        val source = source; val loader = Loader(source); var verified = 0
        val contracts = QuickSettingsClickContracts(SystemBarMembers(loader, { methods ->
            verified++
            assertEquals(11, methods.size)
            methods.values.forEach { method ->
                val owner = "L${method.declaringClass.name.replace('.', '/')};"
                val signature = method.name + Type.getMethodDescriptor(method)
                assertTrue(source.getValue("classes").jsonObject.getValue(owner).jsonArray.any { it.jsonPrimitive.content == signature })
                assertEquals("classes2.dex".takeIf { owner.startsWith("Lcom/android/") } ?: "classes3.dex",
                    source.getValue("sources").jsonObject.getValue(owner).jsonObject.getValue("dex").jsonPrimitive.content)
            }
            methods
        }))
        assertEquals(0, verified)
        assertEquals(11, contracts.verify().size); assertEquals(1, verified)
        assertEquals("kotlinx.coroutines.flow.SharedFlowImpl", contracts.inputs.type.name)
        assertEquals("kotlinx.coroutines.flow.ReadonlyStateFlow", contracts.state.type.name)
        assertEquals("kotlinx.coroutines.flow.internal.SubscriptionCountStateFlow", contracts.subscriptionCount.returnType.name)
        val click = contracts.newAction()
        assertSame(loader, click.javaClass.classLoader); assertTrue(contracts.action.isInstance(click))
    }

    @Test fun unknownFieldTypeIsRejectedBeforeAnyHookVerification() {
        var verified = false
        val members = SystemBarMembers(Loader(source, wrongState = true), { verified = true; it })
        val error = assertThrows(IllegalStateException::class.java) { QuickSettingsClickContracts(members) }
        assertTrue(error.message!!.contains("#state")); assertFalse(verified)
    }

    @Test fun missingPolicyStageDoesNotPublishPartialHookSet() {
        var verified = false
        val omitted = "com.android.systemui.qs.tiles.base.ui.viewmodel.QSTileViewModelImpl\$filterByPolicy\$lambda\$8\$\$inlined\$filter\$1\$2"
        val members = SystemBarMembers(Loader(source, omitted = omitted), { verified = true; it })
        assertThrows(ClassNotFoundException::class.java) { QuickSettingsClickContracts(members) }
        assertFalse(verified)
    }
}
