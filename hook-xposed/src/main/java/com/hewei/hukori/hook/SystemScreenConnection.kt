package com.hewei.hukori.hook

import android.graphics.Region
import android.os.*
import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.runtime.RunToken
import com.hewei.hukori.runtime.awaitCompletion
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/** Uses exact AIDL layouts and declared transaction numbers; never guesses a Binder ordinal. */
internal class SystemScreenConnection(loader: ClassLoader) {
    private val iface = Class.forName(ScreenSourceContracts.connection, false, loader)
    private val callbackClass = Class.forName(ScreenSourceContracts.nodeCallback, false, loader)
    private val callbackStub = Class.forName("${ScreenSourceContracts.nodeCallback}\$Stub", false, loader)
    private val descriptor = ScreenSourceContracts.nodeCallback
    private fun transaction(name: String) = callbackStub.getDeclaredField("TRANSACTION_$name").apply {
        check(type == Integer.TYPE && java.lang.reflect.Modifier.isStatic(modifiers)); isAccessible = true
    }.getInt(null)
    private val single = transaction("setFindAccessibilityNodeInfoResult")
    private val many = transaction("setFindAccessibilityNodeInfosResult")
    // The original callback AIDL has single/many/action only. A missing tail is a complete
    // legacy protocol, not a reason to reject every node request on that system.
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    @android.annotation.SuppressLint("BlockedPrivateApi")
    private val prefetch: Int? = try {
        callbackClass.getDeclaredMethod("setPrefetchAccessibilityNodeInfoResult", java.util.List::class.java, Integer.TYPE).also {
            check(it.returnType == Void.TYPE)
        }
        transaction("setPrefetchAccessibilityNodeInfoResult")
    } catch(_: NoSuchMethodException) {
        check(callbackStub.declaredFields.none { it.name == "TRANSACTION_setPrefetchAccessibilityNodeInfoResult" })
        null
    }
    val requests = java.util.concurrent.atomic.AtomicLong()
    private val layout = ScreenSourceContracts.selectLayout(iface.declaredMethods.map { m ->
        SystemMethodDescriptor(m.declaringClass.name, m.name, m.parameterTypes.map(SystemSourceMethods::typeName), SystemSourceMethods.typeName(m.returnType))
    }, iface.name, "findAccessibilityNodeInfoByAccessibilityId", "void", ScreenSourceContracts.findLayouts)
    val hasMatrix = layout.parameters == ScreenSourceContracts.matrixFind
    private val find = iface.declaredMethods.single { it.name == layout.name &&
        it.parameterTypes.map(SystemSourceMethods::typeName) == layout.parameters && it.returnType == Void.TYPE }
    private val perform by lazy { iface.getDeclaredMethod("performAccessibilityAction",java.lang.Long.TYPE,Integer.TYPE,
        Bundle::class.java,Integer.TYPE,callbackClass,Integer.TYPE,Integer.TYPE,java.lang.Long.TYPE).apply {
        check(returnType==Void.TYPE);isAccessible=true
    } }
    fun inputNode(connection:Any,id:Long,region:Region,matrix:FloatArray?,magnification:Any?,token:RunToken):AccessibilityNodeInfo? {
        val nodes=readBuffered(connection,id,region,matrix,magnification,System.nanoTime()+TimeUnit.SECONDS.toNanos(3),token,null,null,false)
        var chosen:AccessibilityNodeInfo?=null
        try {chosen=nodes.singleOrNull{this.id(it)==id};return chosen}
        finally{nodes.forEach{if(it!==chosen)release(it)}}
    }
    fun action(connection:Any,id:Long,action:Int,arguments:Bundle,token:RunToken):Boolean {
        val request=sequence.incrementAndGet();val result=CompletableFuture<Boolean>()
        val ordinal=transaction("setPerformAccessibilityActionResult")
        val binder=object:Binder(){override fun onTransact(code:Int,data:Parcel,reply:Parcel?,flags:Int):Boolean {
            if(code==INTERFACE_TRANSACTION){reply?.writeString(descriptor);return true}
            if(code!=ordinal)return super.onTransact(code,data,reply,flags)
            try {data.enforceInterface(descriptor);val ok=data.readInt()!=0;val received=data.readInt();if(received==request)result.complete(ok)}
            catch(t:Throwable){result.completeExceptionally(t)}
            return true
        }}
        val proxy=Proxy.newProxyInstance(callbackClass.classLoader,arrayOf(callbackClass)){self,method,args->when(method.name){
            "asBinder"->binder
            "setPerformAccessibilityActionResult"->{if(args!![1]==request)result.complete(args[0] as Boolean);null}
            "toString"->"HukoriInputCallback"
            "hashCode"->System.identityHashCode(binder)
            "equals"->args?.get(0)===self
            else->null
        }}
        try {token.check();perform.invoke(connection,id,action,arguments,request,proxy,0,Process.myPid(),Thread.currentThread().id)
            return token.awaitCompletion(result,TimeUnit.SECONDS.toNanos(3))
        } finally {result.cancel(false)}
    }
    private val sequence = AtomicInteger()
    private val nodeClass = AccessibilityNodeInfo::class.java
    private fun optionalConstant(name: String): Int? = try {
        nodeClass.getDeclaredField(name).apply { check(type == Integer.TYPE); isAccessible = true }.getInt(null)
    } catch(_: NoSuchFieldException) { null }
    private fun constant(name: String) = requireNotNull(optionalConstant(name)) { "节点协议缺少 $name" }
    private fun renamedFlag(old: String, current: String): Int {
        val a = optionalConstant(old); val b = optionalConstant(current)
        check(a == null || b == null || a == b) { "节点标志冲突：$old / $current" }
        return requireNotNull(b ?: a) { "节点协议缺少 $old / $current" }
    }
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    @android.annotation.SuppressLint("SoonBlockedPrivateApi")
    private val parentId = nodeClass.getDeclaredMethod("getParentNodeId").apply { isAccessible = true }
    fun parent(node: AccessibilityNodeInfo) = parentId.invoke(node) as Long
    private val prefetchFlags = if(optionalConstant("FLAG_PREFETCH_UNINTERRUPTIBLE") != null)
        constant("FLAG_PREFETCH_DESCENDANTS_BREADTH_FIRST") or constant("FLAG_PREFETCH_UNINTERRUPTIBLE")
        else constant("FLAG_PREFETCH_DESCENDANTS")
    private val flags = renamedFlag("FLAG_INCLUDE_NOT_IMPORTANT_VIEWS", "FLAG_SERVICE_REQUESTS_INCLUDE_NOT_IMPORTANT_VIEWS") or
        renamedFlag("FLAG_REPORT_VIEW_IDS", "FLAG_SERVICE_REQUESTS_REPORT_VIEW_IDS") or
        (optionalConstant("FLAG_SERVICE_IS_ACCESSIBILITY_TOOL") ?: 0) or prefetchFlags
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    @android.annotation.SuppressLint("SoonBlockedPrivateApi")
    val rootId = nodeClass.getDeclaredField("ROOT_NODE_ID").apply { isAccessible = true }.getLong(null)
    private val sourceId = nodeClass.getDeclaredMethod("getSourceNodeId").apply { isAccessible = true }
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    @android.annotation.SuppressLint("SoonBlockedPrivateApi")
    private val childId = nodeClass.getDeclaredMethod("getChildId", Integer.TYPE).apply { isAccessible = true }
    fun id(node: AccessibilityNodeInfo) = sourceId.invoke(node) as Long
    fun children(node: AccessibilityNodeInfo): List<Long> {
        require(node.childCount <= 50000) { "节点子项超过预算" }
        return (0 until node.childCount).map { childId.invoke(node, it) as Long }
    }
    private fun release(node: AccessibilityNodeInfo) { @Suppress("DEPRECATION") node.recycle() }
    fun newPrefetchBuffer() = ScreenNodeBuffer(::id, { node: AccessibilityNodeInfo ->
        512L + node.childCount * 8L + listOf(node.text, node.contentDescription, node.hintText, node.error,
            node.viewIdResourceName, node.className, node.packageName).sumOf { (it?.length ?: 0).toLong() * 2 }
    }, ::release)

