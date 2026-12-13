package com.hewei.hukori.hook

import android.content.Intent
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Prepared AOSP and verified vendor signatures. Selection is by contract, never SDK. */
internal class ApplicationProcessCalls(
    private val service: Any, private val processList: Any,
    record: Class<*>, applicationInfo: Class<*>, hostingRecord: Class<*>,
) {
    private val integer = Int::class.javaPrimitiveType!!
    private val boolean = Boolean::class.javaPrimitiveType!!
    private val base = arrayOf(String::class.java, applicationInfo, boolean, integer, hostingRecord)
    private val start = find(service.javaClass, "startProcessLocked", record, *base, integer, boolean, boolean)
        ?: find(service.javaClass, "startProcessLocked", record, *base, integer, boolean, boolean, String::class.java)
        ?: find(service.javaClass, "startProcessLocked", record, *base, integer, boolean, boolean, boolean)
        ?: requireNotNull(find(service.javaClass, "startProcessLocked", record, *base, boolean, boolean, boolean)) { "进程启动契约不匹配" }
    private val lookup = find(processList.javaClass, "getProcessRecordLocked", record, String::class.java, integer)
        ?: requireNotNull(find(processList.javaClass, "getProcessRecordLocked", record, String::class.java, integer, boolean)) { "进程复用契约不匹配" }

    fun existing(name: String, uid: Int): Any? = call(lookup, processList,
        *if(lookup.parameterCount == 2) arrayOf<Any>(name, uid) else arrayOf<Any>(name, uid, true))

    fun start(name: String, info: Any, hosting: Any, callerPackage: String): Any? {
        // Keep crash throttling; never claim knownToBeDead or permit isolated starts.
        // Legacy keepIfLarge=true also prevents lookup from killing a cached process.
        val args = arrayListOf<Any?>(name, info, false, Intent.FLAG_FROM_BACKGROUND, hosting)
        if(start.parameterTypes[5] == integer) args.add(0) // EMPTY zygote policy
        args.add(false); args.add(false)
        if(args.size < start.parameterCount) args.add(if(start.parameterTypes.last()==String::class.java)callerPackage else true)
        return call(start, service, *args.toTypedArray())
    }

    private fun call(method: Method, owner: Any, vararg args: Any?): Any? = try {
        method.invoke(owner, *args)
    } catch(t: InvocationTargetException) { throw t.targetException }

    companion object {
    internal fun find(owner: Class<*>, name: String, result: Class<*>, vararg args: Class<*>): Method? {
        var type: Class<*>? = owner
        while(type != null) {
            try {
                return type.getDeclaredMethod(name, *args).also {
                    require(it.returnType == result) { "${owner.name}.$name 返回类型不匹配" }
                    it.isAccessible = true
                }
            } catch(_: NoSuchMethodException) { type = type.superclass }
        }
        return null
    }
}
}

/** Newer PSC-based records renamed the same detached package-membership accessor. */
internal class ApplicationProcessPackages(record: Class<*>) {
    private val read = ApplicationProcessCalls.find(record,"getProcessPackageNames",Array<String>::class.java)
        ?: requireNotNull(ApplicationProcessCalls.find(record,"getPackageList",Array<String>::class.java)) { "进程包归属契约不匹配" }
    fun names(record: Any): Array<String> {
        @Suppress("UNCHECKED_CAST")
        return try { read.invoke(record) as? Array<String> ?: emptyArray() }
        catch(t:InvocationTargetException) { throw t.targetException }
    }
}
