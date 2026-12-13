package com.hewei.hukori.hook

import com.hewei.hukori.discovery.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.Method
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

/** Production preparation/cache/loader path with an explicitly simulated DEX scanner. */
class TelephonySourceMethodsTest {
    class Target {
        fun dispatch(value: Int): Int = value
        fun first(): Int = 1
        fun second(): Int = 2
    }
    private fun descriptor(q: SystemMethodQuery) = SystemMethodDescriptor(q.declaringClass, q.name, q.parameters.single(), q.returnType)
    private fun scenario(block: (File, File) -> Unit) {
        val root = Files.createTempDirectory("hukori-telephony-methods-").toFile()
        try {
            val input = File(root, "fixture.dex").apply { writeBytes("dex\n039\u0000".toByteArray() + ByteArray(104) + byteArrayOf(1)) }
            block(root, input)
        } finally { root.deleteRecursively() }
    }
    private fun methods(root: File, input: File, scan: (ByteArray, SystemMethodQuery) -> List<SystemMethodDescriptor>) =
        TelephonySourceMethods(javaClass.classLoader!!, File(root, "cache"), SystemDexResolver(File(root, "cache"), scan),
            { "fixture" }, { listOf(input) })

    @Test fun callEdgesAndAnchorsSurviveRepeatedLookupsAndInvalidateCache() = scenario { root, input ->
        val queries = ArrayList<SystemMethodQuery>()
        val methods = methods(root, input) { _, q -> queries += q; listOf(descriptor(q)) }
        fun prepare(secondEdge: Boolean): Method = methods.prepare {
            val target = methods.type(Target::class.java.name)
            val caller = methods.anchored(target, "dispatch", Int::class.javaPrimitiveType!!,
                listOf(Int::class.javaPrimitiveType!!), listOf("commit"))
            val first = methods.method(target, "first", Int::class.javaPrimitiveType!!)
            methods.requireInvokes(caller, first)
            // This second lookup must not weaken the earlier body constraints.
            methods.method(target, "dispatch", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
            if (secondEdge) methods.requireInvokes(caller, methods.method(target, "second", Int::class.javaPrimitiveType!!))
            caller
        }
        assertEquals(7, prepare(false).invoke(Target(), 7))
        assertEquals(listOf("commit"), queries.single { it.name == "dispatch" }.strings)
        assertEquals(listOf("first"), queries.single { it.name == "dispatch" }.invokes.map { it.name })
        val cold = queries.size
        prepare(false); assertEquals(cold, queries.size)
        prepare(true)
        assertEquals(listOf("first", "second"), queries.last { it.name == "dispatch" }.invokes.map { it.name })
        val stamp = input.lastModified()
        input.writeBytes(input.readBytes().apply { this[lastIndex] = 2 }); input.setLastModified(stamp)
        val before = queries.size; prepare(true); assertTrue(queries.size > before)
    }

    @Test fun helperSelectionRequiresExactlyOneActualCallEdge() = scenario { root, input ->
        var allowed = setOf("first")
        var generation = 0
        fun create() = methods(File(root, "generation-${generation++}"), input) { _, query ->
            if (query.invokes.isEmpty() || query.invokes.single().name in allowed) listOf(descriptor(query)) else emptyList()
        }
        fun prepare(methods: TelephonySourceMethods): () -> Method = methods.prepare {
            val type = Target::class.java
            val caller = methods.method(type, "dispatch", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
            val first = methods.method(type, "first", Int::class.javaPrimitiveType!!)
            val second = methods.method(type, "second", Int::class.javaPrimitiveType!!)
            val selected = methods.invoked(caller, listOf(first, second))
            assertThrows(IllegalArgumentException::class.java) { selected() }
            selected
        }
        assertEquals("first", prepare(create())().name)
        allowed = emptySet()
        assertThrows(IllegalStateException::class.java) { prepare(create()) }
        allowed = setOf("first", "second")
        assertThrows(IllegalStateException::class.java) { prepare(create()) }
    }

    @Test fun duplicateSourceAndChangedInputAreNotPublishedAndFailuresCanRecover() = scenario { root, input ->
        var copies = 0
        var change = false
        val methods = methods(root, input) { _, query ->
            if (change) input.appendBytes(byteArrayOf(4))
            List(copies) { descriptor(query) }
        }
        fun prepare() = methods.prepare { methods.method(Target::class.java, "first", Int::class.javaPrimitiveType!!) }
        assertTrue(assertThrows(IllegalStateException::class.java) { prepare() }.message!!.startsWith("method_not_found"))
        copies = 2
        assertTrue(assertThrows(IllegalStateException::class.java) { prepare() }.message!!.startsWith("ambiguous_method"))
        copies = 1; change = true
        assertThrows(IllegalStateException::class.java) { prepare() }
        change = false
        assertEquals("first", prepare().name)
    }

    @Test fun preparationCannotEscapeReenterOrBeUsedFromAnotherThread() = scenario { root, input ->
        val methods = methods(root, input) { _, query -> listOf(descriptor(query)) }
        fun lookup() = methods.method(Target::class.java, "first", Int::class.javaPrimitiveType!!)
        assertThrows(IllegalStateException::class.java) { lookup() }
        methods.prepare {
            assertThrows(IllegalStateException::class.java) { methods.prepare { lookup() } }
            val failure = AtomicReference<Throwable>()
            Thread { try { lookup() } catch (error: Throwable) { failure.set(error) } }.apply { start(); join(2000); assertFalse(isAlive) }
            assertTrue(failure.get() is IllegalStateException)
            lookup()
        }
        assertThrows(IllegalStateException::class.java) { lookup() }
    }

    @Test fun declaringLoaderSelectsItsOwnInputsAndReflectionTarget() = scenario { root, input ->
        val name = Target::class.java.name
        val bytes = Target::class.java.getResourceAsStream("/" + name.replace('.', '/') + ".class")!!.use { it.readBytes() }
        val parent = javaClass.classLoader!!
        val child = object : ClassLoader(parent) {
            override fun loadClass(n: String, resolve: Boolean): Class<*> =
                if (n == name) findLoadedClass(n) ?: defineClass(n, bytes, 0, bytes.size) else super.loadClass(n, resolve)
        }
        var actual: ClassLoader? = null
        val methods = TelephonySourceMethods(child, File(root, "cache"), SystemDexResolver(File(root, "cache")) { _, query -> listOf(descriptor(query)) },
            { "fixture" }, { actual = it; listOf(input) })
        val method = methods.prepare { methods.method(methods.type(name), "first", Int::class.javaPrimitiveType!!) }
        assertSame(child, actual); assertSame(child, method.declaringClass.classLoader)
        assertNotSame(Target::class.java, method.declaringClass)
    }
}
