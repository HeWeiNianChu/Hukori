package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class InputRuntimeTest {
    @Test fun closeWaitsForPhysicalSessionRetirementAndWorkerTermination() {
        val entered=CountDownLatch(1);val retired=CompletableDeferred<Unit>();val portClosed=CountDownLatch(1)
        val normal=Session()
        val session=object:InputSession by normal {
            override suspend fun text(method:InputMethod,text:String,operation:InputTextOperation,cursor:InputCursor,editorAction:String,restoreClipboard:Boolean,selectionLength:Int):Boolean {
                entered.countDown();awaitCancellation()
            }
            override suspend fun awaitRetired()=retired.await()
        }
        val port=object:InputPort {
            override fun open(spec:InputActionSpec,token:RunToken)=session
            override fun close() { portClosed.countDown() }
        }
        val runtime=InputRuntime(port)
        try {
            runtime.execute(spec(InputActions.TEXT,InputMethod.CONNECTION).copy(text="held"),RunToken())
            assertTrue(entered.await(2,TimeUnit.SECONDS));runtime.close()
            assertFalse(runtime.awaitClosed(1));assertEquals(1L,portClosed.count)
            retired.complete(Unit);assertTrue(runtime.awaitClosed(2000));assertEquals(0L,portClosed.count)
        } finally { retired.complete(Unit);runtime.close() }
    }
    private class Session(val methods:Set<InputMethod> = InputMethod.entries.toSet()):InputSession {
        override val target:InputNodeReference?=null
        override val bounds=ScreenRect(0,0,1000,2000)
        override val node:ScreenNode?=null
        val edits=CopyOnWriteArrayList<String>()
        override suspend fun edit(action:String):Boolean { edits+=action;return !reject }
        val motions=CopyOnWriteArrayList<InputMotion>();val texts=CopyOnWriteArrayList<String>();val actions=CopyOnWriteArrayList<Int>()
        val down=CountDownLatch(1);val closed=CountDownLatch(1);var reject=false;var failClose=false;var lastSelection=0
        override suspend fun available(method:InputMethod)=method in methods
        override fun refresh()=ScreenNode("1",1,1)
        override fun nodeAction(action:Int,arguments:Map<String,Any>):Boolean{actions+=action;return !reject}
        override suspend fun text(method:InputMethod,text:String,operation:InputTextOperation,cursor:InputCursor,editorAction:String,restoreClipboard:Boolean,selectionLength:Int):Boolean{
            texts+="$operation:$text:$cursor:$editorAction";lastSelection=selectionLength;return !reject
        }
        override fun canType(text:String)=text.all{it.code<128}
        override fun motion(action:InputMotion):Boolean{motions+=action;if(action.phase=="DOWN")down.countDown();return !reject || action.phase=="CANCEL"}
        override suspend fun scrollChanged(timeoutMs:Long)=true
        override fun armScroll(){}
        override fun close(){closed.countDown();if(failClose)error("cleanup failed")}
    }
    private fun port(session:Session)=object:InputPort{override fun open(spec:InputActionSpec,token:RunToken)=session}
    private fun await(action:PendingAction)=action.future.get(5,TimeUnit.SECONDS) as Map<*,*>
    private fun spec(provider:String,method:InputMethod)=InputActionSpec(provider,method,InputTargetSpec(),pressMs=1,durationMs=2,intervalMinMs=0,intervalMaxMs=0)
    @Test fun preservedClipboardInputRejectsPasteBeforeTextSubmission() {
        val session = Session()
        val runtime = InputRuntime(port(session))
        try {
            val failure = assertThrows(ExecutionException::class.java) {
                await(runtime.execute(spec(InputActions.TEXT, InputMethod.PASTE).copy(text = "held"),
                    RunToken(), preserveClipboard = true))
            }
            assertTrue(failure.cause is CapabilityUnavailable)
            assertTrue(session.texts.isEmpty())
            assertTrue(session.closed.await(2, TimeUnit.SECONDS))
        } finally { runtime.close(); assertTrue(runtime.awaitClosed(2000)) }
    }

    @Test fun preservedClipboardInputUsesOnlyConnectionOrSetText() {
        for (methods in listOf(setOf(InputMethod.CONNECTION, InputMethod.PASTE), setOf(InputMethod.SET_TEXT, InputMethod.PASTE))) {
            val session = Session(methods)
            val runtime = InputRuntime(port(session))
            try {
                await(runtime.execute(spec(InputActions.TEXT, InputMethod.AUTO).copy(text = "held"),
                    RunToken(), preserveClipboard = true))
                assertEquals(1, session.texts.size)
                assertTrue(session.closed.await(2, TimeUnit.SECONDS))
            } finally { runtime.close(); assertTrue(runtime.awaitClosed(2000)) }
        }
    }

    @Test fun preparedClipboardUsesConnectionThenPasteThenSetText() {
        val candidates = listOf(
            setOf(InputMethod.CONNECTION, InputMethod.PASTE, InputMethod.SET_TEXT) to InputMethod.CONNECTION,
            setOf(InputMethod.PASTE, InputMethod.SET_TEXT) to InputMethod.PASTE,
            setOf(InputMethod.SET_TEXT) to InputMethod.SET_TEXT,
        )
        for ((available, expected) in candidates) {
            val normal = Session(available)
            val methods = CopyOnWriteArrayList<InputMethod>()
            val session = object : InputSession by normal {
                override suspend fun prepareClipboardPaste() = InputMethod.PASTE in available
                override suspend fun pasteClipboard(expectedToken: String, text: String): Boolean {
                    assertEquals("written-token", expectedToken)
                    assertEquals("held", text)
                    methods += InputMethod.PASTE
                    return true
                }
                override suspend fun text(method: InputMethod, text: String, operation: InputTextOperation,
                    cursor: InputCursor, editorAction: String, restoreClipboard: Boolean, selectionLength: Int): Boolean {
                    methods += method
                    return true
                }
            }
            val runtime = InputRuntime(object : InputPort {
                override fun open(spec: InputActionSpec, token: RunToken) = session
            })
            try {
                await(runtime.execute(spec(InputActions.TEXT, InputMethod.AUTO).copy(text = "held", restoreClipboard = false),
                    RunToken(), clipboardToken = "written-token"))
                assertEquals(listOf(expected), methods)
            } finally { runtime.close(); assertTrue(runtime.awaitClosed(2000)) }
        }
    }

    @Test fun rejectedPreparedPasteIsNotRetriedWithSetText() {
        val normal = Session(setOf(InputMethod.PASTE, InputMethod.SET_TEXT))
        val pasted = AtomicInteger()
        val session = object : InputSession by normal {
            override suspend fun prepareClipboardPaste() = true
            override suspend fun pasteClipboard(expectedToken: String, text: String): Boolean {
                pasted.incrementAndGet()
                return false
            }
        }
        val runtime = InputRuntime(object : InputPort {
            override fun open(spec: InputActionSpec, token: RunToken) = session
        })
        try {
            val failure = assertThrows(ExecutionException::class.java) {
                await(runtime.execute(spec(InputActions.TEXT, InputMethod.AUTO).copy(text = "held", restoreClipboard = false),
                    RunToken(), clipboardToken = "written-token"))
            }
            assertTrue(failure.cause is InputActionFailure)
            assertEquals(1, pasted.get())
            assertTrue(normal.texts.isEmpty())
        } finally { runtime.close(); assertTrue(runtime.awaitClosed(2000)) }
    }

    @Test fun legacyPortSkipsPreparedPasteAndKeepsOrdinaryAutoSelection() {
        val normal = Session(setOf(InputMethod.PASTE, InputMethod.SET_TEXT))
        val runtime = InputRuntime(port(normal))
        try {
            await(runtime.execute(spec(InputActions.TEXT, InputMethod.AUTO).copy(text = "held", restoreClipboard = false),
                RunToken(), clipboardToken = "written-token"))
            assertEquals(1, normal.texts.size)
        } finally { runtime.close(); assertTrue(runtime.awaitClosed(2000)) }
    }

    @Test fun allNineEditorOperationsUseTheSelectedInputSessionAndRetireIt() {
        for(provider in InputActions.editors) for(operation in InputActions.editOperations) {
            val s=Session();val runtime=InputRuntime(port(s))
            try {
                val model=InputActions.parse(provider,mapOf("editAction" to kotlinx.serialization.json.JsonPrimitive(operation)))
                val result=await(runtime.execute(model,RunToken()))
                assertEquals(listOf(operation),s.edits);assertEquals(1,result["completed"]);assertEquals("SUBMITTED",result["status"])
                assertTrue(s.motions.isEmpty());assertTrue(s.texts.isEmpty());assertEquals(0L,s.closed.count)
            } finally { runtime.close();assertTrue(runtime.awaitClosed(2000)) }
        }
    }
    @Test fun nodeEditorPreparationDoesNotRequireAConnectionAndReportsTheActualRoute() {
        for (provider in InputActions.editors) {
            val owned = Session(emptySet())
            var preparations = 0
            val nodeSession = object : InputSession by owned {
                override suspend fun prepareEdit(action: String): InputMethod {
                    assertEquals("COPY", action); preparations++; return InputMethod.NODE
                }
                override suspend fun available(method: InputMethod): Boolean = error("editor route already prepared")
            }
            val runtime = InputRuntime(object : InputPort {
                override fun open(spec: InputActionSpec, token: RunToken) = nodeSession
            })
            try {
                val result = await(runtime.execute(InputActions.parse(provider, emptyMap()), RunToken()))
                assertEquals("NODE", result["method"]); assertEquals("SUBMITTED", result["status"])
                assertEquals(1, preparations); assertEquals(listOf("COPY"), owned.edits)
                assertTrue(owned.texts.isEmpty()); assertTrue(owned.motions.isEmpty())
            } finally { runtime.close(); assertTrue(runtime.awaitClosed(2000)); assertEquals(0L, owned.closed.count) }
        }
    }
    @Test fun preparedNodeFailureNeverSelectsAnotherMethodAndSessionStillRetires() {
        val owned = Session()
        var preparations = 0; var submitted = 0
        val nodeSession = object : InputSession by owned {
            override suspend fun prepareEdit(action: String): InputMethod { preparations++; return InputMethod.NODE }
            override suspend fun edit(action: String): Boolean {
                submitted++; throw InputActionFailure("UNKNOWN", 0, "lost node callback")
            }
            override suspend fun available(method: InputMethod): Boolean = error("must not choose another route")
        }
        val runtime = InputRuntime(object : InputPort {
            override fun open(spec: InputActionSpec, token: RunToken) = nodeSession
        })
        try {
            val failure = assertThrows(ExecutionException::class.java) {
                await(runtime.execute(InputActions.parse(InputActions.EDIT_NODE, emptyMap()), RunToken()))
            }
            assertEquals("UNKNOWN", (failure.cause as InputActionFailure).phase)
            assertEquals(1, preparations); assertEquals(1, submitted)
            assertTrue(owned.texts.isEmpty()); assertTrue(owned.motions.isEmpty())
        } finally { runtime.close(); assertTrue(runtime.awaitClosed(2000)); assertEquals(0L, owned.closed.count) }
    }
    @Test fun editorRejectionDoesNotRetryUsingKeyboardOrClipboardAndStillCloses() {
        val s=Session().apply { reject=true };val runtime=InputRuntime(port(s))
        try {
            val operation=InputActions.parse(InputActions.EDIT_FOCUSED,mapOf("editAction" to kotlinx.serialization.json.JsonPrimitive("PASTE")))
            val error=assertThrows(ExecutionException::class.java) { await(runtime.execute(operation,RunToken())) }
            assertTrue(error.cause is InputActionFailure)
            assertEquals(listOf("PASTE"),s.edits);assertTrue(s.motions.isEmpty());assertTrue(s.texts.isEmpty())
        } finally { runtime.close();assertTrue(runtime.awaitClosed(2000));assertEquals(0L,s.closed.count) }
    }
    @Test fun guardedSearchInputUsesOnlyTheExplicitGuardedPort() {
        val session=Session();val target=InputTargetGuard { true };var guarded=0;var ordinary=0
        val source=object:InputPort {
            override fun open(spec:InputActionSpec,token:RunToken):InputSession {ordinary++;return session}
            override fun openGuarded(spec:InputActionSpec,token:RunToken,received:InputTargetGuard):InputSession {
                assertSame(target,received);guarded++;return session
            }
        }
        InputRuntime(source).use { runtime ->
            await(runtime.execute(spec(InputActions.TEXT,InputMethod.CONNECTION).copy(text="search"),RunToken(),target))
            assertEquals(1,guarded);assertEquals(0,ordinary)
            await(runtime.execute(spec(InputActions.CLICK,InputMethod.NODE),RunToken()))
            assertEquals(1,guarded);assertEquals(1,ordinary)
        }
        InputRuntime(port(Session())).use { runtime ->
            val failure=assertThrows(ExecutionException::class.java) {
                await(runtime.execute(spec(InputActions.TEXT,InputMethod.CONNECTION).copy(text="search"),RunToken(),target))
            }
            assertTrue(failure.cause is CapabilityUnavailable)
        }
    }
    @Test fun toolInputTimeoutKeepsParentAliveAndLaneUntilPhysicalExit() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retired = CompletableDeferred<Unit>()
        val parent = RunToken().apply { executionScope = 42 }
        val guardedToken = java.util.concurrent.atomic.AtomicReference<RunToken>()
        val ordinaryOpens = AtomicInteger()
        val normal = Session()
        val held = object : InputSession by normal {
            override suspend fun text(method: InputMethod, text: String, operation: InputTextOperation,
                cursor: InputCursor, editorAction: String, restoreClipboard: Boolean, selectionLength: Int): Boolean {
                entered.countDown()
                release.await()
                return true
            }
            override suspend fun awaitRetired() = retired.await()
        }
        val runtime = InputRuntime(object : InputPort {
            override fun open(spec: InputActionSpec, token: RunToken): InputSession {
                ordinaryOpens.incrementAndGet(); return Session()
            }
            override fun openGuarded(spec: InputActionSpec, token: RunToken, target: InputTargetGuard): InputSession {
                assertEquals(42L, token.executionScope)
                guardedToken.set(token)
                return held
            }
        })
        val caller = Executors.newSingleThreadExecutor()
        try {
            val waiting = caller.submit<Any?> {
                runtime.executeAndWait(spec(InputActions.TEXT, InputMethod.CONNECTION).copy(text = "owned"),
                    parent, InputTargetGuard { true }, 500)
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val failure = assertThrows(ExecutionException::class.java) { waiting.get(3, TimeUnit.SECONDS) }
            // The local wait can observe the deadline itself, or get the same failure
            // from the input future. That second path adds Future.get's wrapper
            // inside the caller executor's ExecutionException.
            val inputFailure = (failure.cause as? ExecutionException)?.cause ?: failure.cause
            assertTrue("Unexpected input completion: $inputFailure",
                inputFailure is DeadlineExceeded || inputFailure is CancellationException)
            parent.check()
            assertTrue(guardedToken.get().cancelled)
            assertFalse(runtime.isIdle())
            val next = runtime.execute(spec(InputActions.CLICK, InputMethod.NODE), parent)
            await(runtime.execute(spec(InputActions.CLICK, InputMethod.NODE).copy(target = InputTargetSpec(displayId = 1)), parent))
            assertEquals(1, ordinaryOpens.get())
            assertFalse(next.future.isDone)
            assertEquals(1L, normal.closed.count)
            release.countDown()
            assertTrue(normal.closed.await(3, TimeUnit.SECONDS))
            assertFalse(next.future.isDone)
            retired.complete(Unit)
            await(next)
            assertEquals(2, ordinaryOpens.get())
            parent.check()
        } finally {
            release.countDown(); retired.complete(Unit); caller.shutdownNow()
            runtime.close(); assertTrue(runtime.awaitClosed(3000))
        }
    }
    @Test fun chordAndLegacyTextShareDisplayFifoIncludingTrueRetirementAndQueuedCancellation() {
        val down = CountDownLatch(1); val retired = CompletableDeferred<Unit>(); val legacy = Session()
        val order = CopyOnWriteArrayList<String>(); val opens = AtomicInteger()
        val chord = object : KeyChordSession {
            override fun uptimeMillis() = 1L
            override fun send(event: ChordKeyEvent): Boolean { order += if(event.down) "down" else "up"; if(event.down) down.countDown(); return true }
            override suspend fun awaitRetired() = retired.await()
        }
        val runtime = InputRuntime(object : InputPort {
            override fun openChord(spec: KeyChordActionSpec, token: RunToken) = chord
            override fun open(spec: InputActionSpec, token: RunToken): InputSession { opens.incrementAndGet(); order += "text"; return legacy }
        })
        try {
            val first = runtime.execute(KeyChordActionSpec(holdMs = "0"), RunToken())
            assertTrue(down.await(2, TimeUnit.SECONDS))
            val cancel = RunToken()
            val skipped = runtime.execute(spec(InputActions.TEXT, InputMethod.CONNECTION).copy(text = "cancelled"), cancel)
            val last = runtime.execute(spec(InputActions.TEXT, InputMethod.CONNECTION).copy(text = "after keys"), RunToken())
            cancel.cancelled = true; assertTrue(skipped.future.isCompletedExceptionally)
            assertEquals(0, opens.get()); assertFalse(last.future.isDone)
            retired.complete(Unit); first.future.get(3, TimeUnit.SECONDS); last.future.get(3, TimeUnit.SECONDS)
            assertEquals(1, opens.get()); assertEquals("text", order.last()); assertEquals(2, order.count { it == "up" })
            assertEquals(1, legacy.texts.size); assertTrue(legacy.texts.single().contains("after keys"))
        } finally { retired.complete(Unit); runtime.close(); assertTrue(runtime.awaitClosed(3000)) }
    }
    @Test fun unicodeAndLinesNeverSplitGraphemesOrLoseNewlines(){
        val parts=listOf("a\u0301","👩🏽‍💻","🇨🇳","👨‍👩‍👧‍👦","\r\n")
        assertEquals(parts,InputTextSegments.split(parts.joinToString(""),InputTextChunks.GRAPHEME,1))
        assertEquals(listOf("a\n","\n","b"),InputTextSegments.split("a\n\nb",InputTextChunks.LINE,1))
        assertEquals(listOf(parts.take(2).joinToString(""),parts.drop(2).take(2).joinToString(""),parts.last()),InputTextSegments.split(parts.joinToString(""),InputTextChunks.COUNT,2))
    }
    @Test fun textReplacesOnlyFirstChunkAndAppliesFinalSelectionToWholeInput(){
        val s=Session();InputRuntime(port(s)).use{runtime->
            val result=await(runtime.execute(spec(InputActions.TEXT,InputMethod.CONNECTION).copy(text="甲乙",operation=InputTextOperation.REPLACE,chunks=InputTextChunks.GRAPHEME,cursor=InputCursor.SELECT,editorAction="DONE"),RunToken()))
            assertEquals(listOf("REPLACE:甲:AFTER:NONE","INSERT:乙:SELECT:DONE"),s.texts);assertEquals(2,s.lastSelection)
            assertEquals(2,result["completed"]);assertEquals("CONFIRMED",result["status"]);assertEquals(0L,s.closed.count)
        }
    }
    @Test fun repeatedNodeRelativeTouchUsesRefreshedGeometry(){
        val sink=Session();var x=0
        val session=object:InputSession by sink {
            override val target=InputNodeReference(0,0,1,1,"1")
            override var node=ScreenNode("1",1,1,boundsInScreen=ScreenRect(0,0,100,100))
            override fun refresh():ScreenNode {x+=100;node=node.copy(boundsInScreen=ScreenRect(x,0,x+100,100));return node}
        }
        val source=object:InputPort {override fun open(spec:InputActionSpec,token:RunToken)=session}
        InputRuntime(source).use{runtime->
            await(runtime.execute(spec(InputActions.CLICK,InputMethod.TOUCH).copy(count=2,target=InputTargetSpec(kind=InputTargetKind.NODE,space=InputCoordinateSpace.NODE_PERCENT)),RunToken()))
            assertEquals(listOf(InputPoint(149.5,49.5),InputPoint(249.5,49.5)),sink.motions.filter{it.phase=="DOWN"}.map{it.point})
        }
    }
    @Test fun rejectedAutoNodeDoesNotFallBackToTouch(){
        val s=Session().apply{reject=true};InputRuntime(port(s)).use{runtime->
            val failure=runCatching{await(runtime.execute(spec(InputActions.CLICK,InputMethod.AUTO),RunToken()))}.exceptionOrNull()
            assertTrue(failure is ExecutionException);assertEquals(listOf(16),s.actions);assertTrue(s.motions.isEmpty())
        }
    }
    @Test fun cancellationReleasesAnOwnedHoldAndClosesSession(){
        val s=Session();InputRuntime(port(s)).use{runtime->
            val token=RunToken();val action=runtime.execute(spec(InputActions.LONG_PRESS,InputMethod.TOUCH).copy(durationMs=3600000),token)
            assertTrue(s.down.await(3,TimeUnit.SECONDS));token.cancelled=true
            assertTrue(s.closed.await(3,TimeUnit.SECONDS));assertEquals(listOf("DOWN","CANCEL"),s.motions.map{it.phase});assertTrue(action.future.isCompletedExceptionally)
        }
    }
    @Test fun deadlineProgressesAndRetainsResourceUntilBlockedCallReturns(){
        val s=Session();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val port=object:InputPort{override fun open(spec:InputActionSpec,token:RunToken):InputSession{entered.countDown();release.await();return s}}
        InputRuntime(port).use{runtime->
            val token=RunToken().apply{deadlineNanos=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(200)}
            val action=runtime.execute(spec(InputActions.CLICK,InputMethod.NODE),token)
            assertTrue(entered.await(3,TimeUnit.SECONDS));assertTrue(runCatching{await(action)}.isFailure);assertFalse(runtime.isIdle());assertEquals(1L,s.closed.count)
            release.countDown();assertTrue(s.closed.await(3,TimeUnit.SECONDS))
        }
    }
    @Test fun wheelSendsAxisAndAlwaysEndsHover(){
        val s=Session();InputRuntime(port(s)).use{runtime->
            val result=await(runtime.execute(spec(InputActions.SWIPE,InputMethod.WHEEL).copy(direction=InputDirection.RIGHT,wheelStep=4.0,count=2),RunToken()))
            assertEquals(listOf("HOVER_ENTER","SCROLL","SCROLL","HOVER_EXIT"),s.motions.map{it.phase})
            assertEquals(4.0,s.motions[1].horizontal,0.0);assertEquals(0.0,s.motions[1].vertical,0.0);assertEquals("DISPATCHED",result["status"])
        }
    }
    @Test fun gestureAndSemanticLongClickHaveDifferentContracts(){
        val s=Session();InputRuntime(port(s)).use{runtime->await(runtime.execute(spec(InputActions.LONG_PRESS,InputMethod.NODE).copy(durationMs=3600000),RunToken()))
            assertEquals(listOf(32),s.actions);assertTrue(s.motions.isEmpty())}
        val touch=Session();InputRuntime(port(touch)).use{runtime->await(runtime.execute(spec(InputActions.SWIPE,InputMethod.TOUCH),RunToken()))
            assertEquals("DOWN",touch.motions.first().phase);assertEquals("UP",touch.motions.last().phase);assertTrue(touch.motions.first().point.y>touch.motions.last().point.y)}
    }
    @Test fun sameDisplayKeepsSubmissionOrderAndOtherDisplaysCanProgress() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val order=CopyOnWriteArrayList<String>()
        val p=object:InputPort{override fun open(spec:InputActionSpec,token:RunToken):InputSession{
            if(spec.text=="first"){entered.countDown();release.await()}
            order+=spec.text;return Session()
        }}
        InputRuntime(p).use{runtime->
            val first=runtime.execute(spec(InputActions.CLICK,InputMethod.NODE).copy(text="first"),RunToken())
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            val second=runtime.execute(spec(InputActions.CLICK,InputMethod.NODE).copy(text="second"),RunToken())
            await(runtime.execute(spec(InputActions.CLICK,InputMethod.NODE).copy(text="independent",target=InputTargetSpec(displayId=1)),RunToken()))
            assertEquals(listOf("independent"),order)
            release.countDown();await(first);await(second);assertEquals(listOf("independent","first","second"),order)
        }
    }
    @Test fun closeFailureCannotBeReportedAsSuccess(){val s=Session().apply{failClose=true};InputRuntime(port(s)).use{runtime->assertTrue(runCatching{await(runtime.execute(spec(InputActions.CLICK,InputMethod.NODE),RunToken()))}.isFailure)}}
    @Test fun queueIsBoundedAndCancelledWaitersNeverOpen(){
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val opens=AtomicInteger()
        val port=object:InputPort{override fun open(spec:InputActionSpec,token:RunToken):InputSession{opens.incrementAndGet();entered.countDown();release.await();return Session()}}
        InputRuntime(port).use{runtime->
            val parents=(0..31).map{RunToken()};val pending=parents.map{runtime.execute(spec(InputActions.CLICK,InputMethod.NODE),it)}
            assertTrue(entered.await(3,TimeUnit.SECONDS));assertTrue(runCatching{runtime.execute(spec(InputActions.CLICK,InputMethod.NODE),RunToken())}.isFailure)
            parents.forEach{it.cancelled=true};release.countDown();pending.forEach{assertTrue(it.future.isCompletedExceptionally)};assertEquals(1,opens.get())
        }
    }
    @Test fun asynchronousCancellationAndFailureKeepTheDisplayUntilActualRetirement() {
        for(fail in listOf(false,true)) {
            val entered=CountDownLatch(1);val retired=CompletableDeferred<Unit>();val opens=AtomicInteger()
            val normal=Session()
            val first=object:InputSession by normal {
                override suspend fun text(method:InputMethod,text:String,operation:InputTextOperation,cursor:InputCursor,editorAction:String,restoreClipboard:Boolean,selectionLength:Int):Boolean {
                    entered.countDown()
                    if(fail)error("owned failure")
                    awaitCancellation()
                }
                override suspend fun awaitRetired() { retired.await() }
            }
            val port=object:InputPort {
                override fun open(spec:InputActionSpec,token:RunToken):InputSession=if(opens.incrementAndGet()==1)first else Session()
            }
            InputRuntime(port).use { runtime ->
                val parent=RunToken()
                val action=runtime.execute(spec(InputActions.TEXT,InputMethod.CONNECTION).copy(text="first"),parent)
                assertTrue(entered.await(2,TimeUnit.SECONDS))
                if(!fail)parent.cancelled=true
                assertTrue(runCatching { action.future.get(2,TimeUnit.SECONDS) }.isFailure)
                assertFalse(requireNotNull(action.retirement).isDone)
                val next=runtime.execute(spec(InputActions.CLICK,InputMethod.TOUCH),RunToken())
                await(runtime.execute(spec(InputActions.CLICK,InputMethod.TOUCH).copy(target=InputTargetSpec(displayId=1)),RunToken()))
                assertEquals(2,opens.get());assertFalse(next.future.isDone);assertFalse(runtime.isIdle())
                retired.complete(Unit);await(next);assertEquals(3,opens.get())
                requireNotNull(action.retirement).get(2,TimeUnit.SECONDS)
            }
        }
    }

}
