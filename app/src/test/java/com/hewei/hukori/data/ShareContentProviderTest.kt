package com.hewei.hukori.data

import android.app.ActivityOptions
import android.app.PendingIntent
import android.os.Build
import android.os.Bundle
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Looper
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Actual provider and scheduled callback; only owned storage and a failed revoke are substituted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class ShareContentProviderTest {
    private class Fixture : AutoCloseable {
        val root: File = Files.createTempDirectory("hukori-share-expiry-").toFile()
        val storage = File(root, "hukori-outgoing-shares").apply { check(mkdirs()) }
        val rejected = HashSet<String>()
        val revoked = LinkedBlockingQueue<String>()
        private val completed = LinkedBlockingQueue<Boolean>()
        private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getCacheDir(): File = root
            override fun revokeUriPermission(uri: Uri, modeFlags: Int) {
                check(modeFlags == Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val key = requireNotNull(uri.lastPathSegment)
                revoked.add(key)
                if (key in rejected) error("owned revoke failure: $key")
            }
        }
        val provider = ShareContentProvider()
        // Keep the production executor's bounds and real worker; observe its terminal callback.
        private val worker = object : ThreadPoolExecutor(
            0, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue(1),
            { task -> Thread(task, "HukoriShareExpiryTest") },
        ) {
            override fun afterExecute(task: Runnable, failure: Throwable?) {
                try { super.afterExecute(task, failure) } finally { completed.add(true) }
            }
        }

        init {
            val original = ReflectionHelpers.getField<ThreadPoolExecutor>(provider, "cleanup")
            original.shutdown()
            check(original.awaitTermination(5, TimeUnit.SECONDS))
            ReflectionHelpers.setField(provider, "cleanup", worker)
            provider.attachInfo(context, ProviderInfo().apply {
                authority = "${context.packageName}.share-content"
                exported = true
                grantUriPermissions = true
            })
        }

        fun record(expires: Long): String = UUID.randomUUID().toString().also { key ->
            File(storage, key).writeText("owned attachment")
            metadata(key).writeText(JSONObject().put("ready", true).put("name", "owned.txt")
                .put("mime", "text/plain").put("expires", expires).toString())
        }
        fun metadata(key: String) = File(storage, "$key.json")
        fun uri(key: String) = Uri.parse("content://${context.packageName}.share-content/$key")
        fun awaitCleanup() = assertEquals("Scheduled cleanup did not finish", true, completed.poll(5, TimeUnit.SECONDS))
        fun due(key: String) {
            val info = JSONObject(metadata(key).readText()).put("expires", System.currentTimeMillis() - 1_000)
            metadata(key).writeText(info.toString())
        }
        override fun close() {
            provider.shutdown()
            check(worker.awaitTermination(5, TimeUnit.SECONDS))
            check(root.deleteRecursively())
        }
    }

    @Test @Config(sdk = [26, 35, 36])
    fun chooserRetainsOwnedContentAndOnlyDelegatesVisibleCreatorPrivilege() {
        Fixture().use { f ->
            val reply = f.provider.call("prepare", null, Bundle().apply {
                putString("text", "owned text"); putString("mime", "text/plain"); putString("title", "owned chooser")
                putStringArrayList("uris", arrayListOf())
            })
            @Suppress("DEPRECATION")
            val pending = requireNotNull(reply.getParcelable<PendingIntent>("intent"))
            try {
                val saved = shadowOf(pending)
                assertTrue(saved.isActivity)
                assertTrue(saved.isImmutable)
                assertEquals(PendingIntent.FLAG_ONE_SHOT, saved.flags and PendingIntent.FLAG_ONE_SHOT)
                val chooser = saved.savedIntent
                assertEquals(Intent.ACTION_CHOOSER, chooser.action)
                assertEquals("owned chooser", chooser.getStringExtra(Intent.EXTRA_TITLE))
                @Suppress("DEPRECATION") val send = requireNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
                assertEquals(Intent.ACTION_SEND, send.action)
                assertEquals("owned text", send.getStringExtra(Intent.EXTRA_TEXT))
                assertEquals("text/plain", send.type)
                if (Build.VERSION.SDK_INT >= 35) {
                    val options = requireNotNull(saved.options)
                    assertEquals(if (Build.VERSION.SDK_INT >= 36) ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE
                        else ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED, options.getInt("android.activity.pendingIntentCreatorBackgroundActivityStartMode"))
                    assertEquals(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_SYSTEM_DEFINED, options.getInt("android.pendingIntent.backgroundActivityAllowed"))
                } else assertNull(saved.options)
            } finally { pending.cancel() }
        }
    }

    @Test fun failedExpiryRetainsItsOwnerWithoutBlockingOtherDeadlinesOrAutomaticallyRetrying() {
        Fixture().use { f ->
            val failed = f.record(System.currentTimeMillis() - 1_000)
            val future = f.record(System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(10))
            f.rejected.add(failed)
            val main = shadowOf(Looper.getMainLooper())
            main.idle()
            f.awaitCleanup()
            assertEquals(listOf(failed), f.revoked.toList())
            assertTrue(f.metadata(failed).isFile)
            assertTrue(f.metadata(future).isFile)

            main.idleFor(1, TimeUnit.SECONDS)
            assertEquals("Failed cleanup must not reschedule its past deadline", listOf(failed), f.revoked.toList())

            // Advance only this fixture's record and paused scheduler, never a device clock.
            f.due(future)
            main.idleFor(11, TimeUnit.MINUTES)
            f.awaitCleanup()
            assertEquals(listOf(failed, future), f.revoked.toList())
            assertTrue("Failed owner must survive the independent cleanup", f.metadata(failed).isFile)
            assertFalse(f.metadata(future).exists())
            assertFalse(File(f.storage, future).exists())

            f.rejected.remove(failed)
            f.provider.call("release", f.uri(failed).toString(), null)
            assertEquals(listOf(failed, future, failed), f.revoked.toList())
            assertFalse(f.metadata(failed).exists())
            main.idleFor(1, TimeUnit.DAYS)
            assertEquals(3, f.revoked.size)
        }
    }

    @Test fun shutdownCancelsTheRemainingDeadlineAfterAnIndependentCleanupFailure() {
        Fixture().use { f ->
            val failed = f.record(System.currentTimeMillis() - 1_000)
            val future = f.record(System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(10))
            f.rejected.add(failed)
            val main = shadowOf(Looper.getMainLooper())
            main.idle()
            f.awaitCleanup()
            f.provider.shutdown()
            f.due(future)
            main.idleFor(11, TimeUnit.MINUTES)
            assertEquals(listOf(failed), f.revoked.toList())
            assertTrue(f.metadata(failed).isFile)
            assertTrue(f.metadata(future).isFile)
        }
    }
}
