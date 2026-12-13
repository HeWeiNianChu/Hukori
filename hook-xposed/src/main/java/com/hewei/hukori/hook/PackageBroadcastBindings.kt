package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** A broadcast entry's return value is not an enqueue acknowledgement. Observe committed queues. */
internal object PackageBroadcastContracts {
    private const val am="com.android.server.am."
    const val record=am+"BroadcastRecord"
    data class Route(val owner:String,val methods:List<SystemMethodDescriptor>)
    private fun legacy(owner:String)=Route(owner,listOf("enqueueParallelBroadcastLocked","enqueueOrderedBroadcastLocked",
        "replaceParallelBroadcastLocked","replaceOrderedBroadcastLocked").map { name ->
        SystemMethodDescriptor(owner,name,listOf(record),if(name.startsWith("replace"))record else "void")
    })
    private fun modern(owner:String)=Route(owner,listOf(SystemMethodDescriptor(owner,"enqueueBroadcastLocked",listOf(record),"void")))
    val routes=listOf(legacy(am+"BroadcastQueue"),legacy(am+"BroadcastQueueImpl"),
        modern(am+"BroadcastQueueImpl"),modern(am+"BroadcastQueueModernImpl"))
    val fields=listOf(ApplicationSourceContracts.Field(record,"intent",listOf("android.content.Intent")),
        ApplicationSourceContracts.Field(record,"callingUid",listOf("int")),ApplicationSourceContracts.Field(record,"userId",listOf("int")),
        ApplicationSourceContracts.Field(record,"enqueueClockTime",listOf("long")))
    fun select(exists:(SystemMethodDescriptor)->Boolean):List<SystemMethodDescriptor> {
        val selected=routes.groupBy { it.owner }.values.flatMap { alternatives ->
            // An implementation with legacy enqueue/replace methods forwards its outer entry to
            // them. Bind those final commits. Distinct concrete queue classes can coexist.
            val route=alternatives.firstOrNull { candidate -> exists(candidate.methods.first()) }
            if(route==null)emptyList() else {
                check(route.methods.all(exists)){"package_queue_contract_incomplete：${route.owner}"}
                route.methods
            }
        }
        check(selected.isNotEmpty()){"package_queue_source_missing"}
        return selected
    }
    fun committed(replacement:Boolean,result:Any?,enqueueClockTime:Long,error:Throwable?):Boolean =
        error==null && if(replacement)result!=null else enqueueClockTime>0
}

internal class PackageBroadcastBindings(loader:ClassLoader):AutoCloseable {
    private val descriptors=PackageBroadcastContracts.select { spec ->
        try {
            val owner=Class.forName(spec.owner,false,loader)
            val record=Class.forName(PackageBroadcastContracts.record,false,loader)
            val method=owner.getDeclaredMethod(spec.name,record)
            check(SystemSourceMethods.typeName(method.returnType)==spec.result){"package_queue_signature_mismatch"}
            !Modifier.isAbstract(method.modifiers)
        } catch(_:ClassNotFoundException){false} catch(_:NoSuchMethodException){false}
    }
    private val access=ApplicationSourceAccess(loader,mapOf("queue" to ApplicationSourceContracts.Group(
        descriptors.map { ApplicationSourceContracts.Method("${it.owner}#${it.name}",listOf(it)) },PackageBroadcastContracts.fields)))
    init {
        try { access.prepare(setOf("queue"));access.requireReady("queue") }
        catch(failure:Throwable){access.close();throw failure}
    }
    val methods:List<Method> = descriptors.map { access.method("queue","${it.owner}#${it.name}") }
    fun get(record:Any,name:String):Any?=access.get(record,name)
    override fun close()=access.close()
}

/** Captures identity before the call, then publishes only a real queue commit on normal return. */
internal class PackageBroadcastObserver<C : Any>(
    private val replacement:Boolean,
    private val capture:(Any)->C?,
    private val enqueueTime:(Any)->Long,
    private val publish:(C)->Unit,
) : SystemEventSources.Observer {
    private data class Accepted<C>(val record:Any,val capture:C)
    override fun before(receiver:Any?,args:Array<Any?>):Any? {
        val record=requireNotNull(args[0])
        return capture(record)?.let {Accepted(record,it)}
    }
    override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
        @Suppress("UNCHECKED_CAST") val accepted=state as? Accepted<C> ?: return
        if(error!=null)return
        val time=if(replacement)0 else enqueueTime(accepted.record)
        if(PackageBroadcastContracts.committed(replacement,result,time,null))publish(accepted.capture)
    }
}
