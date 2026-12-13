package com.hewei.hukori.hook

import com.hewei.hukori.ipc.IHukoriPanelHost
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.RunToken
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class NotificationPanelConnectionTest {
    private class Host : IHukoriPanelHost.Stub() {
        override fun readTile(userId: Int, tileSpec: String): Int = error("not a tile test")
        override fun clickTile(userId: Int, tileSpec: String): Unit = error("not a tile test")
        var state = NotificationPanelState(0, 11, 1)
        var controls = 0
        var during: (() -> Unit)? = null
        var badSession = false
        var duringRead: (() -> Unit)? = null
        override fun read(user: Int): String { duringRead?.invoke(); return Wire.json.encodeToString(state) }
        override fun control(user: Int, provider: String, session: Long): String {
            controls++; during?.invoke()
            state = state.copy(sequence = state.sequence + 1, session = if (badSession) 12 else session)
            return Wire.json.encodeToString(NotificationPanelReply("SUBMITTED", state))
        }
        override fun prepareReplay(user: Int, key: String, time: Long, token: String) = Unit
        override fun cancelReplay(token: String) = Unit
    }
    private val plan = NotificationPanels.parse(ScriptNode(provider = NotificationPanels.QS_OPEN))
    @Test fun nullableStateSurvivesWireAndDuplicateAttachmentDoesNotReconnect() {
        var connections = 0; val link = NotificationPanelConnection { connections++ }; val host = Host()
        link.attach(host); link.attach(host)
        assertEquals(1, connections); assertNull(link.read(0).quickSettingsOpen)
        val result = link.execute(0, plan, RunToken()) as Map<*, *>
        assertEquals("SUBMITTED", result["status"]); assertNull(result["notificationOpen"])
        link.close(); assertFalse(link.ready)
    }
    @Test fun peerReplacementDuringActionIsUnknownWithoutRetry() {
        val link = NotificationPanelConnection {}; val old = Host(); val next = Host()
        link.attach(old); old.during = { link.attach(next) }
        assertThrows(IllegalStateException::class.java) { link.execute(0, plan, RunToken()) }
        assertEquals(1, old.controls); assertEquals(0, next.controls)
        link.detach(old); assertTrue(link.ready); link.close()
    }
    @Test fun invalidUserOrGenerationNeverBecomesAConfirmedResult() {
        val link = NotificationPanelConnection {}; val host = Host(); link.attach(host)
        assertThrows(IllegalArgumentException::class.java) { link.read(10) }
        assertEquals(0, host.controls)
        host.badSession = true
        assertThrows(IllegalStateException::class.java) { link.execute(0, plan, RunToken()) }
        assertEquals(1, host.controls); link.close()
    }
    @Test fun peerReplacementDuringReadPreventsControlOnRetiredEndpoint() {
        val link = NotificationPanelConnection {}; val old = Host(); val next = Host()
        link.attach(old); old.duringRead = { link.attach(next) }
        assertThrows(IllegalStateException::class.java) { link.execute(0, plan, RunToken()) }
        assertEquals(0, old.controls); assertEquals(0, next.controls)
        link.close()
    }


    @Test fun closeDuringReadPreventsControlOnRetiredEndpoint() {
        val link = NotificationPanelConnection {}; val host = Host(); link.attach(host)
        host.duringRead = link::close
        assertThrows(IllegalStateException::class.java) { link.execute(0, plan, RunToken()) }
        assertEquals(0, host.controls)
    }

    @Test fun invalidReadSequencePreventsControlSubmission() {
        val link = NotificationPanelConnection {}; val host = Host(); link.attach(host)
        host.state = host.state.copy(sequence = -1)
        assertThrows(IllegalArgumentException::class.java) { link.execute(0, plan, RunToken()) }
        assertEquals(0, host.controls); link.close()
    }
}
