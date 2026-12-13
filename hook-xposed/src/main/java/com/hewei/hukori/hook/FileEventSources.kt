package com.hewei.hukori.hook

import com.hewei.hukori.files.FileWatchSession
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.HukoriFileWorkers
import com.hewei.hukori.runtime.TriggerRouter
import kotlinx.serialization.json.*

/** Updated on the module control worker; native delivery carries the captured user and revision. */
internal class FileEventSources(private val su: () -> String, private val emit: (TriggerEvent, Long) -> Unit,
    private val problem: (String, String?) -> Unit) : AutoCloseable {
    @Volatile private var session: FileWatchSession? = null
    private val epoch = java.util.concurrent.atomic.AtomicLong()
    private data class Scope(val user:Int,val watches:List<FileMediaTriggers.Watch>,val providers:Set<String>,val revision:Long)
    @Volatile private var scope: Scope? = null
    private fun selection(user:Int,plan:TriggerRouter.Plan):Scope {
        val watches=FileMediaTriggers.files.flatMap { plan.byKey[it].orEmpty() }.map { FileMediaTriggers.watch(it.trigger.spec) }
            .distinct().sortedBy { it.key }
        return Scope(user,watches,plan.providers.intersect(FileMediaTriggers.files),plan.revision)
    }
    fun ready(user:Int,plan:TriggerRouter.Plan):Boolean {
        val next=selection(user,plan);val current=scope ?: return false
        return !retired && current.user==next.user && current.watches==next.watches && current.providers==next.providers && session?.isAlive==true
    }
    private val worker=java.util.concurrent.ThreadPoolExecutor(1,1,1,java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue(1),{ task -> Thread(task,"hukori-file-watch-control").apply {
            isDaemon=true
            uncaughtExceptionHandler=Thread.UncaughtExceptionHandler { _,error ->
                epoch.incrementAndGet()
                FileMediaTriggers.files.forEach { runCatching { problem(it,"文件监听控制线程失败：${error.javaClass.simpleName}") } }
            }
        } }).apply { allowCoreThreadTimeOut(true) }
    @Volatile private var retired=false
    fun update(user: Int, plan: TriggerRouter.Plan) {
        check(!retired) { "File source retired" }
        // Latest control snapshot supersedes queued preparation; an in-flight launch keeps its owner.
        worker.queue.clear()
        worker.execute { try { if(!retired)updateNow(user,plan) } catch(error:Throwable) {
            FileMediaTriggers.files.forEach { problem(it,"文件监听准备失败：${error.message}".take(512)) }
        } }
    }
    private fun updateNow(user: Int, plan: TriggerRouter.Plan) {
        val next=selection(user,plan)
        val watches=next.watches
        val previous=scope
        if(previous?.user==user && previous.watches==watches && session?.isAlive==true) {
            scope=next
            FileMediaTriggers.files.forEach { problem(it,null) }
            return
        }
        if(previous?.user==user && previous.watches!=watches && previous.providers.intersect(next.providers).isNotEmpty())
            previous.providers.forEach { problem(it,"文件监听路径集合已变更，正在切换来源") }
        retireSession()
        if(watches.isEmpty() || retired)return
        check(watches.size<=128) { "文件监听最多 128 个不同路径配置" }
        val generation=epoch.get()
        val readiness=Any()
        var failed=false
        watches.forEach { it.key } // bind hashes before callbacks
        val source=try { HukoriFileWorkers.watch(su,watches.map { FileWatchSession.Watch(it.path,it.directory,it.recursive) }, { raw ->
            val captured=scope ?: next
            if(!retired && epoch.get()==generation && captured.user==user) {
                val watch=watches[raw.index]
                fun values()=buildMap<String,JsonElement> {
                    put("watchKey",JsonPrimitive(watch.key));put("path",JsonPrimitive(raw.path))
                    put("fileName",JsonPrimitive(raw.path.substringAfterLast('/')))
                    put("isDirectory",JsonPrimitive(raw.directory))
                    put("oldPath",raw.oldPath.takeIf(String::isNotEmpty)?.let(::JsonPrimitive) ?: JsonNull)
                    put("newPath",raw.newPath.takeIf(String::isNotEmpty)?.let(::JsonPrimitive) ?: JsonNull)
                }
                if(FileMediaTriggers.FILE_CHANGED in captured.providers && raw.kind in 1..4)emit(TriggerEvent(provider=FileMediaTriggers.FILE_CHANGED,userId=user,
                    values=values()+ ("change" to JsonPrimitive(listOf("CREATED","MODIFIED","MOVED","DELETED")[raw.kind-1]))),captured.revision)
                if(FileMediaTriggers.FILE_WRITTEN in captured.providers && !raw.directory && raw.proof in 1..3)emit(TriggerEvent(provider=FileMediaTriggers.FILE_WRITTEN,userId=user,
                    values=values()+("completionEvidence" to JsonPrimitive(listOf("CLOSE_WRITE","CLOSED_MOVE","MOVED_IN")[raw.proof-1]))),captured.revision)
            }
        }, { message ->
            synchronized(readiness) {
                failed=true
                if(epoch.get()==generation)FileMediaTriggers.files.forEach { problem(it,message.take(512)) }
            }
            if(epoch.get()==generation) {
                try { worker.execute {
                    if(epoch.get()==generation)try { retireSession() } catch(error:Exception) {
                        FileMediaTriggers.files.forEach { problem(it,"文件监听退出未完成：${error.message}".take(512)) }
                    }
                } } catch(_:java.util.concurrent.RejectedExecutionException) {
                    // An admitted plan update or close already owns retirement of this session.
                }
            }
        }) } catch(error:FileWatchSession.StartupException) {
            session=error.retainedSession();throw error
        }
        if(epoch.get()!=generation || retired){session=source;retireSession();return}
        session=source;scope=next
        synchronized(readiness) { if(source.isAlive && !failed)FileMediaTriggers.files.forEach { problem(it,null) } }
    }
    private fun retireSession() { epoch.incrementAndGet();scope=null;session?.close();session=null }
    override fun close() {
        retired=true;epoch.incrementAndGet()
        worker.queue.clear();worker.shutdown()
        check(worker.awaitTermination(18,java.util.concurrent.TimeUnit.SECONDS)) { "文件监听准备线程尚未退出" }
        retireSession()
    }
}
