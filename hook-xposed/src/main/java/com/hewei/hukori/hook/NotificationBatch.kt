package com.hewei.hukori.hook

import com.hewei.hukori.runtime.DeadlineExceeded
import java.util.concurrent.CancellationException

/** Each candidate gets one targeted recheck. A failure never hides earlier submissions. */
internal object NotificationBatch {
    fun <T:Any> run(candidates:List<T>,key:(T)->String,check:()->Unit,refresh:(T)->T?,same:(T,T)->Boolean,
        submit:(T)->Unit,rejected:(Exception)->Boolean):List<Map<String,Any?>> = candidates.map { before->
        val id=key(before)
        try {
            check()
            val current=refresh(before)
            if(current==null || !same(before,current))mapOf("key" to id,"status" to "GONE_OR_CHANGED")
            else { check();submit(current);mapOf("key" to id,"status" to "SUBMITTED") }
        } catch(e:CancellationException) { throw e }
        catch(e:DeadlineExceeded) { throw e }
        catch(e:Exception) { mapOf("key" to id,"status" to if(rejected(e))"REJECTED" else "UNKNOWN", "error" to (e.message ?: e.javaClass.simpleName).take(512)) }
    }
}
