package com.hewei.hukori.runtime

import com.hewei.hukori.model.KeyWindowChange
import org.junit.Assert.*
import org.junit.Test

class KeyInputCaptureTest {
    private val released=ArrayList<String>()
    private val replayed=ArrayList<String>()
    private fun capture(capacity:Int=8)=KeyInputCapture<String>({"copy:$it"},{released.add(it)},{frames->replayed.addAll(frames.map{it.event});true},capacity)
    @Test fun matchedClickConsumesCopiesAndPreservesCallerOwnership() {
        val c=capture();c.reserve(1,500,KeyWindowChange.CANCEL);assertTrue(c.buffer("down",setOf(1),0,0,true));c.consume(setOf(1));
        assertTrue(c.buffer("up",setOf(1),50,0,true));c.end(1);assertEquals(listOf("copy:down"),released);assertTrue(replayed.isEmpty());assertEquals(0,c.retained)
    }
    @Test fun timeoutRestoresAndLateMatchCannotConsume() {
        val c=capture();c.reserve(1,500,KeyWindowChange.CANCEL);c.buffer("down",setOf(1),0,0,true);c.expire(500)
        assertEquals(listOf("copy:down"),replayed);assertFalse(c.consume(setOf(1)));assertFalse(c.reserve(1,1000,KeyWindowChange.CANCEL));assertFalse(c.held(1))
    }
    @Test fun bufferPressureRestoresInOrder() {
        val c=capture(2);c.reserve(1,500,KeyWindowChange.CANCEL);c.buffer("down",setOf(1),0,0,true);c.buffer("repeat",setOf(1),40,0,true)
        assertTrue(c.buffer("up",setOf(1),80,0,true));assertEquals(listOf("copy:down","copy:repeat","copy:up"),replayed);assertEquals(1,c.overflow)
    }
    @Test fun sharedFocusBufferUsesCancelPreference() {
        val c=capture();c.reserve(1,500,KeyWindowChange.REPLAY);c.reserve(2,500,KeyWindowChange.CANCEL)
        c.buffer("mouse",setOf(1,2),0,0,false);c.focusChanged();assertTrue(replayed.isEmpty());assertEquals(listOf("copy:mouse"),released)
    }
    @Test fun failedDispatchCanRestoreInsteadOfLosingInput() {
        val c=capture();c.reserve(1,500,KeyWindowChange.REPLAY);c.buffer("down",setOf(1),0,0,true);c.buffer("up",setOf(1),50,0,true)
        c.reconcile(emptyList(),50);assertEquals(listOf("copy:down","copy:up"),replayed)
    }
    @Test fun rejectedReplayReleasesExactlyOnce() {
        val c=KeyInputCapture<String>({it},{released.add(it)},{false});c.reserve(1,500,KeyWindowChange.CANCEL);c.buffer("down",setOf(1),0,0,true)
        c.restoreAll();c.close();assertEquals(listOf("down"),released);assertEquals(1,c.replayRejected)
    }
    @Test fun replayPressureKeepsOwnedFramesUntilARealCompletionNotification() {
        var ready=false
        val c=KeyInputCapture<String>({it},{released.add(it)},{frames->if(ready){replayed.addAll(frames.map{it.event});true}else false})
        c.reserve(1,500,KeyWindowChange.CANCEL);c.buffer("down",setOf(1),0,0,true);c.buffer("up",setOf(1),50,0,true)
        c.restoreAll();c.end(1)
        assertEquals(2,c.retained);assertTrue(released.isEmpty());assertTrue(replayed.isEmpty())
        ready=true;c.replayAvailable()
        assertEquals(listOf("down","up"),replayed);assertEquals(0,c.retained);assertEquals(0,c.trackedCount)
        c.close();assertTrue(released.isEmpty())
    }
    @Test fun pointerDispositionSurvivesButtonReleaseUntilTheTrailingFullStateFrame() {
        val frames=ArrayList<KeyInputCapture.Frame<String>>()
        val c=KeyInputCapture<String>({it},{released.add(it)},{frames.addAll(it);true})
        c.reserve(1,500,KeyWindowChange.CANCEL);c.passthrough(2);c.pin(1)
        c.buffer("down",setOf(1,2),0,0,false,mapOf(1 to 1L))
        c.consume(setOf(1));c.buffer("button-release",setOf(1,2),20,0,false,mapOf(1 to 1L));c.end(1)
        assertTrue(c.tracked(1))
        c.buffer("up",setOf(2),20,0,false,mapOf(1 to 1L),initialButtons=1)
        assertEquals(listOf(1,1,1),frames.map{it.suppressedButtons})
        c.unpin(1);c.end(2);assertEquals(0,c.trackedCount)
    }
    @Test fun sourceReplacementCancelsRestoredHeldInputsAsWellAsWaitingOnes() {
        val c=capture();c.passthrough(1);c.buffer("down",setOf(1),0,0,true)
        c.cancelAll();assertTrue(c.buffer("up",setOf(1),50,0,true));c.end(1)
        assertEquals(listOf("copy:down"),replayed);assertEquals(0,c.trackedCount)
    }
}
