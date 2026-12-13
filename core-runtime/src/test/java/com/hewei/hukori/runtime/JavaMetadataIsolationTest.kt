package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import org.mozilla.javascript.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class JavaMetadataIsolationTest {
    class Bean(@JvmField var value: Int) {
        fun read() = value
        fun overload(value: String) = "text:$value"
        fun overload(value: Int) = "number:$value"
        fun fail(): Nothing = throw IllegalArgumentException("original failure")
    }
    @Test fun javaFunctionPropertiesAndJsBuiltinsStayPrivateToEachRun() {
        for (accelerated in listOf(false, true)) RhinoEngine().use { engine ->
            val bean = Bean(1)
            val bindings = mapOf("bean" to bean)
            val token = { RunToken(accelerated) }
            assertEquals("1", engine.evaluate("bean.read.marker=73; bean.read();", bindings, token()))
            bean.value = 9
            assertEquals("undefined:9", engine.evaluate("typeof bean.read.marker+':'+bean.read();", bindings, token()))
            assertEquals("undefined:41", engine.evaluate("typeof bean.read.marker+':'+bean.read();", mapOf("bean" to Bean(41)), token()))
            engine.evaluate("importPackage(java.util); var local = new ArrayList(); local.add('x');", bindings, token())
            assertEquals("undefined", engine.evaluate("typeof ArrayList", bindings, token()))
        }
    }
    @Test fun cachedSignaturesRetainOverloadsExceptionsAndConcurrentReceiverIdentity() {
        RhinoEngine().use { engine ->
            val pool = Executors.newFixedThreadPool(4)
            try {
                val jobs = (0 until 24).map { value -> pool.submit<String> {
                    engine.evaluate("bean.overload('x')+':'+bean.read();", mapOf("bean" to Bean(value)), RunToken())
                } }
                jobs.forEachIndexed { i, job -> assertEquals("text:x:$i", job.get(10, TimeUnit.SECONDS)) }
                assertTrue(runCatching { engine.evaluate("bean.fail()", mapOf("bean" to Bean(0)), RunToken()) }.exceptionOrNull().toString().contains("original failure"))
            } finally { pool.shutdownNow() }
        }
    }
    @Test fun cachedFieldsReadLiveReceiversAndKeepClassLoaderIdentity() {
        val name = MetadataLoaderBean::class.java.name
        val bytes = MetadataLoaderBean::class.java.getResourceAsStream("/" + name.replace('.', '/') + ".class")!!.use { it.readBytes() }
        fun instance(value: Int): Any {
            val loader = object : ClassLoader(MetadataLoaderBean::class.java.classLoader) {
                override fun loadClass(requested: String, resolve: Boolean): Class<*> {
                    if (requested != name) return super.loadClass(requested, resolve)
                    return synchronized(this) {
                        (findLoadedClass(requested) ?: defineClass(requested, bytes, 0, bytes.size)).also {
                            if (resolve) resolveClass(it)
                        }
                    }
                }
            }
            return loader.loadClass(name).getConstructor(Int::class.javaPrimitiveType).newInstance(value)
        }
        RhinoEngine().use { engine ->
            val first = instance(11); val second = instance(29)
            val script = "bean.value++; bean.value+':'+bean.read();"
            assertEquals("12:12", engine.evaluate(script, mapOf("bean" to first), RunToken()))
            assertEquals("30:30", engine.evaluate(script, mapOf("bean" to second), RunToken()))
            assertEquals("13:13", engine.evaluate(script, mapOf("bean" to first), RunToken()))
            assertNotSame(first.javaClass, second.javaClass)
        }
    }
    @Test fun classShutterStillChecksEveryNewScopeAfterMetadataHasBeenWarmed() {
        HukoriJavaMetadata.Cache().use { cache ->
            val factory = ContextFactory()
            factory.enterContext().use { cx ->
                cx.languageVersion = Context.VERSION_ES6
                val scope = HukoriScopeSupport.newMutableScope(cx, cache)
                cache.enter().use { Context.javaToJS(Bean(1), scope) }
            }
            factory.enterContext().use { cx ->
                cx.languageVersion = Context.VERSION_ES6
                cx.setClassShutter { it != Bean::class.java.name }
                val scope = HukoriScopeSupport.newMutableScope(cx, cache)
                assertThrows(RuntimeException::class.java) { cache.enter().use { Context.javaToJS(Bean(2), scope) } }
            }
        }
    }
}

class MetadataLoaderBean(@JvmField var value: Int) { fun read() = value }
