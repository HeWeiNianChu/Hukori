package com.hewei.hukori.hook

import android.app.Application
import android.content.Context
import android.os.*
import android.os.Process
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.view.inputmethod.*
import com.hewei.hukori.ipc.IHukoriInputResult
import com.hewei.hukori.model.InputNodeReference
import com.hewei.hukori.model.Wire
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Controlled served pair, real endpoint and owned Loopers; no system service or user clipboard. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ApplicationInputConnectionThreadTest {
    private class Editor(context: Context, private val ui: Handler, val virtual: Boolean) : View(context) {
        var focusedId = 7
        var password = false
        var editable = true
        var focused = true
        var accept = true
        val actions = mutableSetOf(ACTION_COPY, ACTION_CUT, ACTION_PASTE)
        val submitted = CopyOnWriteArrayList<Int>()
        override fun isAttachedToWindow() = true
        override fun isFocused() = focused
        override fun hasWindowFocus() = true
        override fun getHandler() = ui
        override fun getDisplay() = context.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(0)
        private fun node(id: Int) = AccessibilityNodeInfo.obtain().also {
            check(Looper.myLooper() === ui.looper)
            it.setSource(this, id); it.isFocused = focused; it.isEditable = editable; it.isPassword = password
            actions.forEach { action -> it.addAction(AccessibilityNodeInfo.AccessibilityAction(action, null)) }
        }
        override fun createAccessibilityNodeInfo() = node(AccessibilityNodeProvider.HOST_VIEW_ID)
        val provider = object : AccessibilityNodeProvider() {
            override fun findFocus(focus: Int) = node(focusedId)
            override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
                assertSame(ui.looper, Looper.myLooper()); assertEquals(focusedId, virtualViewId)
                submitted += action; return accept
            }
        }
        override fun getAccessibilityNodeProvider() = provider.takeIf { virtual }
    }
    private class Connection(view: View, private val callback: Handler) : BaseInputConnection(view, true) {
        val operations = CopyOnWriteArrayList<String>()
        var value = "original"
        var start = 0
        var end = 0
        var accept = true
        var beforeMenu: (() -> Unit)? = null
        override fun getHandler() = callback
        private fun access(name: String) { assertSame(callback.looper, Looper.myLooper()); operations += name }
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText {
            access("state")
            return ExtractedText().also { it.text=value;it.startOffset=0;it.partialStartOffset=-1;it.selectionStart=start;it.selectionEnd=end }
        }
        override fun performContextMenuAction(id: Int): Boolean {
            access("menu:$id"); beforeMenu?.invoke()
            if(id==android.R.id.selectAll) { start=0;end=value.length }
            return accept
        }
        override fun setSelection(start: Int, end: Int): Boolean { access("selection:$start:$end");this.start=start;this.end=end;return accept }
        override fun finishComposingText(): Boolean { access("finish-composition");return accept }
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            access("commit");val insert=text.toString();val a=minOf(start,end);val b=maxOf(start,end)
            value=value.substring(0,a)+insert+value.substring(b);start=a+insert.length;end=start;return accept
        }
        override fun performEditorAction(actionCode: Int): Boolean { access("editor:$actionCode");return accept }
    }
    private class Wrapper(private val view: View, private val connection: InputConnection) {
        fun getServedView(): View = view
        fun getInputConnection(): InputConnection = connection
    }
    private class Manager(wrapper: Wrapper) {
        @JvmField val mH = Any()
        @JvmField var mServedInputConnection = wrapper
    }
    private class Fixture(virtual: Boolean = true, dedicated: Boolean = true) : AutoCloseable {
        val app: Application = RuntimeEnvironment.getApplication()
        val uiThread=HandlerThread("hukori-editor-ui-test").apply { start() }
        val worker=HandlerThread("hukori-editor-connection-test").apply { start() }
        val ui=Handler(uiThread.looper)
        val editor=Editor(app,ui,virtual)
        val connection=Connection(editor,Handler(if(dedicated)worker.looper else uiThread.looper))
        val manager=Manager(Wrapper(editor,connection))
        val endpoint=ApplicationInputConnection(app,ui) {}
        val reference: InputNodeReference
        private val ids=AtomicInteger()
        init {
            val holder=HukoriServedConnection(manager,View::class.java,InputConnection::class.java)
            ApplicationInputConnection::class.java.getDeclaredField("servedHolder").apply { isAccessible=true }.set(endpoint,lazyOf(holder))
            reference=onUi {
                val node=if(virtual)requireNotNull(editor.provider.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)) else editor.createAccessibilityNodeInfo()
                try {
                    val id=AccessibilityNodeInfo::class.java.getDeclaredMethod("getSourceNodeId").apply { isAccessible=true }.invoke(node) as Long
                    InputNodeReference(Process.myUid()/100000,0,node.windowId,1,id.toString(),app.packageName)
                } finally { @Suppress("DEPRECATION") node.recycle() }
            }
        }
        fun <T> onUi(block: () -> T): T {
            val result=CompletableFuture<T>()
            check(ui.post { runCatching(block).fold(result::complete,result::completeExceptionally) })
            return result.get(3,TimeUnit.SECONDS)
        }
        fun begin(command: String, action: String?=null, fields: JsonObject=buildJsonObject {}): Pair<String,CompletableFuture<JsonObject>> {
            val request=buildJsonObject {
                put("target",Wire.json.encodeToJsonElement(reference));put("command",command)
                if(action!=null) { put("editing",true);put("editAction",action) }
                fields.forEach { (key,value)->put(key,value) }
            }
            val id="request-${ids.incrementAndGet()}";val reply=CompletableFuture<JsonObject>()
            endpoint.endpoint.execute(id,request.toString(),object : IHukoriInputResult.Stub() {
                override fun complete(requestId: String, payload: String) {
                    reply.completeExceptionally(AssertionError("Expected one finished receipt, got legacy complete"))
                }
                override fun retired(requestId: String) {
                    reply.completeExceptionally(AssertionError("Expected one finished receipt, got legacy retired"))
                }
                override fun finished(requestId: String, payload: String) {
                    try { assertEquals(id,requestId);reply.complete(Wire.json.parseToJsonElement(payload).jsonObject) }
                    catch(error:Throwable) { reply.completeExceptionally(error) }
                }
            })
            return id to reply
        }
        fun request(command:String,action:String?=null,fields:JsonObject=buildJsonObject {}) = begin(command,action,fields).second.get(4,TimeUnit.SECONDS)
        override fun close() {
            try { endpoint.close(); assertTrue(endpoint.awaitClosed(2500)) }
            finally { uiThread.quitSafely();worker.quitSafely();uiThread.join(2000);worker.join(2000);assertFalse(uiThread.isAlive);assertFalse(worker.isAlive) }
        }
    }
    @Test fun advertisedProviderClipboardActionsDoNotInvokeWorkerConnection() = Fixture().use { f ->
        for(action in listOf("COPY","CUT","PASTE")) {
            assertTrue(f.request("probe",action).getValue("available").jsonPrimitive.boolean)
            assertTrue(f.request("edit",action).getValue("accepted").jsonPrimitive.boolean)
        }
        assertEquals(listOf(ACTION_COPY,ACTION_CUT,ACTION_PASTE),f.editor.submitted)
        assertTrue(f.connection.operations.isEmpty())
    }
    @Test fun staleFocusUnadvertisedActionsAndNonEditableNodesDoNotSubmit() = Fixture().use { f ->
        f.onUi { f.editor.actions.remove(ACTION_CUT) }
        assertFalse(f.request("edit","CUT").getValue("accepted").jsonPrimitive.boolean)
        f.onUi { f.editor.focusedId=8 }
        assertFalse(f.request("probe","COPY").getValue("available").jsonPrimitive.boolean)
        f.onUi { f.editor.focusedId=7;f.editor.editable=false }
        assertFalse(f.request("probe","PASTE").getValue("available").jsonPrimitive.boolean)
        assertTrue(f.editor.submitted.isEmpty());assertTrue(f.connection.operations.isEmpty())
    }
    @Test fun passwordExtractionIsRejectedButAdvertisedPasteRemainsAvailable() = Fixture().use { f ->
        f.onUi { f.editor.password=true }
        for(action in listOf("COPY","CUT")) {
            assertFalse(f.request("probe",action).getValue("available").jsonPrimitive.boolean)
            assertFalse(f.request("edit",action).getValue("accepted").jsonPrimitive.boolean)
        }
        assertTrue(f.request("edit","PASTE").getValue("accepted").jsonPrimitive.boolean)
        assertEquals(listOf(ACTION_PASTE),f.editor.submitted);assertTrue(f.connection.operations.isEmpty())
    }
    @Test fun failedProviderActionIsNotRetriedUsingConnection() = Fixture().use { f ->
        f.onUi { f.editor.accept=false }
        assertFalse(f.request("edit","CUT").getValue("accepted").jsonPrimitive.boolean)
        assertEquals(listOf(ACTION_CUT),f.editor.submitted);assertTrue(f.connection.operations.isEmpty())
    }
    @Test fun nativeMenuActionsUseDeclaredConnectionLooperAndMainLooperStillWorks() {
        for(dedicated in listOf(false,true)) Fixture(virtual=false,dedicated=dedicated).use { f ->
            for(action in listOf("SELECT_ALL","UNDO","REDO","START_SELECTION","STOP_SELECTION")) {
                assertTrue(f.request("probe",action).getValue("available").jsonPrimitive.boolean)
                assertTrue(f.request("edit",action).getValue("accepted").jsonPrimitive.boolean)
            }
            assertEquals(5,f.connection.operations.size)
        }
    }
    @Test fun virtualSelectAllAndPasteUseWorkerSelectionThenUiProviderOnce() = Fixture().use { f ->
        assertTrue(f.request("edit","SELECT_ALL_PASTE").getValue("accepted").jsonPrimitive.boolean)
        assertEquals(listOf("state","selection:0:8","state"),f.connection.operations)
        assertEquals(listOf(ACTION_PASTE),f.editor.submitted)
    }
    @Test fun textCompositionSelectionCommitAndEditorActionUseConnectionLooper() = Fixture(virtual=false).use { f ->
        assertTrue(f.request("probe").getValue("available").jsonPrimitive.boolean)
        val result=f.request("text",fields=buildJsonObject {
            put("text","replacement");put("operation","REPLACE");put("cursor","START");put("editorAction","DONE")
        })
        assertTrue(result.toString(),result.getValue("accepted").jsonPrimitive.boolean)
        assertEquals("replacement",f.connection.value)
        assertEquals(listOf("state","finish-composition","selection:0:8","commit","state","selection:0:0","editor:${EditorInfo.IME_ACTION_DONE}"),f.connection.operations)
    }
    @Test fun cancellationOfEnteredConnectionRetainsOwnershipAndLeavesUiResponsive() = Fixture(virtual=false).use { f ->
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        f.connection.beforeMenu={entered.countDown();check(release.await(3,TimeUnit.SECONDS))}
        try {
            val (id,reply)=f.begin("edit","UNDO");assertTrue(entered.await(2,TimeUnit.SECONDS))
            assertEquals("ui-is-responsive",f.onUi { "ui-is-responsive" })
            f.endpoint.endpoint.cancel(id);f.endpoint.close()
            assertFalse(f.endpoint.isIdle());assertFalse(reply.isDone)
            release.countDown()
            assertFalse(reply.get(3,TimeUnit.SECONDS).getValue("accepted").jsonPrimitive.boolean)
            assertEquals(listOf("menu:${android.R.id.undo}"),f.connection.operations)
        } finally { release.countDown() }
    }
    @Test fun failedConnectionMenuDoesNotReplaySecondStepOrAnotherRoute() = Fixture(virtual=false).use { f ->
        f.connection.accept=false
        assertFalse(f.request("edit","SELECT_ALL_PASTE").getValue("accepted").jsonPrimitive.boolean)
        assertEquals(listOf("menu:${android.R.id.selectAll}"),f.connection.operations)
        assertTrue(f.editor.submitted.isEmpty())
    }
    companion object {
        private const val ACTION_COPY=AccessibilityNodeInfo.ACTION_COPY
        private const val ACTION_CUT=AccessibilityNodeInfo.ACTION_CUT
        private const val ACTION_PASTE=AccessibilityNodeInfo.ACTION_PASTE
    }
}
