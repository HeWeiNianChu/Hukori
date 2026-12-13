package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import com.hewei.hukori.network.*
import kotlinx.serialization.json.encodeToJsonElement
import java.io.Closeable
import java.util.concurrent.*

interface HukoriNetworkPort:HukoriHttpPort {
    val control:Executor
    fun download(spec:HukoriDownloadSpec,complete:(Result<HukoriDownloadTaskSnapshot>)->Unit):Closeable
}
object HukoriNetworkRuntime {
    fun register(handlers:CapabilityHandlers,host:RuntimeHost,port:HukoriNetworkPort) {
        handlers.registerPrepared(HukoriNetworkActions.HTTP,{ node ->
            val spec=HukoriNetworkActions.http(node); HukoriNetworkActions.validate(node)
            PreparedScript { bindings,token ->
                token.check(); host.checkScope(token.executionScope)
                val owner=VariableInvocation.current()?.owner
                val source=RuntimeInputReferences(host,bindings,owner)
                val dependencies=spec.requests.flatMap(HukoriNetworkActions::texts).flatMap { InputReferences.dependencies(it,source) }.toSet()
                val captured=dependencies.associateWith { (kind,name) -> source.get(kind,name)?.let { InputReferences.Value(InputReferences.render(it.value)) } }
                val frozenNames=InputReferences.Kind.entries.associateWith { kind -> dependencies.filter { it.first==kind }.map{it.second} }
                val future=CompletableFuture<Any?>()
                val handle=HukoriHttpBatchRunner(port,port.control).run(spec,{ request,previous ->
                    token.check(); host.checkScope(token.executionScope)
                    HukoriNetworkActions.resolve(request,object:InputReferences.Source {
                        override fun names(kind:InputReferences.Kind)=if(kind==InputReferences.Kind.CONTEXT) (frozenNames.getValue(kind)+previous.keys).distinct() else frozenNames.getValue(kind)
                        override fun get(kind:InputReferences.Kind,name:String):InputReferences.Value? =
                            if(kind==InputReferences.Kind.CONTEXT && name.substringBefore('.').substringBefore('[') in previous)ReferencePaths.binding(previous,name)?.let { InputReferences.Value(it.value) }
                            else captured[kind to name]
                    })
                }) { result -> result.fold({ value ->
                    try { token.check(); host.checkScope(token.executionScope); future.complete(value) } catch(t:Throwable) { future.completeExceptionally(t) }
                },future::completeExceptionally) }
                PendingAction(future) { handle.close() }
            }
        },ConditionHandler { error("HTTP 请求不能作为条件") })
        handlers.registerPrepared(HukoriNetworkActions.DOWNLOAD,{ node ->
            val configured=HukoriNetworkActions.download(node); HukoriNetworkActions.validate(node)
            PreparedScript { bindings,token ->
                token.check(); host.checkScope(token.executionScope)
                val spec=HukoriNetworkActions.resolve(configured,RuntimeInputReferences(host,bindings))
                val future=CompletableFuture<Any?>()
                val handle=port.download(spec) { result -> result.fold({ snapshot ->
                    try { token.check(); host.checkScope(token.executionScope); future.complete(HukoriNetworkActionResult(HukoriNetworkActions.outputs(spec,snapshot),HukoriNetworkActions.native(Wire.json.encodeToJsonElement(snapshot)),"downloadResult")) }
                    catch(t:Throwable) { future.completeExceptionally(t) }
                },future::completeExceptionally) }
                PendingAction(future) { handle.close() }
            }
        },ConditionHandler { error("下载文件不能作为条件") })
    }
}
