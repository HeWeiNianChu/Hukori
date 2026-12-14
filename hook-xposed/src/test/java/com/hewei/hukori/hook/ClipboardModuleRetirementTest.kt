package com.hewei.hukori.hook

import com.hewei.hukori.model.DeviceTriggers
import com.hewei.hukori.runtime.TriggerRouter
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Runs the actual module cleanup with an owned source whose unhook fails. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ClipboardModuleRetirementTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun failedSourceRetirementRetainsHistoryUntilTheOwnerCanBeReleased() {
        val module = HukoriModule()
        val history = SystemClipboardHistoryService(
            RuntimeEnvironment.getApplication(), javaClass.classLoader!!,
            { user -> File(temporary.root, "user-$user") }, { 0 }, { _, _ -> }, {},
            { _, _, _, check -> check(); emptyList() }, {},
        )
        val sources = SystemEventSources("system_server", javaClass.classLoader!!, null, { 0 },
            { TriggerRouter.Plan(1, emptyMap(), emptySet(), emptyMap(), emptySet()) },
            { _, _, _ -> error("No platform Hook is installed by this test") }, null,
            { _, _ -> }, { _, _ -> })
        var fail = true
        val source = SourceResources().apply {
            handles += AutoCloseable { check(!fail) { "unhook_failed" } }
        }
        @Suppress("UNCHECKED_CAST")
        val handles = SystemEventSources::class.java.getDeclaredField("handles").run {
            isAccessible = true
            get(sources) as MutableMap<String, SourceResources>
        }
        handles[DeviceTriggers.CLIPBOARD] = source
        fun set(name: String, value: Any) = HukoriModule::class.java.getDeclaredField(name).run {
            isAccessible = true; set(module, value)
        }
        fun get(name: String) = HukoriModule::class.java.getDeclaredField(name).run {
            isAccessible = true; get(module)
        }
        set("systemSources", sources)
        set("clipboardHistory", history)
        val close = HukoriModule::class.java.getDeclaredMethod("closeOwnedResources").apply { isAccessible = true }
        try {
            assertThrows(InvocationTargetException::class.java) { close.invoke(module) }
            assertSame(sources, get("systemSources"))
            assertSame(history, get("clipboardHistory"))
            assertEquals(0, history.submit(0) { it.size }.get(5, TimeUnit.SECONDS))
            fail = false
            close.invoke(module)
            assertNull(get("systemSources"))
            assertNull(get("clipboardHistory"))
            assertTrue(history.awaitClosed(5000))
        } finally {
            fail = false
            sources.close()
            history.close()
            assertTrue(history.awaitClosed(5000))
        }
    }
}
