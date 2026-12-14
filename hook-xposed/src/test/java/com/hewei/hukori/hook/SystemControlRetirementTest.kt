package com.hewei.hukori.hook

import com.hewei.hukori.model.NotificationHideRule
import com.hewei.hukori.runtime.ControlDomain
import com.hewei.hukori.runtime.NotificationHidePersistence
import com.hewei.hukori.runtime.SystemControlController
import org.junit.Assert.*
import org.junit.Test
import org.junit.After
import com.hewei.hukori.runtime.InputRuntime
import com.hewei.hukori.runtime.InputPort
import com.hewei.hukori.model.InputActionSpec
import com.hewei.hukori.runtime.RunToken
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class SystemControlRetirementTest {
    private val histories = ArrayList<SystemClipboardHistoryService>()
    private val inputs = ArrayList<InputRuntime>()
    @After fun closeOwnedDependencies() {
        histories.forEach { it.close(); assertTrue(it.awaitClosed(3000)) }
        inputs.forEach { it.close(); assertTrue(it.awaitClosed(3000)) }
    }
    private fun service(inputPort: InputPort = object : InputPort {
        override fun open(spec: InputActionSpec, token: RunToken): com.hewei.hukori.runtime.InputSession =
            error("Cold retirement does not open input")
    }) = SystemControlService(
        RuntimeEnvironment.getApplication(), javaClass.classLoader!!,
        { _, _ -> error("No floating reply in a cold retirement test") },
        { _, _, _ -> error("A cold service must not install platform hooks") }, { 0 },
        object : NotificationHidePersistence {
            override fun load(user: Int) = emptyList<NotificationHideRule>()
            override fun replace(user: Int, rules: List<NotificationHideRule>) = error("No user data writes")
        }, "owned-host-boot", { false }, { null },
        { _, _, _, _ -> error("No application query") }, { null },
        SystemDirectoryProfiles(RuntimeEnvironment.getApplication()), SystemApplicationDirectory(RuntimeEnvironment.getApplication()),
        SystemClipboardHistoryService(RuntimeEnvironment.getApplication(), javaClass.classLoader!!,
            { error("Cold retirement does not open history files") }, { 0 }, { _, _ -> }, {},
            { _, _, _, _ -> emptyList() }, {}).also(histories::add),
        InputRuntime(inputPort).also(inputs::add),
        { _, _ -> error("Cold retirement does not show panels") },
        { _, _, _ -> error("Cold retirement does not evaluate regex") })

    private fun controller(service: SystemControlService) = SystemControlService::class.java
        .getDeclaredField("controller").apply { isAccessible = true }.get(service) as SystemControlController

    @Test fun waitsForQueuedRetirementInsteadOfReadingIncompleteFlags() {
        val service = service()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val waiter = Executors.newSingleThreadExecutor()
        try {
            controller(service).dispatch(ControlDomain.AUDIO_FOCUS) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "Owned barrier was not released" }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            service.close()
            val waiting = CountDownLatch(1)
            val result = waiter.submit<Boolean> { waiting.countDown(); service.awaitClosed(3000) }
            assertTrue(waiting.await(3, TimeUnit.SECONDS))
            // A timed future wait observes the result, without sleeps or status polling.
            assertThrows(TimeoutException::class.java) { result.get(100, TimeUnit.MILLISECONDS) }
            release.countDown()
            assertTrue(result.get(3, TimeUnit.SECONDS))
        } finally {
            release.countDown(); service.close()
            waiter.shutdown(); assertTrue(waiter.awaitTermination(3, TimeUnit.SECONDS))
            assertTrue(controller(service).awaitClosed(3000))
        }
    }

    @Test fun timeoutKeepsThePendingOwnerUntilItsActualCleanupFinishes() {
        val service = service()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            controller(service).dispatch(ControlDomain.CLIPBOARD) {
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            service.close()
            assertFalse(service.awaitClosed(25))
            release.countDown()
            assertTrue(service.awaitClosed(3000))
            assertTrue(service.awaitClosed(0))
        } finally { release.countDown(); service.close(); assertTrue(controller(service).awaitClosed(3000)) }
    }

    @Test fun preservingClipboardNeedsNoClipboardServiceAndWaitsForActualInputExit() {
        val entered = CountDownLatch(1)
        val retirement = kotlinx.coroutines.CompletableDeferred<Unit>()
        val token = RunToken()
        val service = service(object : InputPort {
            override fun open(spec: InputActionSpec, token: RunToken) = object : com.hewei.hukori.runtime.InputSession {
                override val target: com.hewei.hukori.model.InputNodeReference? = null
                override val bounds = com.hewei.hukori.model.ScreenRect(0, 0, 100, 100)
                override val node: com.hewei.hukori.model.ScreenNode? = null
                override suspend fun available(method: com.hewei.hukori.model.InputMethod) = method == com.hewei.hukori.model.InputMethod.CONNECTION
                override fun refresh() = error("No target re-query")
                override fun nodeAction(action: Int, arguments: Map<String, Any>) = error("No node submission")
                override suspend fun text(method: com.hewei.hukori.model.InputMethod, text: String,
                    operation: com.hewei.hukori.model.InputTextOperation, cursor: com.hewei.hukori.model.InputCursor,
                    editorAction: String, restoreClipboard: Boolean, selectionLength: Int): Boolean {
                    assertEquals("kept", text)
                    assertEquals(com.hewei.hukori.model.InputMethod.CONNECTION, method)
                    entered.countDown()
                    kotlinx.coroutines.awaitCancellation()
                }
                override fun canType(text: String) = false
                override fun motion(action: com.hewei.hukori.runtime.InputMotion) = error("No motion")
                override suspend fun scrollChanged(timeoutMs: Long) = false
                override fun armScroll() = Unit
                override suspend fun awaitRetired() = retirement.await()
                override fun close() = Unit
            }
        })
        try {
            val entry = com.hewei.hukori.model.GlobalClipboardEntry(seq = 1, kind = com.hewei.hukori.model.GlobalClipboardEntryKind.TEXT, text = "kept", createdAt = 1)
            val result = service.applyClipboard(0, entry, true, true, token)
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            token.cancelled = true
            service.close()
            assertThrows(TimeoutException::class.java) { result.get(100, TimeUnit.MILLISECONDS) }
            assertFalse(service.awaitClosed(25))
            retirement.complete(Unit)
            result.handle { value, failure -> assertNull(value); assertNotNull(failure) }.get(3, TimeUnit.SECONDS)
            assertTrue(service.awaitClosed(3000))
        } finally {
            token.cancelled = true; retirement.complete(Unit); service.close()
            assertTrue(controller(service).awaitClosed(3000))
        }
    }

    @Test fun borrowedLifetimeIsNotReleasedByClosingTheService() {
        val service = service()
        val borrowed = controller(service).retainLifetime()
        try {
            service.close()
            assertFalse(service.awaitClosed(25))
            borrowed.close()
            assertTrue(service.awaitClosed(3000))
        } finally { borrowed.close(); service.close(); assertTrue(controller(service).awaitClosed(3000)) }
    }
}
