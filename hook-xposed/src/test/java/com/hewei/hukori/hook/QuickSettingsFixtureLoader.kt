package com.hewei.hukori.hook

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type

/** Per-test exact Android/SystemUI member fixtures; no platform state or classloader is mutated. */
internal class QuickSettingsFixtureLoader : ClassLoader(QuickSettingsFixtureLoader::class.java.classLoader) {
    fun define(name: String, fields: Map<String, String>, getters: Map<String, String> = emptyMap(),
        methods: Map<String, MethodVisitor.(String) -> Unit> = emptyMap(),
        staticFields: Set<String> = setOf("INSTANCE"), staticMethods: Set<String> = setOf("of"),
        superName: String = "java/lang/Object", interfaces: List<String> = emptyList()): Class<*> {
        val owner = name.replace('.', '/'); val w = ClassWriter(ClassWriter.COMPUTE_MAXS)
        w.visit(V17, ACC_PUBLIC, owner, null, superName, interfaces.toTypedArray())
        fields.forEach { (n, t) -> w.visitField(ACC_PUBLIC or if (n in staticFields) ACC_STATIC else 0, n, t, null, null).visitEnd() }
        w.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode(); visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, superName, "<init>", "()V", false)
            visitInsn(RETURN); visitMaxs(0, 0); visitEnd()
        }
        getters.forEach { (signature, field) ->
            val n = signature.substringBefore('('); val desc = signature.substring(n.length)
            w.visitMethod(ACC_PUBLIC, n, desc, null, null).apply {
                visitCode(); visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, field, fields.getValue(field))
                visitInsn(Type.getReturnType(desc).getOpcode(IRETURN)); visitMaxs(0, 0); visitEnd()
            }
        }
        methods.forEach { (signature, body) ->
            val n = signature.substringBefore('('); val desc = signature.substring(n.length)
            w.visitMethod(ACC_PUBLIC or if (n in staticMethods) ACC_STATIC else 0, n, desc, null, null).apply {
                visitCode(); body(owner); visitMaxs(0, 0); visitEnd()
            }
        }
        w.visitEnd(); val bytes = w.toByteArray(); return defineClass(name, bytes, 0, bytes.size)
    }
}