    // Kept as a single stable entry for the owned-process Binder contract checks.
    fun read(connection: Any, id: Long, region: Region?, matrix: FloatArray?, magnification: Any?, deadline: Long,
        token: RunToken, extra: Bundle? = null): List<AccessibilityNodeInfo> =
        readBuffered(connection, id, region, matrix, magnification, deadline, token, extra, null)

    fun readBuffered(connection: Any, id: Long, region: Region?, matrix: FloatArray?, magnification: Any?, deadline: Long,
        token: RunToken, extra: Bundle?, buffer: ScreenNodeBuffer<AccessibilityNodeInfo>?, prefetchChildren:Boolean=true): List<AccessibilityNodeInfo> {
        checkReadDeadline(token, deadline)
        val request = sequence.incrementAndGet()
        val response = ScreenNodeReply(request, ::release, buffer)
        val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, binderFlags: Int): Boolean {
                if(code == INTERFACE_TRANSACTION) { reply?.writeString(descriptor); return true }
                if(code != single && code != many && code != prefetch) return super.onTransact(code, data, reply, binderFlags)
                val nodes = ArrayList<AccessibilityNodeInfo>()
                try {
                    data.enforceInterface(descriptor)
                    val count = if(code == single) 1 else data.readInt().also { require(it in -1..50000) { "节点回调超过预算" } }.coerceAtLeast(0)
                    repeat(count) {
                        require(data.dataAvail() >= 4) { "节点回调不完整" }
                        if(data.readInt() != 0) nodes += AccessibilityNodeInfo.CREATOR.createFromParcel(data)
                    }
                    require(data.dataAvail() >= 4) { "节点回调缺少请求标识" }
                    response.receive(nodes, data.readInt(), code == prefetch)
                } catch(t: Throwable) { releaseScreenNodes(nodes, ::release); response.fail(t) }
                return true
            }
        }
        val proxy = Proxy.newProxyInstance(callbackClass.classLoader, arrayOf(callbackClass)) { self, method, args ->
            when(method.name) {
                "asBinder" -> binder
                "setFindAccessibilityNodeInfoResult", "setFindAccessibilityNodeInfosResult", "setPrefetchAccessibilityNodeInfoResult" -> {
                    try {
                        val received = args!![1] as Int
                        @Suppress("UNCHECKED_CAST") val borrowed = if(method.name == "setFindAccessibilityNodeInfoResult")
                            listOfNotNull(args[0] as? AccessibilityNodeInfo) else (args[0] as? List<AccessibilityNodeInfo>).orEmpty()
                        val nodes = copyScreenNodes(borrowed, { @Suppress("DEPRECATION") AccessibilityNodeInfo.obtain(it) }, ::release)
                        response.receive(nodes, received, method.name == "setPrefetchAccessibilityNodeInfoResult")
                    } catch(t: Throwable) { response.fail(t) }
                    null
                }
                "toString" -> "HukoriScreenCallback"
                "hashCode" -> System.identityHashCode(binder)
                "equals" -> args?.get(0) === self
                else -> null
            }
        }
        var delivered = false
        try {
            checkReadDeadline(token, deadline)
            val args = mutableListOf<Any?>(id, region, request, proxy, if(prefetchChildren)flags else flags and prefetchFlags.inv(), Process.myPid(), Thread.currentThread().id, magnification)
            if(hasMatrix) args.add(matrix)
            args.add(extra)
            checkReadDeadline(token, deadline)
            requests.incrementAndGet()
            find.invoke(connection, *args.toTypedArray())
            return response.await(token, (deadline - System.nanoTime()).coerceAtLeast(0)).also { delivered = true }
        } finally {
            // A successful legacy primary may be followed by prefetch; buffer.close owns that tail.
            if(!delivered || buffer == null) response.close()
        }
    }

    private fun checkReadDeadline(token: RunToken, deadline: Long) {
        token.check()
        if(System.nanoTime() >= deadline) throw java.util.concurrent.TimeoutException("屏幕内容读取期限已到")
    }
}
