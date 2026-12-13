package com.hewei.hukori.hook

import android.os.Handler
import android.os.HandlerThread
import com.android.systemui.qs.tileimpl.QSTileImpl
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.objectweb.asm.*
import org.objectweb.asm.Opcodes.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class QuickSettingsLegacyTileAccessTest {
    @Test fun actualMemberAdapterWaitsForRefreshAndClickDispatchAndPreservesForeignListener() {
        val worker = HandlerThread("hukori-tile-test-worker").apply { start() }
        val ui = HandlerThread("hukori-tile-test-ui").apply { start() }
        val work = QuickSettingsTileWork()
        try {
            val tile = QSTileImpl(Handler(worker.looper), Handler(ui.looper))
            val foreign = Any(); tile.mListeners += foreign
            val access = QuickSettingsLegacyTileAccess(SystemBarMembers(javaClass.classLoader!!))
            assertTrue(access.matches(tile))
            val request = work.submit(access.plan(tile, {}, submitOnUi = { tile.click() }, perform = { tile.state }))
            repeat(8) { shadowOf(worker.looper).idle(); shadowOf(ui.looper).idle() }
            assertEquals(1, request.result.get())
            assertTrue(tile.refreshes >= 2); assertEquals(1, tile.clicks)
            assertTrue(tile.events.indexOf("resumed") < tile.events.indexOf("wrapper"))
            assertTrue(tile.events.indexOf("handled") < tile.events.indexOf("release"))
            assertEquals(setOf(foreign), tile.mListeners); assertTrue(work.idle)
        } finally {
            work.close()
            worker.quitSafely(); ui.quitSafely()
            worker.join(1000); ui.join(1000)
            assertFalse(worker.isAlive); assertFalse(ui.isAlive)
        }
    }
    @Test fun sourceIdentityFailureUndoesOnlyOwnTokenWithoutRunningClick() {
        val worker = HandlerThread("hukori-tile-failed-worker").apply { start() }
        val ui = HandlerThread("hukori-tile-failed-ui").apply { start() }
        val work = QuickSettingsTileWork()
        try {
            val tile = QSTileImpl(Handler(worker.looper), Handler(ui.looper))
            val foreign = Any(); tile.mListeners += foreign
            val access = QuickSettingsLegacyTileAccess(SystemBarMembers(javaClass.classLoader!!))
            var checks = 0
            val request = work.submit(access.plan(tile, {
                checks++; if (checks > 1) error("user replaced")
            }, submitOnUi = { tile.click() }, perform = { tile.state }))
            repeat(8) { shadowOf(worker.looper).idle(); shadowOf(ui.looper).idle() }
            assertTrue(request.result.isCompletedExceptionally)
            assertEquals(0, tile.clicks); assertEquals(setOf(foreign), tile.mListeners); assertTrue(work.idle)
        } finally {
            work.close(); worker.quitSafely(); ui.quitSafely()
            worker.join(1000); ui.join(1000)
            assertFalse(worker.isAlive); assertFalse(ui.isAlive)
        }
    }
    @Test fun optimizedStaticNestBridgeIsCalledOnWorkerAndReleasesOnlyOwnedToken() {
        val binaryName = "com.android.systemui.qs.tileimpl.QSTileImpl"
        val className = binaryName.replace('.', '/')
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
        writer.visit(V17, ACC_PUBLIC, className, null, "java/lang/Object", null)
        for ((field, descriptor) in listOf("mHandler" to "Landroid/os/Handler;", "mUiHandler" to "Landroid/os/Handler;",
            "mListeners" to "Ljava/util/Set;", "onRefresh" to "Ljava/lang/Runnable;")) {
            writer.visitField(ACC_PUBLIC, field, descriptor, null, null).visitEnd()
        }
        writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode(); visitVarInsn(ALOAD,0); visitMethodInsn(INVOKESPECIAL,"java/lang/Object","<init>","()V",false)
            visitInsn(RETURN); visitMaxs(0,0); visitEnd()
        }
        writer.visitMethod(ACC_PUBLIC or ACC_STATIC or ACC_SYNTHETIC, "-\$\$Nest\$mhandleSetListeningInternal",
            "(L$className;Ljava/lang/Object;Z)V", null, null).apply {
            visitCode()
            visitVarInsn(ALOAD,0); visitFieldInsn(GETFIELD,className,"mHandler","Landroid/os/Handler;")
            visitMethodInsn(INVOKEVIRTUAL,"android/os/Handler","getLooper","()Landroid/os/Looper;",false)
            visitMethodInsn(INVOKESTATIC,"android/os/Looper","myLooper","()Landroid/os/Looper;",false)
            visitMethodInsn(INVOKESTATIC,"org/junit/Assert","assertSame","(Ljava/lang/Object;Ljava/lang/Object;)V",false)
            visitVarInsn(ALOAD,0);visitFieldInsn(GETFIELD,className,"mListeners","Ljava/util/Set;");visitVarInsn(ALOAD,1)
            val remove = Label(); val done = Label()
            visitVarInsn(ILOAD,2); visitJumpInsn(IFEQ,remove)
            visitMethodInsn(INVOKEINTERFACE,"java/util/Set","add","(Ljava/lang/Object;)Z",true);visitJumpInsn(GOTO,done)
            visitLabel(remove);visitMethodInsn(INVOKEINTERFACE,"java/util/Set","remove","(Ljava/lang/Object;)Z",true)
            visitLabel(done);visitInsn(POP);visitInsn(RETURN);visitMaxs(0,0);visitEnd()
        }
        writer.visitMethod(ACC_PUBLIC,"handleRefreshState","(Ljava/lang/Object;)V",null,null).apply {
            visitCode();visitVarInsn(ALOAD,0);visitFieldInsn(GETFIELD,className,"onRefresh","Ljava/lang/Runnable;")
            visitMethodInsn(INVOKEINTERFACE,"java/lang/Runnable","run","()V",true);visitInsn(RETURN);visitMaxs(0,0);visitEnd()
        }
        writer.visitEnd()
        val loader = object : ClassLoader(javaClass.classLoader) {
            fun define(): Class<*> = writer.toByteArray().let { defineClass(binaryName,it,0,it.size) }
        }
        val type = loader.define(); val tile = type.getConstructor().newInstance()
        val worker = HandlerThread("hukori-nest-worker").apply { start() }
        val ui = HandlerThread("hukori-nest-ui").apply { start() }
        val work = QuickSettingsTileWork()
        val foreign = Any(); val listeners = mutableSetOf(foreign); var refreshed = false
        try {
            type.getField("mHandler").set(tile,Handler(worker.looper));type.getField("mUiHandler").set(tile,Handler(ui.looper))
            type.getField("mListeners").set(tile,listeners)
            type.getField("onRefresh").set(tile,Runnable { refreshed = true })
            val access = QuickSettingsLegacyTileAccess(SystemBarMembers(loader))
            val request = work.submit(access.plan(tile, {}, perform = { assertTrue(refreshed); 2 }))
            repeat(8) { shadowOf(worker.looper).idle();shadowOf(ui.looper).idle() }
            assertEquals(2,request.result.get());assertEquals(setOf(foreign),listeners);assertTrue(work.idle)
        } finally {
            work.close();worker.quitSafely();ui.quitSafely();worker.join(1000);ui.join(1000)
            assertFalse(worker.isAlive);assertFalse(ui.isAlive)
        }
    }

    @Test fun partialRemovalFailureCannotBecomeSuccessfulNoOpCleanupOnExplicitRetry() {
        val worker = HandlerThread("hukori-tile-release-worker").apply { start() }
        val ui = HandlerThread("hukori-tile-release-ui").apply { start() }
        var leases = 0
        val work = QuickSettingsTileWork({ leases++; AutoCloseable { leases-- } })
        try {
            val tile = QSTileImpl(Handler(worker.looper), Handler(ui.looper))
            tile.releaseFailureAfterRemoval = true
            val access = QuickSettingsLegacyTileAccess(SystemBarMembers(javaClass.classLoader!!))
            val request = work.submit(access.plan(tile, {}, perform = { tile.state }))
            repeat(8) { shadowOf(worker.looper).idle(); shadowOf(ui.looper).idle() }
            assertTrue(request.result.isCompletedExceptionally); assertTrue(tile.mListeners.isEmpty())
            assertFalse(work.idle); assertEquals(1, leases)
            assertEquals(1, tile.events.count { it == "release" })
            work.close()
            repeat(8) { shadowOf(worker.looper).idle(); shadowOf(ui.looper).idle() }
            assertFalse(work.idle); assertFalse(work.awaitClosed(1)); assertEquals(1, leases)
            assertEquals(1, tile.events.count { it == "release" })
            assertFalse("No lifecycle-stop notification was observed", "stopped" in tile.events)
        } finally {
            // Fixture failure intentionally remains unconfirmed; only these owned test threads end.
            worker.quitSafely(); ui.quitSafely(); worker.join(1000); ui.join(1000)
            assertFalse(worker.isAlive); assertFalse(ui.isAlive)
        }
    }

}
