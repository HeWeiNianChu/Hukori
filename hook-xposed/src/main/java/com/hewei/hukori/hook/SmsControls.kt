@file:Suppress("DEPRECATION", "MissingPermission")
package com.hewei.hukori.hook

import android.app.PendingIntent
import android.content.*
import android.database.Cursor
import android.net.Uri
import android.os.*
import android.telephony.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.*

internal class SmsControls(private val context:Context,private val cleanup:((()->Unit)->Unit),
    private val after:(Long,()->Unit)->AutoCloseable):SystemControlBinding {
    private val subscriptions by lazy { context.getSystemService(SubscriptionManager::class.java) ?: throw CapabilityUnavailable("设备没有订阅服务") }
    private var sender: HukoriSmsSender? = null
    private fun sender() = sender ?: HukoriSmsSender(context).also { sender = it }
    // Receipt ownership outlives a dead ISms Binder. Rebind only the sender, never the binding
    // that still owns other sends' callbacks and deadlines.
    private val provider by lazy { HukoriSmsProvider(context) }
    private val sends=ConcurrentHashMap.newKeySet<Send>()
    private val main=Handler(Looper.getMainLooper())
    private val receiptAction="com.hewei.hukori.SMS_SENT.${UUID.randomUUID()}"
    private val receiptReceiver:BroadcastReceiver=object:BroadcastReceiver() {
        override fun onReceive(context:Context?,intent:Intent?) {
            if(intent?.action!=receiptAction || intent.data?.scheme!="hukori-sms")return
            receiptOwners[intent.data?.host]?.received(intent,resultCode)
        }
    }
    private val receiptOwners:SharedReceiptOwners<Send> = SharedReceiptOwners<Send>({
        val filter=IntentFilter(receiptAction).apply { addDataScheme("hukori-sms") }
        if(Build.VERSION.SDK_INT>=33)context.registerReceiver(receiptReceiver,filter,"android.permission.MODIFY_PHONE_STATE",main,Context.RECEIVER_EXPORTED)
        else context.registerReceiver(receiptReceiver,filter,"android.permission.MODIFY_PHONE_STATE",main)
    },{
        try { context.unregisterReceiver(receiptReceiver) } catch(_:IllegalArgumentException) { /* Registration never completed. */ }
    })
    private fun acquireReceipt(send:Send) {
        val ready=CompletableFuture<Unit>()
        cleanup {
            try { receiptOwners.acquire(send.nonce,send);ready.complete(Unit) }
            catch(t:Throwable) { ready.completeExceptionally(t) }
        }
        // Only the SMS worker waits; DND/notifications/deadlines remain independent.
        ready.get()
    }
    private fun releaseReceipt(send:Send)=receiptOwners.release(send.nonce,send)
    private fun subscription(plan:SystemControlPlan,active:List<SubscriptionInfo> = subscriptions.activeSubscriptionInfoList
        ?: throw CapabilityUnavailable("无法读取活动 SIM")):Int {
        val selected=if(plan.text("sim")=="SLOT")active.firstOrNull { it.simSlotIndex==plan.int("slot") }?.subscriptionId
            else SubscriptionManager.getDefaultSmsSubscriptionId()
        if(selected==null || !hukoriValidSubscriptionId(selected) || active.none { it.subscriptionId==selected })
            throw CapabilityUnavailable("所选短信卡没有活动订阅，请选择有效 SIM")
        return selected
    }
    override fun execute(plan:SystemControlPlan,token:RunToken):Any {
        if(plan.provider==SystemControls.SMS) {
            val page=query(plan,token);return page.copy(items=page.items.filter { ControlResults.sms(plan,it) }).output()
        }
        require(plan.provider==SystemControls.SEND_SMS)
        token.check();require(sends.size<128) { "等待短信回执的任务达到上限" };val sub=subscription(plan)
        val parts=sender().divide(sub,plan.text("body"))
        require(parts.isNotEmpty() && parts.size<=64) { "短信分段数需在 1 至 64 之间" }
        val send=Send(token,parts.size,sub);sends+=send
        try {
            send.register()
            val submit=sender().prepare(sub,plan.text("address"),parts,send.intents)
            token.check()
            if(subscription(plan)!=sub) throw CapabilityUnavailable("所选短信订阅已变化，尚未提交")
            send.checkActive()
            submit()
        } catch(t:Throwable) { send.fail(t) }
        finally { send.submissionExited() }
        return ControlPending(send.future) { send.finish(cancelled=true) }
    }
    override fun read(plan:SystemControlPlan,token:RunToken):Any=query(plan,token)
    override fun matches(plan:SystemControlPlan,value:Any)=(value as ControlPage).exists { ControlResults.sms(plan,it) }
    override fun sampleKey(plan:SystemControlPlan)=listOf("sms",plan.text("folder"),plan.text("read"),plan.text("sim"),plan.text("slot"),plan.text("after"),plan.text("before"),plan.text("limit"))
    private fun query(plan:SystemControlPlan,token:RunToken):ControlPage {
        token.check()
        val profile=provider.prepare()
        token.check()
        val clauses=ArrayList<String>();val args=ArrayList<String>()
        fun where(column:String,op:String,value:Any) { clauses+="$column $op ?";args+=value.toString() }
        val folder=listOf("ALL","INBOX","SENT","DRAFT","OUTBOX","FAILED","QUEUED").indexOf(plan.text("folder"))
        if(folder>0)where("type","=",folder)
        if(plan.text("read")!="ANY")where("read","=",if(plan.text("read")=="READ")1 else 0)
        val simSelection=if(plan.text("sim")=="ANY")HukoriSmsSubscriptionSelection(profile.profile,null) else {
            val active=subscriptions.activeSubscriptionInfoList ?: throw CapabilityUnavailable("无法读取活动 SIM")
            HukoriSmsSubscriptionSelection(profile.profile,subscription(plan,active),active.map { it.subscriptionId }.toSet())
        }
        simSelection.predicate?.let { clauses+=it;args+=simSelection.arguments }
        plan.text("after").toLongOrNull()?.let { where("date",">=",it) }
        plan.text("before").toLongOrNull()?.let { where("date","<=",it) }
        val signal=CancellationSignal()
        val listener=ControlCancellation.listen(token) { cleanup { signal.cancel() } }
        try {
            val columns=arrayOf("_id","address","body","date","date_sent","type","read","sub_id")
            val query=Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION,clauses.joinToString(" AND ").ifEmpty { null })
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,args.toTypedArray())
                // The reviewed legacy provider drops Bundle LIMIT on its five-argument bridge.
                // Only its matched SQL/guard contract receives this fixed, bounded suffix.
                putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER,profile.sortOrder(plan.int("limit")))
                putInt(ContentResolver.QUERY_ARG_LIMIT,plan.int("limit")+1)
            }
            val cursor=context.contentResolver.query(Uri.parse("content://sms"),columns,query,signal)
                ?: throw CapabilityUnavailable("短信数据库未返回查询结果")
            return cursor.use {
                val indices=columns.associateWith(it::getColumnIndexOrThrow)
                val items=ArrayList<Map<String,Any?>>();var scanned=0;var complete=true;var chars=0
                while(it.moveToNext()) {
                    token.check()
                    if(scanned>=plan.int("limit")) { complete=false;break }
                    scanned++
                    val subscriptionIndex=indices.getValue("sub_id")
                    val subscriptionId=if(it.isNull(subscriptionIndex))null else it.getInt(subscriptionIndex)
                    if(!simSelection.belongs(subscriptionId)) { complete=false;continue }
                    val address=it.getString(indices.getValue("address")).orEmpty();val body=it.getString(indices.getValue("body")).orEmpty()
                    if(body.length>32768 || address.length>1024 || chars+body.length+address.length>262144) { complete=false;break }
                    chars+=address.length+body.length
                    items+=mapOf("id" to it.getLong(indices.getValue("_id")),"address" to address,"body" to body,
                        "date" to it.getLong(indices.getValue("date")),"dateSent" to it.getLong(indices.getValue("date_sent")),
                        "type" to it.getInt(indices.getValue("type")),"read" to (it.getInt(indices.getValue("read"))!=0),"subscriptionId" to subscriptionId)
                }
                ControlPage(items,complete,scanned)
            }
        } finally { listener.close() }
    }
    private inner class Send(private val token:RunToken,count:Int,private val subscription:Int) {
        val future=CompletableFuture<Any?>()
        val intents=ArrayList<PendingIntent>()
        private val results=AtomicIntegerArray(count).also { for(i in 0 until count)it.set(i,Int.MIN_VALUE) }
        private val completion=HukoriSmsCompletion { cancelled,error -> complete(cancelled,error) }
        private val cancellation=ControlCancellation.listen(token) { finish(cancelled=true) }
        val nonce=UUID.randomUUID().toString()
        private var alarm:AutoCloseable?=null
        fun received(intent:Intent,resultCode:Int) {
            if(completion.terminal || intent.data?.host!=nonce)return
            val index=intent.data?.lastPathSegment?.toIntOrNull() ?: return
            if(index !in 0 until results.length() || intent.getIntExtra("subscription",-1)!=subscription)return
            results.compareAndSet(index,Int.MIN_VALUE,resultCode)
            if((0 until results.length()).all { results.get(it)!=Int.MIN_VALUE })finish()
        }
        fun checkActive() { token.check(); if(completion.terminal) throw java.util.concurrent.CancellationException("短信发送已结束，尚未提交") }
        fun submissionExited()=completion.submissionExited()
        fun register() {
            checkActive()
            acquireReceipt(this)
            checkActive()
            for(index in 0 until results.length())intents+=PendingIntent.getBroadcast(context,index,
                Intent(receiptAction).setPackage(context.packageName).setData(Uri.parse("hukori-sms://$nonce/$index")).putExtra("subscription",subscription),
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
            alarm=after(60_000) { finish() }
        }
        fun fail(error:Throwable)=finish(error=error)
        fun finish(cancelled:Boolean=false,error:Throwable?=null)=completion.finish(cancelled,error)
        private fun complete(cancelled:Boolean,error:Throwable?) {
            try { cleanup {
                var failure:Throwable?=error
                try { releaseResources() } catch(t:Throwable) { if(failure==null)failure=t else failure.addSuppressed(t) }
                val result=ControlResults.sent((0 until results.length()).map { results.get(it).takeUnless { value -> value==Int.MIN_VALUE } },subscription)
                when { failure!=null->future.completeExceptionally(failure!!);cancelled->future.completeExceptionally(java.util.concurrent.CancellationException("短信等待已取消，已提交短信不会撤回"));else->future.complete(result) }
            } } catch(t:Throwable) { future.completeExceptionally(t) } // Binding keeps failed resources for explicit cleanup.
        }
        fun releaseResources() {
            check(completion.terminal && completion.releasedFromSubmission) { "短信发送仍在进行" }
            var error:Throwable?=null
            fun release(work:()->Unit) { try { work() } catch(t:Throwable) { if(error==null)error=t else error!!.addSuppressed(t) } }
            release { cancellation.close() }
            release { alarm?.close();alarm=null }
            val iterator=intents.iterator()
            while(iterator.hasNext()) { val intent=iterator.next();release { intent.cancel();iterator.remove() } }
            release { releaseReceipt(this) }
            if(error!=null)throw error!!
            sends.remove(this)
        }
    }
    override fun close() {
        var error:Throwable?=null
        sends.toList().forEach { send -> try { send.releaseResources() } catch(t:Throwable) { if(error==null)error=t else error!!.addSuppressed(t) } }
        if(error!=null)throw error!!
        sender?.close();sender=null
    }
}
