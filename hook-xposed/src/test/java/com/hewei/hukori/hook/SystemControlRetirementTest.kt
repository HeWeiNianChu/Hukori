package com.hewei.hukori.hook

import com.hewei.hukori.model.NotificationHideRule
import com.hewei.hukori.runtime.ControlDomain
import com.hewei.hukori.runtime.NotificationHidePersistence
import com.hewei.hukori.runtime.SystemControlController
import org.junit.Assert.*
import org.junit.Test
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
    private fun service() = SystemControlService(
        RuntimeEnvironment.getApplication(), javaClass.classLoader!!,
        { _, _ -> error("No floating reply in a cold retirement test") },
        { _, _, _ -> error("A cold service must not install platform hooks") }, { 0 },
        object : NotificationHidePersistence {
            override fun load(user: Int) = emptyList<NotificationHideRule>()
            override fun replace(user: Int, rules: List<NotificationHideRule>) = error("No user data writes")
        }, "owned-host-boot", { false }, { null },
        { _, _, _, _ -> error("No application query") }, { null },
        SystemDirectoryProfiles(RuntimeEnvironment.getApplication()), SystemApplicationDirectory(RuntimeEnvironment.getApplication()))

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
