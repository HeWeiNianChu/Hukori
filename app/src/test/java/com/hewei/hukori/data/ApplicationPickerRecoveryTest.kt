package com.hewei.hukori.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.util.AtomicFile
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.ScriptDiagnostics
import com.hewei.hukori.ui.openEditorDraft
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class ApplicationPickerRecoveryTest {
    private class Fixture : AutoCloseable {
        val root = Files.createTempDirectory("hukori-picker-recovery-").toFile()
        private val app: Application = RuntimeEnvironment.getApplication()
        private val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun createDeviceProtectedStorageContext(): Context =
                object : ContextWrapper(app.createDeviceProtectedStorageContext()) {
                    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                        super.getSharedPreferences(root.name + name, mode)
                }
        }
        val repo = Repository(context)
        val key = "picker-v2:recovery-test"
        val baseline = RuleDefinition(id = key, automatic = false, hook = null,
            actions = listOf(ScriptNode(id = "selection")))
        val file = File(root, "command-edit-recovery/${ScriptDiagnostics.fingerprint(key)}.json")
        val assetKey = "editor:$key"
        private val sessions = mutableListOf<CommandEditSession>()

        fun seedRecovery(): Pair<ByteArray, String> {
            val bytes = byteArrayOf(1, 2, 3, 4)
            val asset = WallpaperAction.hash(bytes)
            File(root, "wallpaper-assets").mkdirs()
            File(root, "wallpaper-assets/$asset.image").writeBytes(bytes)
            val value = baseline.copy(actions = listOf(ScriptNode(id = "selection", configuration =
                mapOf("image" to JsonPrimitive(WallpaperAction.ASSET_PREFIX + asset)))))
            val encoded = Wire.json.encodeToString(CommandRecovery(baseline, value)).toByteArray()
            file.parentFile!!.mkdirs()
            val atomic = AtomicFile(file)
            atomic.startWrite().also { it.write(encoded); atomic.finishWrite(it) }
            repo.imageAssets.owner("draft:$assetKey", setOf(asset))
            return encoded to asset
        }

        fun open(): CommandEditSession = repo.edits.open(key, baseline, false).also(sessions::add)
        fun fresh(): CommandEditSession = repo.edits.createLocalPicker { generated ->
            baseline.copy(id = generated)
        }.also(sessions::add)
        fun writer(session: CommandEditSession): Job = (field(session, "scope") as CoroutineScope).coroutineContext.job
        fun hasWorkingOwner(): Boolean = (field(repo.imageAssets, "working") as Map<*, *>).containsKey(assetKey)
        fun durableOwners(): Map<String, Set<String>> = Wire.json.decodeFromString(
            File(root, "wallpaper-assets/owners.json").readText())

        override fun close() {
            runBlocking { sessions.forEach { writer(it).cancelAndJoin() } }
            repo.closeStartup()
            repo.closeApplicationDirectory()
            val io = field(repo, "io") as ScheduledThreadPoolExecutor
            io.shutdown()
            check(io.awaitTermination(3, TimeUnit.SECONDS))
            check((field(repo, "peerReadyNotifier") as PeerReadyNotifier).awaitClosed(3000))
            val external = field(repo, "external\$delegate") as Lazy<*>
            if (external.isInitialized()) runBlocking {
                (field(requireNotNull(external.value), "scope") as CoroutineScope).coroutineContext.job.cancelAndJoin()
            }
            // The image store is process-cached. Retire only this fixture's instance/worker.
            val assets = repo.imageAssets
            assets.working(assetKey, emptySet())
            val sweeper = field(assets, "sweeper") as ThreadPoolExecutor
            sweeper.shutdown()
            check(sweeper.awaitTermination(3, TimeUnit.SECONDS))
            val instances = ImageAssetStore::class.java.getDeclaredField("instances").apply { isAccessible = true }
                .get(null) as MutableMap<*, *>
            synchronized(instances) { instances.remove(root.absolutePath) }
            root.deleteRecursively()
        }
    }

    @Test(timeout = 15_000) fun freshPickerHasIndependentIdentityAndPreservesOtherRecovery(): Unit = Fixture().use { f ->
        runBlocking {
            val (encoded, _) = f.seedRecovery()
            val first = f.fresh()
            val second = f.fresh()
            assertNotEquals(first.key, second.key)
            assertEquals(first.key, first.baseline.id)
            assertNull(first.recovery.value)
            assertSame(first, f.repo.edits.find(first.key))
            assertArrayEquals(encoded, f.file.readBytes())
            first.discard()
            f.repo.edits.retireClosed(first.key)
            assertSame(second, f.repo.edits.find(second.key))
            assertNull(f.repo.edits.find(first.key))
            assertArrayEquals(encoded, f.file.readBytes())
            second.discard()
            f.open().discard()
        }
    }

    @Test(timeout = 15_000) fun malformedRecoveryCannotBecomeAnEmptyWritableSession(): Unit = Fixture().use { f ->
        val bytes = "{\"baseline\":".toByteArray()
        f.file.parentFile!!.mkdirs()
        f.file.writeBytes(bytes)
        val failure = runCatching { f.open() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertTrue(failure!!.message!!.contains("原文件已保留"))
        assertNull(f.repo.edits.find(f.key))
        assertArrayEquals(bytes, f.file.readBytes())
    }

    @Test(timeout = 15_000) fun interruptedRecoveryCannotBeMistakenForMissingRecovery(): Unit = Fixture().use { f ->
        val pending = File(f.file.path + ".new")
        pending.parentFile!!.mkdirs()
        val bytes = "owned incomplete recovery".toByteArray()
        pending.writeBytes(bytes)
        val failure = runCatching { f.open() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertNull(f.repo.edits.find(f.key))
        assertArrayEquals(bytes, pending.readBytes())
    }

    @Test(timeout = 15_000) fun cancelledRestorationPreservesDiskRecoveryAndDurableImages() = Fixture().use { f ->
        runBlocking {
            val (encoded, asset) = f.seedRecovery()
            val created = CompletableDeferred<CommandEditSession>()
            val finishAcquire = CompletableDeferred<Unit>()
            val page = launch {
                openEditorDraft({
                    f.open().also { created.complete(it); withTimeout(5_000) { finishAcquire.await() } }
                }, {
                    it.releaseUnpresentedPicker()
                    f.repo.edits.retireClosed(f.key)
                }) { error("Cancelled page cannot accept the draft") }
            }
            try {
                val draft = created.await()
                assertTrue(f.hasWorkingOwner())
                page.cancel()
                finishAcquire.complete(Unit)
                page.join()
                assertTrue(draft.closed)
                assertTrue(f.writer(draft).isCompleted)
                assertFalse(f.hasWorkingOwner())
                assertNull(f.repo.edits.find(f.key))
                assertArrayEquals(encoded, f.file.readBytes())
                assertEquals(setOf(asset), f.durableOwners()["draft:${f.assetKey}"])
                f.repo.imageAssets.collectUnused()
                f.repo.imageAssets.acquire(asset).close()
                val restored = f.open()
                assertNotNull(restored.recovery.value)
                assertFalse(restored.closed)
                restored.discard()
            } finally {
                finishAcquire.complete(Unit)
                page.cancelAndJoin()
            }
        }
    }

    @Test(timeout = 15_000) fun explicitDiscardStillRemovesRecoveryAndItsImageOwners(): Unit = Fixture().use { f ->
        runBlocking {
            val (_, asset) = f.seedRecovery()
            val draft = f.open()
            assertNotNull(draft.recovery.value)
            draft.discard()
            f.repo.edits.retireClosed(f.key)
            assertFalse(f.file.exists())
            assertFalse(f.hasWorkingOwner())
            assertFalse(f.durableOwners().containsKey("draft:${f.assetKey}"))
            assertNull(f.repo.edits.find(f.key))
            f.repo.imageAssets.collectUnused()
            assertThrows(IllegalStateException::class.java) { f.repo.imageAssets.acquire(asset) }
        }
    }

    @Test(timeout = 15_000) fun releaseCannotDiscardEditsFromAnAlreadyChangedPicker() = Fixture().use { f ->
        runBlocking {
            val draft = f.open()
            draft.update(f.baseline.copy(name = "edited"))
            draft.flush()
            val encoded = f.file.readBytes()
            val result = runCatching { draft.releaseUnpresentedPicker() }
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            assertFalse(draft.closed)
            assertArrayEquals(encoded, f.file.readBytes())
            draft.discard()
        }
    }

    @Test(timeout = 15_000) fun rejectedNewNavigationStillDiscardsItsTemporaryDraft() = Fixture().use { f ->
        runBlocking {
            var draft: CommandEditSession? = null
            openEditorDraft({ f.open().also { draft = it } }, {
                it.discard()
                f.repo.edits.retireClosed(f.key)
            }) { false }
            assertTrue(requireNotNull(draft).closed)
            assertNull(f.repo.edits.find(f.key))
            assertFalse(f.file.exists())
            assertFalse(f.hasWorkingOwner())
        }
    }

    companion object {
        private fun field(value: Any, name: String): Any? = value.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(value)
    }
}
