package com.hewei.hukori.runtime

import com.hewei.hukori.model.SystemControlPlan

/** Bounded data only: platform handles and PendingIntents never enter node outputs. */
data class ControlPage(val items:List<Map<String,Any?>>,val complete:Boolean,val scanned:Int) {
    fun output()=mapOf("items" to items,"count" to items.size,"complete" to complete,"truncated" to !complete,"scanned" to scanned)
    fun exists(predicate:(Map<String,Any?>)->Boolean):Boolean {
        if(items.any(predicate))return true
        if(!complete)throw CapabilityUnavailable("查询结果不完整，无法确认不存在匹配项")
        return false
    }
}
object ControlResults {
    fun notification(plan:SystemControlPlan,item:Map<String,Any?>):Boolean =
        listOf("packageName","key","notificationId","tag","channelId","title","text").all { plan.matches(it,item[it]?.toString().orEmpty()) }
    fun sms(plan:SystemControlPlan,item:Map<String,Any?>)=plan.matches("address",item["address"]?.toString().orEmpty()) && plan.matches("body",item["body"]?.toString().orEmpty())
    fun sent(parts:List<Int?>,subscription:Int):Map<String,Any?> {
        val sent=parts.count { it==-1 };val unknown=parts.count { it==null }
        return mapOf("status" to when { sent==parts.size->"SENT";sent>0->"PARTIAL";unknown>0->"UNKNOWN";else->"FAILED" },
            "subscriptionId" to subscription,"sent" to sent,"complete" to (unknown==0),"delivered" to null,
            "parts" to parts.mapIndexed { index,code -> mapOf("part" to index+1,"resultCode" to code,"status" to when(code){-1->"SENT";null->"UNKNOWN";else->"FAILED"}) })
    }
}
object ControlCancellation {
    /** Callback must only dispatch bounded work; platform cancellation belongs on a cleanup lane. */
    fun listen(token:RunToken,callback:()->Unit):AutoCloseable=token.onCancellation(callback)
}
