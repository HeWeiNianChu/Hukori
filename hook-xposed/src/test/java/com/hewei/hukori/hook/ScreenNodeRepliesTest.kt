package com.hewei.hukori.hook

import com.hewei.hukori.runtime.RunToken
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class ScreenNodeRepliesTest {
    private data class Node(val id: Long, val bytes: Long = 10, var released: Int = 0)
    private fun release(node: Node) { node.released++; check(node.released == 1) }
    private fun buffer(nodes: Int = 256, bytes: Long = 1024) = ScreenNodeBuffer<Node>({ it.id }, { it.bytes }, ::release, nodes, bytes)
    @Test fun primaryNeedsNoPrefetchCompletionAndTailBelongsToCapture() {
        val buffer = buffer(); val reply = ScreenNodeReply(7, ::release, buffer)
        val primary = Node(1); val early = Node(2); val late = Node(3)
        reply.receive(listOf(early), 7, true); reply.receive(listOf(primary), 7)
        assertSame(primary, reply.await(RunToken(), 0).single())
        reply.receive(listOf(late), 7, true)
        assertSame(early, buffer.take(2)); release(early); release(primary)
        buffer.close(); reply.close(); assertEquals(1, late.released)
        val after = Node(4); reply.receive(listOf(after), 7, true); assertEquals(1, after.released)
    }
    @Test fun wrongIdsDuplicatePrimaryAndAbandonedRepliesAreReleasedExactlyOnce() {
        val reply = ScreenNodeReply<Node>(7, ::release, null)
        val wrong=Node(1);val first=Node(2);val duplicate=Node(3);val late=Node(4)
        reply.receive(listOf(wrong),8);reply.receive(listOf(first),7);reply.receive(listOf(duplicate),7)
        reply.close();reply.close();reply.receive(listOf(late),7)
        listOf(wrong,first,duplicate,late).forEach { assertEquals(1,it.released) }
    }
    @Test fun cancellationWakesPendingWaitAndLateReplyCannotRetainNodes() {
        val reply=ScreenNodeReply<Node>(7,::release,null);val token=RunToken()
        val started=CountDownLatch(1);val executor=Executors.newSingleThreadExecutor()
        try {
            val waiting=executor.submit<Boolean> { started.countDown();try { reply.await(token,TimeUnit.SECONDS.toNanos(10));false }
                catch(_:CancellationException){true} finally {reply.close()} }
            assertTrue(started.await(1,TimeUnit.SECONDS));token.cancelled=true
            assertTrue(waiting.get(1,TimeUnit.SECONDS))
            val late=Node(1);reply.receive(listOf(late),7);assertEquals(1,late.released)
            assertFalse(executor.submit<Boolean>{Thread.currentThread().isInterrupted}.get(1,TimeUnit.SECONDS))
        } finally {executor.shutdownNow()}
    }
    @Test fun timeoutAndCancelledCompletedReplyReleaseUnclaimedPrimary() {
        val timed=ScreenNodeReply<Node>(1,::release,null)
        assertThrows(TimeoutException::class.java){timed.await(RunToken(),0)};timed.close()
        val late=Node(1);timed.receive(listOf(late),1);assertEquals(1,late.released)
        val completed=ScreenNodeReply<Node>(2,::release,null);val node=Node(2);completed.receive(listOf(node),2)
        assertThrows(CancellationException::class.java){completed.await(RunToken().apply{cancelled=true},0)}
        completed.close();assertEquals(1,node.released)
    }
    @Test fun boundedBufferReplacesDuplicatesWithoutRecyclingRetainedIdentity() {
        val buffer=buffer(2,20);val first=Node(1);val replacement=Node(1);val second=Node(2);val excess=Node(3)
        buffer.offer(listOf(first,first,replacement,second,excess))
        assertEquals(1,first.released);assertEquals(0,replacement.released);assertEquals(1,excess.released)
        assertEquals(2,buffer.retainedNodes());assertEquals(20L,buffer.retainedBytes())
        buffer.close();buffer.close();assertEquals(1,replacement.released);assertEquals(1,second.released)
        val huge=Node(4,Long.MAX_VALUE);buffer.offer(listOf(huge));assertEquals(1,huge.released)
        assertEquals(0,buffer.retainedNodes());assertEquals(0L,buffer.retainedBytes())
    }
    @Test fun failuresReleaseAllOwnedCopiesAndDoNotReleaseBorrowedOriginals() {
        val borrowed=listOf(Node(1),Node(2),Node(3));val copies=ArrayList<Node>()
        assertThrows(IllegalStateException::class.java) {copyScreenNodes(borrowed,{ node ->
            check(node.id!=3L);Node(node.id).also{copies+=it}
        },::release)}
        borrowed.forEach{assertEquals(0,it.released)};copies.forEach{assertEquals(1,it.released)}
        val released=ArrayList<Long>();val buffer=ScreenNodeBuffer<Node>({it.id},{it.bytes},{released+=it.id;error("release failed")})
        buffer.offer(borrowed);buffer.close();assertEquals(listOf(1L,2L,3L),released)
    }
    @Test fun rootAliasKeepsFirstPrimaryAndReplacesOptionalDuplicateSafely() {
        val buffer=buffer();val root=Node(12);val duplicate=Node(12);val child=Node(13)
        assertSame(root,selectScreenNode(listOf(root,duplicate,child),Long.MAX_VALUE,true,{it.id},buffer,::release))
        release(root);assertSame(duplicate,buffer.take(12));release(duplicate);buffer.close();assertEquals(1,child.released)
    }
    @Test fun malformedPrimaryReleasesTheWholeBatch() {
        val buffer=buffer();val nodes=listOf(Node(1),Node(2))
        assertThrows(IllegalArgumentException::class.java){selectScreenNode(nodes,9,false,{throw IllegalArgumentException()},buffer,::release)}
        nodes.forEach{assertEquals(1,it.released)};assertEquals(0,buffer.retainedNodes())
    }
}
