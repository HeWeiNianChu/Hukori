package com.hewei.hukori.hook

import java.lang.reflect.Method
import com.hewei.hukori.runtime.HukoriMethodContracts

/** Subscriber and attribution positions are verified independently for text and multipart. */
internal object HukoriSmsContracts {
    data class Send(val method: Method, val attribution: Boolean) {
        fun arguments(sub: Int, pkg: String, attributionTag: String?, address: String, content: Any, sent: Any): Array<Any?> =
            if(attribution) arrayOf(sub, pkg, attributionTag, address, null, content, sent, null, true, 0L)
            else arrayOf(sub, pkg, address, null, content, sent, null, true)
    }
    fun send(api: Class<*>, pendingIntent: Class<*>, multipart: Boolean): Send {
        val string = String::class.java
        val content = if(multipart) java.util.List::class.java else string
        val receipt = if(multipart) java.util.List::class.java else pendingIntent
        val name = if(multipart) "sendMultipartTextForSubscriber" else "sendTextForSubscriber"
        val modern = arrayOf(Integer.TYPE, string, string, string, string, content, receipt, receipt, java.lang.Boolean.TYPE, java.lang.Long.TYPE)
        val legacy = arrayOf(Integer.TYPE, string, string, string, content, receipt, receipt, java.lang.Boolean.TYPE)
        for((args, attribution) in listOf(modern to true, legacy to false)) {
            val method = HukoriMethodContracts.optional(api, name, Void.TYPE, *args) ?: continue
            return Send(method, attribution)
        }
        throw NoSuchMethodException("${api.name}#$name subscriber contract")
    }
}

/** Logical completion can happen during registration or Binder submission. Resource cleanup
 * starts only after the worker's actual exit; a late callback cannot schedule it twice. */
internal class HukoriSmsCompletion(private val cleanup: (Boolean, Throwable?) -> Unit) {
    private val lock = Any()
    private var exited = false
    private var done = false
    private var scheduled = false
    private var cancelled = false
    private var failure: Throwable? = null
    val terminal get() = synchronized(lock) { done }
    val releasedFromSubmission get() = synchronized(lock) { exited }
    fun finish(cancelled: Boolean = false, error: Throwable? = null) {
        val run = synchronized(lock) {
            if(done) return
            done = true; this.cancelled = cancelled; failure = error
            if(exited) { scheduled = true; true } else false
        }
        if(run) cleanup(cancelled, error)
    }
    fun submissionExited() {
        val completion = synchronized(lock) {
            check(!exited); exited = true
            if(!done || scheduled) null else { scheduled = true; cancelled to failure }
        }
        completion?.let { cleanup(it.first, it.second) }
    }
}
