package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class GestureRuntimeTest {
    private val geometry = GestureGeometry(100, 200, 0)
    private fun motion(action: Int, time: Long, down: Long = 100, ids: List<Int> = listOf(2), history: List<Long> = emptyList()) =
        GestureMotion(action, down, ids.map { GesturePointer(it, 1) }, (history + time).map { at ->
            GestureSample(at, ids.map { GestureCoords(10f + it, 20f) })
        })
    private fun await(action: PendingAction) = action.future.get(3, TimeUnit.SECONDS) as Map<*, *>
    private fun fails(action: PendingAction): Throwable = try { action.future.get(3, TimeUnit.SECONDS); error("action unexpectedly succeeded") }
        catch (t: ExecutionException) { t.cause!! } catch (t: CancellationException) { t }
    private fun await(latch: CountDownLatch) = assertTrue("event not received", latch.await(3, TimeUnit.SECONDS))

    private inner class Platform : GesturePlatform {
        @Volatile var sink: GestureCaptureSink? = null
        var availabilityFailure = false
        val preparations = AtomicInteger()
        val opens = AtomicInteger()
        val ready = CountDownLatch(1)
        var openGate: CountDownLatch? = null
        var closeGate: CountDownLatch? = null
        val closeEntered = CountDownLatch(1)
        val closes = AtomicInteger()
        val closeFailures = AtomicInteger()
        var duringOpen: ((GestureCaptureSink) -> Unit)? = null
        var partialFailure = false
        @Volatile var sourceOwned = false
        @Volatile var platformClosed = false
        val playbackOpens = AtomicInteger()
        @Volatile var touch: (() -> Unit)? = null
        @Volatile var playbackFailure: ((Throwable) -> Unit)? = null
        @Volatile var display = geometry
        val changed = CompletableDeferred<Unit>()
        val waitingGeometry = CountDownLatch(1)
        val motions = CopyOnWriteArrayList<GestureMotion>()
        val injected = CountDownLatch(1)
        var send: ((GestureMotion) -> Boolean)? = null
        val playbackClosed = CountDownLatch(1)
        val clock = AtomicLong(1000)
        override fun ensureAvailable() { preparations.incrementAndGet(); check(!availabilityFailure) { "UNAVAILABLE" } }
        override fun isIdle() = !sourceOwned
        override fun nowMs() = clock.get()
        override fun openRecording(user: Int, spec: GestureSpec, armed: Boolean, sink: GestureCaptureSink): GestureRecordingSession {
            opens.incrementAndGet(); this.sink = sink; sourceOwned = true; ready.countDown()
            openGate?.let { check(it.await(3, TimeUnit.SECONDS)) }
            duringOpen?.invoke(sink)
            val session = object : GestureRecordingSession {
                override fun recording() {}
                override fun close() {
                    closes.incrementAndGet(); closeEntered.countDown()
                    closeGate?.let { check(it.await(3, TimeUnit.SECONDS)) }
                    if (closeFailures.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) error("unregister failed")
                    sourceOwned = false
                }
            }
            if (partialFailure) throw GesturePreparationFailure(session, IllegalStateException("window initialization failed"))
            return session
        }
        override fun openPlayback(user: Int, displayId: Int, touched: () -> Unit, failed: (Throwable) -> Unit): GesturePlaybackSession {
            playbackOpens.incrementAndGet(); sourceOwned = true; touch = touched; playbackFailure = failed
            return object : GesturePlaybackSession {
                override fun geometry() = display
                override suspend fun awaitGeometry(expected: GestureGeometry, timeoutMs: Long): GestureGeometry {
                    assertEquals(5000L, timeoutMs); waitingGeometry.countDown(); changed.await(); return display
                }
                override fun inject(motion: GestureMotion): Boolean {
                    motions += motion; injected.countDown()
                    return send?.invoke(motion) ?: true
                }
                override fun close() { sourceOwned = false; playbackClosed.countDown() }
            }
        }
        override fun close() { check(!sourceOwned) { "premature platform destruction" }; platformClosed = true }
    }
    private inner class Library : GestureLibraryPort {
        val dir = Files.createTempDirectory("hukori-gesture-runtime-test-").toFile()
        val saved = CopyOnWriteArrayList<Pair<Int, GestureMetadata>>()
        val packets = CopyOnWriteArrayList<List<GesturePacket>>()
        var playback: File? = null
        var invalidPlayback = false
        var saveFails = false
        override fun temporary(user: Int) = File.createTempFile("capture-", ".hkg", dir)
        private fun metadata(file: File, name: String): GestureMetadata {
            val summary = file.inputStream().use(GestureCodec::validate)
            return GestureMetadata("gesture-id", name, MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) },
                file.length(), summary.durationMs, summary.samples, summary.events, summary.segments, summary.geometry, 0, summary.truncated, summary.reason)
        }
        override fun save(user: Int, name: String, file: File): GestureMetadata {
            if (saveFails) error("disk commit failed")
            val all = mutableListOf<GesturePacket>()
            GestureCodec.Reader(file.inputStream()).use { reader -> while (true) all += reader.next() ?: break }
            packets += all
            return metadata(file, name).also { saved += user to it }
        }
        fun fixture(packets: List<GesturePacket>) {
            playback = File(dir, "fixture.hkg").also { file -> file.outputStream().use { output ->
                GestureCodec.Writer(output).use { writer -> packets.forEach(writer::append) }
            } }
        }
        override fun materialize(user: Int, id: String): Pair<GestureMetadata, File> {
            val original = requireNotNull(playback)
            val metadata = metadata(original, "fixture")
            val file = temporary(user); original.copyTo(file, overwrite = true)
            if (invalidPlayback) file.writeBytes(file.readBytes().dropLast(1).toByteArray())
            return metadata to file
        }
        fun noTemporaryFiles() = dir.listFiles().orEmpty().all { it == playback }
    }
    private inner class Harness(limits: GestureRecordingLimits = GestureRecordingLimits(), inputPort: InputPort? = null) : AutoCloseable {
        val platform = Platform()
        val library = Library()
        val user = AtomicInteger(0)
        val inputs = InputRuntime(inputPort ?: object : InputPort { override fun open(spec: InputActionSpec, token: RunToken): InputSession = error("unexpected native input") })
        val runtime = GestureRuntime(inputs, platform, library, user::get, limits)
        fun start(armed: Boolean = false, parent: RunToken = RunToken()) = runtime.execute(GestureSpec(GestureCapabilities.START), parent, armed)
        fun stop(id: String = "", save: Boolean = true) = runtime.execute(GestureSpec(GestureCapabilities.STOP, sessionId = id, save = save))
        fun feed(m: GestureMotion, g: GestureGeometry = geometry) = requireNotNull(platform.sink).motion(m, g)
        fun tap() { feed(motion(0, 100)); feed(motion(1, 110)) }
        fun play(fit: GestureFit = GestureFit.ORIGINAL, speed: Double = 1.0) = runtime.execute(GestureSpec(GestureCapabilities.PLAY, gestureId = "gesture-id", fit = fit, speed = speed))
        fun fixture(vararg events: GestureMotion) = library.fixture(listOf(GesturePacket.Geometry(geometry)) + events.map { GesturePacket.Motion(it) } + GesturePacket.End("STOPPED", false))
        override fun close() {
            platform.openGate?.countDown(); platform.closeGate?.countDown(); platform.closeFailures.set(0)
            runtime.close(); assertTrue("gesture retirement", runtime.awaitClosed(3000))
            inputs.close(); assertTrue("input retirement", inputs.awaitClosed(3000))
            assertTrue(library.noTemporaryFiles()); library.dir.deleteRecursively()
        }
    }
    @Test fun preparedConditionReadsActualStateWithoutPerMatchPreparationAndPropagatesFailure(): Unit = Harness().use { h ->
        val host = object : RuntimeHost {
            override val context: Any? = null
            override val process = "hukori-gesture-host-test"
            override val uid = 12345
            override fun snapshot() = RuleSnapshot()
            override fun update(change: (RuleSnapshot) -> RuleSnapshot) = Unit
            override fun workingDirectory() = h.library.dir.path
            override fun shell(node: ScriptNode, token: RunToken): ShellResult = error("unused")
        }
        val handlers = CapabilityHandlers(); h.runtime.register(handlers, host)
        val node = ScriptNode(provider = GestureCapabilities.RECORDING)
        h.platform.availabilityFailure = true
        assertThrows(IllegalStateException::class.java) { handlers.prepare(node) }
        h.platform.availabilityFailure = false
        requireNotNull(handlers.prepare(node)).use { prepared ->
            val count = h.platform.preparations.get()
            assertThrows(IllegalStateException::class.java) { prepared.execute(emptyMap(), RunToken().apply { executionScope = 1 }) }
            assertThrows(CancellationException::class.java) { prepared.execute(emptyMap(), RunToken().apply { executionScope = 0; cancelled = true }) }
            repeat(50) { assertEquals(false, prepared.execute(emptyMap(), RunToken().apply { executionScope = 0 })) }
            assertEquals(count, h.platform.preparations.get()); assertEquals(0, h.platform.opens.get())
            await(h.start(armed = true)); assertEquals(false, prepared.execute(emptyMap(), RunToken().apply { executionScope = 0 }))
            h.platform.sink!!.begin(); assertEquals(true, prepared.execute(emptyMap(), RunToken().apply { executionScope = 0 }))
            h.platform.closeGate = CountDownLatch(1)
            h.platform.sink!!.failure(IllegalStateException("display source lost")); await(h.platform.closeEntered)
            val stopped = h.stop(); h.platform.closeGate!!.countDown(); await(stopped)
            assertThrows(IllegalStateException::class.java) { prepared.execute(emptyMap(), RunToken().apply { executionScope = 0 }) }
        }
    }
    @Test fun startAcknowledgesRealReadinessAndDetachesFromItsActionToken() = Harness().use { h ->
        h.platform.openGate = CountDownLatch(1)
        val parent = RunToken(); val start = h.start(parent = parent)
        await(h.platform.ready); assertFalse(start.future.isDone); assertFalse(h.runtime.state().recording)
        h.platform.openGate!!.countDown(); val result = await(start)
        assertEquals("RECORDING", result["status"]); parent.cancelled = true
        assertTrue(h.runtime.state().recording)
        assertEquals(result["sessionId"], await(h.start())["sessionId"]); assertEquals(1, h.platform.opens.get())
        h.tap(); val saved = await(h.stop(result["sessionId"] as String))
        assertEquals("SAVED", saved["status"]); assertEquals("gesture-id", saved["gestureId"])
        assertEquals(10L, saved["durationMs"]); assertFalse(h.runtime.state().recording)
        assertEquals(1, h.library.saved.size); assertTrue(h.library.noTemporaryFiles())
    }
    @Test fun toggleIsAtomicAndStaleStopCannotAffectTheNextSession() = Harness().use { h ->
        h.platform.openGate = CountDownLatch(1)
        val first = h.runtime.execute(GestureSpec(GestureCapabilities.TOGGLE))
        await(h.platform.ready)
        assertThrows(IllegalStateException::class.java) { h.runtime.execute(GestureSpec(GestureCapabilities.TOGGLE)) }
        h.platform.openGate!!.countDown(); val id = await(first)["sessionId"] as String
        h.tap(); assertEquals("SAVED", await(h.runtime.execute(GestureSpec(GestureCapabilities.TOGGLE)))["status"])
        await(h.start())
        assertThrows(IllegalStateException::class.java) { h.stop(id) }; assertTrue(h.runtime.state().recording)
        assertEquals("EMPTY", await(h.stop())["status"])
    }
    @Test fun armedClickRacingWithInitializationIsNotLostAndMidStrokeIsIgnored() = Harness().use { h ->
        h.platform.duringOpen = { it.begin() }
        assertEquals("RECORDING", await(h.start(armed = true))["status"])
        h.feed(motion(2, 101)); h.feed(motion(1, 102))
        assertEquals("EMPTY", await(h.stop())["status"])
        h.platform.duringOpen = null
        assertEquals("ARMED", await(h.start(armed = true))["status"]); assertFalse(h.runtime.state().recording)
        h.platform.sink!!.begin(); assertTrue(h.runtime.state().recording)
        h.tap(); assertEquals("SAVED", await(h.stop())["status"])
    }
    @Test fun cancellationBeforeReadinessRetainsReservationUntilPhysicalExit() = Harness().use { h ->
        h.platform.openGate = CountDownLatch(1); h.platform.closeGate = CountDownLatch(1)
        val token = RunToken(); val start = h.start(parent = token); await(h.platform.ready)
        token.cancelled = true; assertTrue(fails(start) is CancellationException)
        assertFalse(h.runtime.isIdle())
        assertThrows(IllegalStateException::class.java) { h.inputs.reserveRecording(0) }
        h.platform.openGate!!.countDown(); await(h.platform.closeEntered)
        val stopped = h.stop(); h.platform.closeGate!!.countDown(); await(stopped)
        val stale = h.platform.sink!!; await(h.start()); stale.motion(motion(0, 100), geometry)
        assertEquals("EMPTY", await(h.stop())["status"])
    }
    @Test fun boundariesCancelOnlyRemainingPointersAndPreserveSegments() = Harness().use { h ->
        await(h.start()); h.feed(motion(0, 100)); h.feed(motion(5 or (1 shl 8), 101, ids = listOf(2, 7)))
        h.feed(motion(6 or (1 shl 8), 102, ids = listOf(2, 7)))
        h.platform.sink!!.boundary(geometry)
        h.feed(motion(2, 103)) // An excluded control stroke cannot resume with MOVE.
        val rotated = GestureGeometry(200, 100, 1)
        h.feed(motion(0, 110, 110), rotated); h.feed(motion(1, 120, 110), rotated)
        val result = await(h.stop()); assertEquals("SAVED", result["status"])
        val all = h.library.packets.single(); val cancel = all.filterIsInstance<GesturePacket.Motion>().single { it.value.phase == 3 }.value
        assertEquals(listOf(2), cancel.pointers.map { it.id }); assertEquals(2, h.library.saved.single().second.segments)
    }
    @Test fun syntheticBoundarySamplesCountTowardTheSameBudget() = Harness(GestureRecordingLimits(samples = 5)).use { h ->
        h.platform.closeGate = CountDownLatch(1)
        await(h.start()); h.feed(motion(0, 100)); h.platform.sink!!.boundary(geometry)
        h.feed(motion(0, 102, 102)); h.platform.sink!!.boundary(geometry)
        h.feed(motion(0, 104, 104)) // Needs DOWN + final CANCEL, but only one sample remains.
        await(h.platform.closeEntered); val stopped = h.stop(); h.platform.closeGate!!.countDown()
        val result = await(stopped); assertEquals("SAMPLE_LIMIT", result["reason"]); assertEquals(true, result["truncated"])
        assertEquals(4, result["samples"]); assertEquals("SAVED", result["status"])
    }
    @Test fun queueOverflowStopsWithAValidPrefixInsteadOfSilentlyDropping() = Harness(GestureRecordingLimits(queueBytes = 1024)).use { h ->
        h.platform.openGate = CountDownLatch(1); h.platform.closeGate = CountDownLatch(1)
        val started = h.start(); await(h.platform.ready)
        // Completion runs on the writer thread, deliberately preventing drain until this bounded burst exits.
        val burst = started.future.thenRun { h.feed(motion(0, 100)); h.feed(motion(2, 101)); h.feed(motion(2, 102)) }
        h.platform.openGate!!.countDown(); burst.get(3, TimeUnit.SECONDS); await(h.platform.closeEntered)
        val stopped = h.stop(); h.platform.closeGate!!.countDown()
        val result = await(stopped); assertEquals("QUEUE_LIMIT", result["reason"]); assertEquals(true, result["truncated"])
        assertEquals(3, result["samples"]); assertEquals(3, h.library.packets.single().filterIsInstance<GesturePacket.Motion>().size)
    }
    @Test fun oneShotDeadlineAndUserChangeKeepTheOriginalOwner() = Harness(GestureRecordingLimits(durationMs = 100)).use { h ->
        h.platform.closeGate = CountDownLatch(1)
        await(h.start()); h.tap(); await(h.platform.closeEntered)
        val stopped = h.stop(); h.platform.closeGate!!.countDown()
        assertEquals("TIME_LIMIT", await(stopped)["reason"])
        await(h.start()); h.tap(); h.user.set(1); h.runtime.reset()
        await(h.platform.closeEntered)
        // A new user never sees the old recording as its own.
        assertFalse(h.runtime.state().recording)
    }
    @Test fun sourceFailureSavesAnExplicitlyTruncatedPrefixAndUnavailableIsNotIdle(): Unit = Harness().use { h ->
        h.platform.availabilityFailure = true
        assertThrows(IllegalStateException::class.java) { h.runtime.state() }
        h.platform.availabilityFailure = false; h.platform.closeGate = CountDownLatch(1)
        await(h.start()); h.feed(motion(0, 100)); h.platform.sink!!.failure(IllegalStateException("display removed"))
        await(h.platform.closeEntered); val stop = h.stop(); h.platform.closeGate!!.countDown()
        val saved = await(stop); assertEquals("SOURCE_FAILED", saved["reason"]); assertEquals("SAVED", saved["status"])
        assertEquals(true, saved["truncated"]); assertEquals("FAILED", h.runtime.state().phase)
        await(h.start()); assertEquals("RECORDING", h.runtime.state().phase); await(h.stop())
    }
    @Test fun partialInitializationAndUnregisterFailureStayOwnedUntilExplicitRetry() = Harness().use { h ->
        h.platform.partialFailure = true; h.platform.closeFailures.set(1)
        assertTrue(fails(h.start()).message!!.contains("window initialization failed"))
        await(h.platform.closeEntered)
        // Request STOP joins the first cleanup if it has not finished, or explicitly retries its failed owner.
        runCatching { h.stop().future.get(3, TimeUnit.SECONDS) }
        if (!h.runtime.isIdle()) await(h.stop())
        assertEquals(2, h.platform.closes.get()); assertTrue(h.runtime.isIdle())
        assertTrue(h.library.saved.isEmpty())
    }
    @Test fun cleanupRetryNeverCommitsTheSameRecordingTwice() = Harness().use { h ->
        h.platform.closeFailures.set(1); await(h.start()); h.tap()
        assertTrue(fails(h.stop()).message!!.contains("unregister")); assertFalse(h.runtime.isIdle())
        assertEquals(1, h.library.saved.size)
        assertEquals("SAVED", await(h.stop())["status"]); assertEquals(1, h.library.saved.size)
    }
    @Test fun emptyDiscardAndSaveFailureDoNotPublishAnEntry() = Harness().use { h ->
        await(h.start()); assertEquals("EMPTY", await(h.stop())["status"])
        await(h.start()); h.tap(); assertEquals("DISCARDED", await(h.stop(save = false))["status"])
        h.library.saveFails = true; await(h.start()); h.tap(); assertTrue(fails(h.stop()).message!!.contains("commit failed"))
        assertTrue(h.library.saved.isEmpty()); assertTrue(h.library.noTemporaryFiles())
    }
    @Test fun playbackPreservesHistoryAndScalesDownTimeWithoutAccumulatingInjectionDelay() = Harness().use { h ->
        h.fixture(motion(0, 0, 0), motion(5 or (1 shl 8), 2, 0, listOf(2, 7)),
            motion(2, 8, 0, listOf(2, 7), listOf(4, 6)), motion(6 or (1 shl 8), 10, 0, listOf(2, 7)), motion(1, 12, 0))
        h.platform.send = { h.platform.clock.addAndGet(100); true }
        assertEquals("ACCEPTED", await(h.play(speed = 2.0))["status"])
        val events = h.platform.motions
        assertEquals(listOf(1000L, 1001L, 1004L, 1005L, 1006L), events.map { it.timeMs })
        assertTrue(events.all { it.downMs == 1000L }); assertEquals(listOf(1002L, 1003L, 1004L), events[2].samples.map { it.timeMs })
        assertEquals(listOf(0, 5, 2, 6, 1), events.map { it.phase }); assertTrue(h.library.noTemporaryFiles())
    }
    @Test fun playbackWaitsForChordRetirementAcrossCancelledInputAndOtherDisplaysRemainIndependent() {
        val retiring = CountDownLatch(1)
        val retired = CompletableDeferred<Unit>()
        val keys = CopyOnWriteArrayList<ChordKeyEvent>()
        val ordinaryOpens = AtomicInteger()
        val port = object : InputPort {
            override fun open(spec: InputActionSpec, token: RunToken): InputSession {
                ordinaryOpens.incrementAndGet(); error("cancelled input must never open")
            }
            override fun openChord(spec: KeyChordActionSpec, token: RunToken) = object : KeyChordSession {
                override fun uptimeMillis() = 1L
                override fun send(event: ChordKeyEvent): Boolean { keys += event; return true }
                override suspend fun awaitRetired() { retiring.countDown(); retired.await() }
            }
        }
        Harness(inputPort = port).use { h ->
            try {
                h.fixture(motion(0, 0, 0), motion(1, 1, 0))
                val chord = h.inputs.execute(KeyChordActionSpec(holdMs = "0"), RunToken())
                await(retiring)
                assertThrows(IllegalStateException::class.java) { h.start() }
                assertFalse(h.runtime.state().recording)
                val cancelled = RunToken()
                val skipped = h.inputs.execute(InputActionSpec(InputActions.TEXT, InputMethod.CONNECTION,
                    InputTargetSpec(), text = "cancelled"), cancelled)
                val playback = h.play()
                cancelled.cancelled = true
                assertTrue(fails(skipped) is CancellationException)
                val independent = h.inputs.executeOnDisplay(1, RunToken()) { _, _ -> "independent" }
                assertEquals("independent", independent.future.get(3, TimeUnit.SECONDS))
                assertFalse(chord.future.isDone); assertFalse(playback.future.isDone)
                assertEquals(0, h.platform.playbackOpens.get()); assertEquals(0, ordinaryOpens.get())
                assertEquals(listOf(true, true, false, false), keys.map { it.down })
                assertEquals(keys.take(2).map { it.keyCode }.reversed(), keys.drop(2).map { it.keyCode })
                retired.complete(Unit)
                assertEquals("DISPATCHED", await(chord)["status"])
                assertEquals("ACCEPTED", await(playback)["status"])
                assertEquals(1, h.platform.playbackOpens.get()); assertEquals(0, ordinaryOpens.get())
                assertEquals(listOf(0, 1), h.platform.motions.map { it.phase })
            } finally { retired.complete(Unit) }
        }
    }
    @Test fun recordingRejectsChordNativeAndReplayEntryPointsOnlyOnItsDisplay() = Harness().use { h ->
        await(h.start())
        assertTrue(h.runtime.state().recording)
        assertThrows(IllegalStateException::class.java) {
            h.inputs.execute(KeyChordActionSpec(holdMs = "0"), RunToken())
        }
        assertThrows(IllegalStateException::class.java) {
            h.inputs.execute(InputActionSpec(InputActions.CLICK, InputMethod.NODE, InputTargetSpec()), RunToken())
        }
        h.fixture(motion(0, 0, 0), motion(1, 1, 0))
        assertThrows(IllegalStateException::class.java) { h.play() }
        assertEquals("independent", h.inputs.executeOnDisplay(1, RunToken()) { _, _ -> "independent" }
            .future.get(3, TimeUnit.SECONDS))
        assertEquals(0, h.platform.playbackOpens.get())
        await(h.stop(save = false))
        assertFalse(h.runtime.state().recording)
        assertEquals("ACCEPTED", await(h.play())["status"])
    }
    @Test fun physicalTouchCancelsAndInputLaneWaitsForTheBlockedCallAndCancel() = Harness().use { h ->
        h.fixture(motion(0, 0, 0), motion(1, 10, 0))
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val next = CountDownLatch(1)
        h.platform.send = { m -> if (m.phase == 0) { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }; true }
        try {
            val action = h.play(); await(entered); h.platform.touch!!.invoke(); assertTrue(fails(action) is CancellationException)
            val successor = h.inputs.executeOnDisplay(0, RunToken()) { _, _ -> next.countDown(); "next" }
            assertEquals(1L, next.count); assertFalse(h.runtime.isIdle())
            h.runtime.close(); assertFalse(h.runtime.awaitClosed(1)); assertFalse(h.platform.platformClosed)
            release.countDown(); assertEquals("next", successor.future.get(3, TimeUnit.SECONDS))
            await(h.platform.playbackClosed); assertEquals(listOf(0, 3), h.platform.motions.map { it.phase })
            assertTrue(h.runtime.awaitClosed(3000))
        } finally { release.countDown() }
    }
    @Test fun preflightAndFirstGeometryMismatchNeverInject() = Harness().use { h ->
        h.fixture(motion(0, 0, 0), motion(1, 1, 0)); h.library.invalidPlayback = true
        fails(h.play()); assertEquals(0, h.platform.playbackOpens.get())
        h.library.invalidPlayback = false; h.platform.display = GestureGeometry(200, 100, 1)
        assertTrue(fails(h.play()).message!!.contains("GEOMETRY_MISMATCH")); await(h.platform.playbackClosed)
        assertTrue(h.platform.motions.isEmpty())
    }
    @Test fun laterGeometryWaitsForAnEventAndRebasesOnlyThePause() = Harness().use { h ->
        val rotated = GestureGeometry(200, 100, 1)
        h.library.fixture(listOf(GesturePacket.Geometry(geometry), GesturePacket.Motion(motion(0, 0, 0)),
            GesturePacket.Motion(motion(1, 2, 0)), GesturePacket.Geometry(rotated),
            GesturePacket.Motion(motion(0, 4, 4)), GesturePacket.Motion(motion(1, 6, 4)), GesturePacket.End("STOPPED", false)))
        val action = h.play(); await(h.platform.waitingGeometry)
        assertFalse(action.future.isDone); h.platform.clock.addAndGet(50); h.platform.display = rotated; h.platform.changed.complete(Unit)
        assertEquals("ACCEPTED", await(action)["status"])
        assertEquals(listOf(1000L, 1002L, 1054L, 1056L), h.platform.motions.map { it.timeMs })
    }
    @Test fun rejectedMoveReleasesOnlyRemainingContacts() = Harness().use { h ->
        h.fixture(motion(0, 0, 0), motion(5 or (1 shl 8), 1, 0, listOf(2, 7)),
            motion(6 or (1 shl 8), 2, 0, listOf(2, 7)), motion(2, 3, 0), motion(1, 4, 0))
        h.platform.send = { it.phase != 2 }
        assertTrue(fails(h.play()).message!!.contains("INJECTION_REJECTED")); await(h.platform.playbackClosed)
        val cancel = h.platform.motions.last(); assertEquals(3, cancel.phase); assertEquals(listOf(2), cancel.pointers.map { it.id })
    }
}
