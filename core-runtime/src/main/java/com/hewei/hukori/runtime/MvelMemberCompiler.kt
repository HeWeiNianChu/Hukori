package com.hewei.hukori.runtime

import org.mvel2.asm.ClassWriter
import org.mvel2.asm.Opcodes.*
import org.mvel2.asm.Type
import org.mvel2.optimizers.HukoriMemberAccess
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Generated implementations operate on evaluated arguments; they never evaluate MVEL. */
interface HukoriMemberInvoker : HukoriMemberAccess.Invocation

internal class MvelMembers(private val loader: ClassLoader) : HukoriMemberAccess.Provider {
    private val observations = lazy { ConcurrentHashMap<Member, Boolean>() }
    private val observed by observations
    @Volatile private var collecting = true
    private val rejected by lazy { ConcurrentHashMap.newKeySet<Member>() }
    override fun method(method: Method): HukoriMemberAccess.Invocation? {
        observe(method)
        return null
    }
    override fun field(field: Field): HukoriMemberAccess.Read? {
        observe(field)
        return null
    }
    private fun observe(member:Member) {
        if (!collecting || observed.containsKey(member) || rejected.contains(member)) return
        if (eligible(member)) { if (observed.size < 64) observed[member] = true }
        else if (rejected.size < 64) rejected.add(member)
    }
    override fun invoke(method: Method, receiver: Any?, arguments: Array<Any?>): Any? {
        observe(method)
        return HukoriMemberAccess.reflectInvoke(method, receiver, arguments)
    }
    override fun get(field: Field, receiver: Any?): Any? {
        observe(field)
        return field.get(receiver)
    }
    fun hasCandidates() = observations.isInitialized() && observed.isNotEmpty()
    fun compile(): CompiledMembers? {
        val members = observed.keys.toList()
        if (members.isEmpty()) return null
        collecting = false
        val invokers = HashMap<Member,HukoriMemberInvoker>()
        var size = 0L
        // Hook target loaders do not necessarily see the module's invocation interface.
        val bridge = object:ClassLoader(loader) {
            override fun loadClass(name:String,resolve:Boolean):Class<*> {
                if (name == HukoriMemberInvoker::class.java.name) return HukoriMemberInvoker::class.java
                return try { super.loadClass(name,resolve) }
                    catch (_:ClassNotFoundException) { MvelMembers::class.java.classLoader!!.loadClass(name) }
            }
        }
        val generated = if (isAndroidRuntime()) com.hewei.hukori.runtime.rhino.InMemoryAndroidClassLoader(bridge)
            else org.mozilla.javascript.DefiningClassLoader(bridge)
        fun reachable(type:Class<*>):Boolean = type.isPrimitive || try {
            Class.forName(type.name,false,bridge) === type
        } catch (_:ClassNotFoundException) { false } catch (_:LinkageError) { false } catch (_:SecurityException) { false }
        for (member in members) {
            val signature = if (member is Method) member.parameterTypes.toList() + member.returnType else listOf((member as Field).type)
            if (!reachable(member.declaringClass) || !signature.all(::reachable)) continue
            val name = "com.hewei.hukori.generated.Member" + serial.incrementAndGet()
            val data = bytecode(name,member)
            size += data.size
            val cls = generated.defineClass(name,data)
            generated.linkClass(cls)
            invokers[member] = (if(member is Method) cls.getDeclaredConstructor(Method::class.java).newInstance(member)
                else cls.getDeclaredConstructor().newInstance()) as HukoriMemberInvoker
        }
        if (generated is com.hewei.hukori.runtime.rhino.BaseAndroidClassLoader) size += generated.generatedBytes
        return if(invokers.isEmpty()) null else CompiledMembers(invokers,size)
    }
    companion object {
        private val serial = AtomicLong()
        private val pureClasses = setOf(String::class.java,CharSequence::class.java,Comparable::class.java,Number::class.java,java.lang.Integer::class.java,java.lang.Long::class.java,
            java.lang.Double::class.java,java.lang.Float::class.java,java.lang.Boolean::class.java,
            java.lang.Short::class.java,java.lang.Byte::class.java,java.lang.Character::class.java,Math::class.java)
        private fun visible(type: Class<*>):Boolean = type.isPrimitive || type.isArray && visible(type.componentType!!) ||
            Modifier.isPublic(type.modifiers) && (type.enclosingClass == null || visible(type.enclosingClass))
        private fun eligible(member: Member): Boolean {
            if (!Modifier.isPublic(member.modifiers) || !visible(member.declaringClass)) return false
            return when(member) {
                is Field -> visible(member.type) && (member.declaringClass in pureClasses ||
                    member.declaringClass.classLoader !== String::class.java.classLoader)
                is Method -> member.declaringClass in pureClasses && !member.isVarArgs &&
                    member.name !in setOf("random","getInteger","getLong","getBoolean") &&
                    visible(member.returnType) && member.parameterTypes.all { visible(it) }
                else -> false
            }
        }
        private fun bytecode(name: String, member: Member): ByteArray {
            val writer = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
            val internal = name.replace('.','/')
            writer.visit(V1_8,ACC_PUBLIC or ACC_FINAL,internal,null,"java/lang/Object",
                if (member is Field) arrayOf(Type.getInternalName(HukoriMemberInvoker::class.java), Type.getInternalName(HukoriMemberAccess.Read::class.java))
                else arrayOf(Type.getInternalName(HukoriMemberInvoker::class.java)))
            if (member is Method) writer.visitField(ACC_PRIVATE or ACC_FINAL,"fallback","Ljava/lang/reflect/Method;",null,null).visitEnd()
            writer.visitMethod(ACC_PUBLIC,"<init>",if(member is Method)"(Ljava/lang/reflect/Method;)V" else "()V",null,null).apply {
                visitCode();visitVarInsn(ALOAD,0);visitMethodInsn(INVOKESPECIAL,"java/lang/Object","<init>","()V",false)
                if (member is Method) {
                    visitVarInsn(ALOAD,0);visitVarInsn(ALOAD,1)
                    visitFieldInsn(PUTFIELD,internal,"fallback","Ljava/lang/reflect/Method;")
                }
                visitInsn(RETURN);visitMaxs(0,0);visitEnd()
            }
            if (member is Field) {
                writer.visitMethod(ACC_PUBLIC,"get","(Ljava/lang/Object;)Ljava/lang/Object;",null,null).apply {
                    visitCode()
                    val owner=Type.getInternalName(member.declaringClass)
                    if (!Modifier.isStatic(member.modifiers)) {
                        // Check before reading so reflection's wrong-receiver exception type
                        // survives. Null still reaches GETFIELD and throws NullPointerException.
                        val access=org.mvel2.asm.Label()
                        visitVarInsn(ALOAD,1);visitJumpInsn(IFNULL,access)
                        visitVarInsn(ALOAD,1);visitTypeInsn(INSTANCEOF,owner);visitJumpInsn(IFNE,access)
                        visitTypeInsn(NEW,"java/lang/IllegalArgumentException");visitInsn(DUP)
                        visitMethodInsn(INVOKESPECIAL,"java/lang/IllegalArgumentException","<init>","()V",false)
                        visitInsn(ATHROW);visitLabel(access)
                        visitVarInsn(ALOAD,1);visitTypeInsn(CHECKCAST,owner)
                    }
                    visitFieldInsn(if(Modifier.isStatic(member.modifiers))GETSTATIC else GETFIELD,
                        owner,member.name,Type.getDescriptor(member.type))
                    if (member.type.isPrimitive) {
                        val boxed=Type.getInternalName(box(member.type))
                        visitMethodInsn(INVOKESTATIC,boxed,"valueOf","("+Type.getDescriptor(member.type)+")L$boxed;",false)
                    }
                    visitInsn(ARETURN);visitMaxs(0,0);visitEnd()
                }
            }
            writer.visitMethod(ACC_PUBLIC,"invoke","(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",null,null).apply {
                visitCode()
                if (member is Field) {
                    visitVarInsn(ALOAD,0);visitVarInsn(ALOAD,1)
                    visitMethodInsn(INVOKEVIRTUAL,internal,"get","(Ljava/lang/Object;)Ljava/lang/Object;",false)
                } else {
                    member as Method
                    val owner=Type.getInternalName(member.declaringClass)
                    val static=Modifier.isStatic(member.modifiers)
                    val fallback=org.mvel2.asm.Label()
                    visitVarInsn(ALOAD,2);visitInsn(ARRAYLENGTH);visitLdcInsn(member.parameterCount)
                    visitJumpInsn(IF_ICMPNE,fallback)
                    if (!static) {
                        visitVarInsn(ALOAD,1);visitTypeInsn(INSTANCEOF,owner);visitJumpInsn(IFEQ,fallback)
                    }
                    member.parameterTypes.forEachIndexed { index,type ->
                        val next=org.mvel2.asm.Label()
                        if (!type.isPrimitive) {
                            visitVarInsn(ALOAD,2);visitLdcInsn(index);visitInsn(AALOAD);visitJumpInsn(IFNULL,next)
                        }
                        visitVarInsn(ALOAD,2);visitLdcInsn(index);visitInsn(AALOAD)
                        visitTypeInsn(INSTANCEOF,Type.getInternalName(box(type)));visitJumpInsn(IFEQ,fallback)
                        visitLabel(next)
                    }
                    if (!static) {visitVarInsn(ALOAD,1);visitTypeInsn(CHECKCAST,owner)}
                    member.parameterTypes.forEachIndexed { index,type ->
                        visitVarInsn(ALOAD,2);visitLdcInsn(index);visitInsn(AALOAD)
                        val boxed=Type.getInternalName(box(type))
                        visitTypeInsn(CHECKCAST,boxed)
                        if (type.isPrimitive) visitMethodInsn(INVOKEVIRTUAL,boxed,type.name+"Value","()"+Type.getDescriptor(type),false)
                    }
                    // Only target failures are wrapped. Failed guards fall back BEFORE
                    // calling the target, preserving widening and exactly-once effects.
                    val start=org.mvel2.asm.Label();val end=org.mvel2.asm.Label();val handler=org.mvel2.asm.Label()
                    visitTryCatchBlock(start,end,handler,"java/lang/Throwable")
                    visitLabel(start)
                    visitMethodInsn(if(static)INVOKESTATIC else if(member.declaringClass.isInterface)INVOKEINTERFACE else INVOKEVIRTUAL,
                        owner,member.name,Type.getMethodDescriptor(member),member.declaringClass.isInterface)
                    visitLabel(end)
                    val result=member.returnType
                    if (result==Void.TYPE) visitInsn(ACONST_NULL)
                    else if (result.isPrimitive) {
                        val boxed=Type.getInternalName(box(result))
                        visitMethodInsn(INVOKESTATIC,boxed,"valueOf","("+Type.getDescriptor(result)+")L$boxed;",false)
                    }
                    visitInsn(ARETURN)
                    visitLabel(handler);visitVarInsn(ASTORE,3)
                    visitTypeInsn(NEW,"java/lang/reflect/InvocationTargetException");visitInsn(DUP);visitVarInsn(ALOAD,3)
                    visitMethodInsn(INVOKESPECIAL,"java/lang/reflect/InvocationTargetException","<init>","(Ljava/lang/Throwable;)V",false)
                    visitInsn(ATHROW)
                    visitLabel(fallback)
                    visitVarInsn(ALOAD,0);visitFieldInsn(GETFIELD,internal,"fallback","Ljava/lang/reflect/Method;")
                    visitVarInsn(ALOAD,1);visitVarInsn(ALOAD,2)
                    visitMethodInsn(INVOKEVIRTUAL,"java/lang/reflect/Method","invoke","(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",false)
                }
                visitInsn(ARETURN);visitMaxs(0,0);visitEnd()
            }
            writer.visitEnd();return writer.toByteArray()
        }
        fun box(type:Class<*>):Class<*> = when(type){
            Integer.TYPE->java.lang.Integer::class.java;java.lang.Long.TYPE->java.lang.Long::class.java
            java.lang.Double.TYPE->java.lang.Double::class.java;java.lang.Float.TYPE->java.lang.Float::class.java
            java.lang.Boolean.TYPE->java.lang.Boolean::class.java;java.lang.Byte.TYPE->java.lang.Byte::class.java
            java.lang.Short.TYPE->java.lang.Short::class.java;java.lang.Character.TYPE->java.lang.Character::class.java
            else->type
        }
    }
}

internal class CompiledMembers(private val invokers: Map<Member,HukoriMemberInvoker>, val bytes: Long) : HukoriMemberAccess.Provider {
    override fun method(method:Method):HukoriMemberAccess.Invocation? = invokers[method]
    override fun field(field:Field):HukoriMemberAccess.Read? = invokers[field] as? HukoriMemberAccess.Read
    override fun invoke(method: Method, receiver: Any?, arguments: Array<Any?>): Any? {
        val invocation = this.method(method)
        return if (invocation == null) HukoriMemberAccess.reflectInvoke(method,receiver,arguments)
            else invocation.invoke(receiver,arguments)
    }
    override fun get(field: Field, receiver: Any?): Any? {
        val read = this.field(field)
        return if (read == null) field.get(receiver) else read.get(receiver)
    }
}

internal fun isAndroidRuntime() = System.getProperty("java.vm.name", "").contains("Dalvik",true)
