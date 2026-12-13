package com.hewei.hukori.hook

import android.content.Context
import com.hewei.hukori.model.*
import java.lang.reflect.Executable

/** Preparation and disposal run on the existing control worker, never in a target callback. */
internal class FileMediaPeerSources(private val context: Context, private val loader: ClassLoader,
    private val install: (Executable,String,SystemEventSources.Observer) -> AutoCloseable,
    private val emit: (TriggerEvent,Long) -> Unit, private val problem: (String,String?) -> Unit) : AutoCloseable {
    private val sources=LinkedHashMap<String,FileMediaPeerSource>()
    fun update(providers: Set<String>, user: Int, revision: Long) {
        val wanted=buildMap<String,Set<String>> {
            providers.intersect(FileMediaTriggers.media).takeIf(Set<String>::isNotEmpty)?.let { put("media",it) }
            if(FileMediaTriggers.DOWNLOAD in providers)put("download",setOf(FileMediaTriggers.DOWNLOAD))
            if(FileMediaTriggers.SCREEN_RECORD in providers)put("record",setOf(FileMediaTriggers.SCREEN_RECORD))
        }
        (sources.keys-wanted.keys).forEach { key ->
            try { sources.getValue(key).close();sources.remove(key) }
            catch(error:Throwable) {
                val ids=when(key){"media"->FileMediaTriggers.media;"download"->setOf(FileMediaTriggers.DOWNLOAD);else->setOf(FileMediaTriggers.SCREEN_RECORD)}
                ids.forEach { problem(it,"事件来源退出未完成：${error.message}".take(512)) }
            }
        }
        wanted.forEach { (key,ids) ->
            try {
                val source=sources[key] ?: when(key) {
                    "media" -> MediaLibraryEventSource(context,loader,install,emit,problem)
                    "download" -> DownloadEventSource(context,loader,install,emit,problem)
                    else -> ScreenRecordEventSource(context,loader,install,emit,problem)
                }.also { sources[key]=it }
                source.update(ids,user,revision)

            } catch(error: Throwable) { ids.forEach { problem(it,"事件来源准备失败：${error.message}".take(512)) } }
        }
    }
    override fun close() {
        var failure: Throwable?=null
        sources.toMap().forEach { (key,source) -> try { source.close();sources.remove(key) } catch(t:Throwable) { if(failure==null)failure=t else failure!!.addSuppressed(t) } }
        failure?.let { throw it }
    }
}
internal abstract class FileMediaPeerSource(protected val context: Context, protected val loader: ClassLoader,
    private val install: (Executable,String,SystemEventSources.Observer) -> AutoCloseable,
    private val emit: (TriggerEvent,Long) -> Unit, protected val problem: (String,String?) -> Unit) : AutoCloseable {
    protected data class Scope(val ids:Set<String>,val user:Int,val revision:Long,
        val identities:Map<String,Any> = ids.associateWith { Any() })
    @Volatile protected var scope:Scope?=null
    private var resources:SourceResources?=null
    private var ready=false
    protected data class Hook(val method:Executable,val id:String,val observer:SystemEventSources.Observer)
    protected abstract fun prepare(methods:FileMediaSourceMethods):List<Hook>
    protected open fun reset() {}
    protected open fun warnings():Map<String,String> = emptyMap()
    fun update(ids:Set<String>,user:Int,revision:Long) {
        val previous=scope
        if(previous?.user!=user){scope=null;reset()}
        if(!ready && resources!=null){resources!!.close();resources=null}
        if(resources==null) {
            val owned=SourceResources();resources=owned
            try {
                val methods=FileMediaSourceMethods(context,loader)
                val hooks=methods.prepare { prepare(methods) }
                check(hooks.isNotEmpty()) { "没有匹配的真实事件来源" }
                hooks.forEach { owned.handles+=install(it.method,"file_media.${it.id}",owned.observer(it.observer)) }
                ready=true
            }catch(error:Throwable){runCatching { owned.close();resources=null }.onFailure(error::addSuppressed);throw error}
        }
        scope=Scope(ids,user,revision,ids.associateWith { id ->
            previous?.takeIf { it.user==user }?.identities?.get(id) ?: Any()
        })
        val diagnostics=warnings();ids.forEach { problem(it,diagnostics[it]) }
    }
    protected fun owns(captured:Scope,provider:String):Boolean {
        val current=scope ?: return false
        return current.user==captured.user && captured.identities[provider]?.let { it===current.identities[provider] }==true
    }
    protected fun publish(captured:Scope,event:TriggerEvent) {
        if(owns(captured,event.provider) && event.userId==captured.user && FileMediaTriggers.validEvent(event))emit(event,captured.revision)
    }
    override fun close() { scope=null;ready=false;reset();resources?.close();resources=null }
}
