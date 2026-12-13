package com.hewei.hukori.validation

import android.app.Activity
import android.os.Bundle
import android.os.Debug
import com.hewei.hukori.runtime.ConnectivityBenchmark
import java.io.File

/** Owned application, fake devices only. Does not instantiate Android connectivity bindings. */
object ConnectivityDeviceBenchmark {
    @JvmStatic fun run(runner: HukoriInstrumentation) {
        check(runner.targetContext.packageName == "com.hewei.hukori.connectivityreuse.editorcheck")
        val output = File(runner.targetContext.cacheDir, "connectivity-benchmark-${System.currentTimeMillis()}.jsonl")
        try {
            verifyBindings()
            output.bufferedWriter().use { writer ->
                writer.appendLine("CONNECTIVITY_BINDING_ART PASS")
                ConnectivityBenchmark().run(Debug::threadCpuTimeNanos,
                    { Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0L }) { line -> writer.appendLine(line); writer.flush() }
            }
            runner.finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "HUKORI_CONNECTIVITY_BENCHMARK PASS ${output.name}\n") })
        } catch(t: Throwable) {
            output.appendText("\nFAIL ${android.util.Log.getStackTraceString(t)}")
            runner.finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "HUKORI_CONNECTIVITY_BENCHMARK FAIL ${t.message}\n") })
        }
    }
    class FixtureService {
        var writes = 0
        fun setData(sub: Int, reason: Int, enabled: Boolean, caller: String): Boolean {
            check(sub == 7 && reason == 0 && caller == "android")
            writes++; return enabled
        }
        fun reject(enabled: Boolean) { throw IllegalStateException("expected-$enabled") }
    }
    private fun verifyBindings() {
        val bool = Boolean::class.javaPrimitiveType!!
        val int = Int::class.javaPrimitiveType!!
        val fixture = FixtureService()
        val lookup = java.lang.invoke.MethodHandles.lookup()
        val set = lookup.unreflect(FixtureService::class.java.getMethod("setData", int, int, bool, String::class.java)).bindTo(fixture)
        val bound = java.lang.invoke.MethodHandles.insertArguments(java.lang.invoke.MethodHandles.insertArguments(set, 0, 7, 0), 1, "android")
        val bridge = Class.forName("com.hewei.hukori.hook.ConnectivityCalls")
        val constructor = bridge.getDeclaredConstructor(java.lang.invoke.MethodHandle::class.java, Class::class.java, arrayOf<Class<*>>()::class.java).apply { isAccessible = true }
        val instance = constructor.newInstance(bound, bool, arrayOf(bool))
        val write = bridge.getDeclaredMethod("boolArg", bool).apply { isAccessible = true }
        repeat(1000) { check(write.invoke(instance, it % 2 == 0) == (it % 2 == 0)) }
        check(fixture.writes == 1000)
        val rejected = constructor.newInstance(lookup.unreflect(FixtureService::class.java.getMethod("reject", bool)).bindTo(fixture), Void.TYPE, arrayOf(bool))
        try {
            bridge.getDeclaredMethod("voidBool", bool).apply { isAccessible = true }.invoke(rejected, true)
            error("missing rejection")
        } catch(t: java.lang.reflect.InvocationTargetException) { check(t.targetException is IllegalStateException && t.targetException.message == "expected-true") }
    }

}
