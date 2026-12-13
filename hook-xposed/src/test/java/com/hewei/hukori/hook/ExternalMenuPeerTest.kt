package com.hewei.hukori.hook

import android.os.Binder
import com.hewei.hukori.ipc.HookPeerHub
import com.hewei.hukori.ipc.HookPeerIdentity
import com.hewei.hukori.model.ContextMenuPeerEntry
import com.hewei.hukori.model.ContextMenuPeerPlan
import com.hewei.hukori.model.Wire
import com.hewei.hukori.ipc.IHukoriStoreListener
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ExternalMenuPeerTest {
    @Test fun menuOnlyChangeDuringNotificationReachesTheSamePlanRevision() {
        val menu = AtomicReference("first")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val refreshed = CountDownLatch(1)
        val revisions = CopyOnWriteArrayList<Long>()
        val hub = HookPeerHub(
            { HookPeerIdentity(Binder.getCallingUid(), Binder.getCallingPid(), 0, "test.peer", setOf("test.peer")) },
            { _, _ -> fail("Menu configuration must not publish trigger events") },
            menus = { identity, pkg -> Wire.json.encodeToString(ContextMenuPeerPlan(identity.user, 7,
                entries = listOf(ContextMenuPeerEntry("owned-menu", "$pkg:${menu.get()}", "owned-token")))).toByteArray() },
        )
        try {
            val peer = hub.connect(Binder())
            peer.registerListener(object : IHukoriStoreListener.Stub() {
                override fun onStoreChanged(user: Int, generation: Long) {
                    revisions += generation
                    if (revisions.size == 1) {
                        entered.countDown()
                        release.await(5, TimeUnit.SECONDS)
                    } else refreshed.countDown()
                }
            })
            hub.publish(7, 0, emptyList())
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            menu.set("second")
            hub.invalidate()
            release.countDown()
            assertTrue(refreshed.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(7L, 7L), revisions.toList())
            val plan = Wire.json.decodeFromString<ContextMenuPeerPlan>(peer.getContextMenuPlan("test.peer").toString(Charsets.UTF_8))
            assertEquals(0, plan.userId); assertEquals(7L, plan.revision)
            assertEquals(ContextMenuPeerEntry("owned-menu", "test.peer:second", "owned-token"), plan.entries.single())
            assertThrows(IllegalArgumentException::class.java) { peer.getContextMenuPlan("another.app") }
            peer.close()
            assertThrows(IllegalStateException::class.java) { peer.getContextMenuPlan("test.peer") }
        } finally {
            release.countDown()
            hub.close()
            assertTrue(hub.awaitClosed(2000))
        }
    }
}
