package com.hewei.hukori.ipc

import android.os.*
import com.google.protobuf.ByteString
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.Executors

/** Permission callback derives user from authenticated caller, never from Request.user_id. */
class StoreEndpoint(private val users: UserStores,private val authorize: ()->Int,private val parallel:Boolean=false,
    private val gate:GenerationGate=GenerationGate(),
    private val variableRequest:((Int,com.hewei.hukori.model.VariableRequest)->com.hewei.hukori.model.VariableReply)?=null,
    private val variableCommit:((Int,P.Mutation,()->P.Commit)->P.Commit)?=null,
    private val flushVariables:((Int)->Unit)?=null,
    private val resetVariables:((Int,()->Unit)->Unit)?=null,
    private val clipboardRequest: ((Int, com.hewei.hukori.model.GlobalClipboardRequest) -> com.hewei.hukori.model.GlobalClipboardReply)? = null,
    private val clipboardFile: ((Int, String, String) -> ParcelFileDescriptor)? = null,
    private val changed: (Int,P.Commit)->Unit = { _,_-> }) : IHukoriStore.Stub() {
    companion object { const val VERSION=1;const val MAX_BYTES=256*1024;const val MAX_UPLOAD=64*1024*1024 }
    private val listeners=RemoteCallbackList<IHukoriStoreListener>()
    private val notify=Executors.newSingleThreadExecutor { r->Thread(r,"hukori-store-notify").apply { isDaemon=true } }
    private data class Upload(val uid:Int,val user:Int,val file:File,val touched:Long,val generation:Long)
    private val uploads=java.util.concurrent.ConcurrentHashMap<String,Upload>()
    private val clipboardListenerKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<IBinder>()
    private val clipboardListeners = object : RemoteCallbackList<IHukoriClipboardListener>() {
        override fun onCallbackDied(callback: IHukoriClipboardListener, cookie: Any?) {
            // Binder death may run under RemoteCallbackList's own lock.
            clipboardListenerKeys.remove(callback.asBinder())
        }
    }
    private val clipboardChanges = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private val clipboardQueued = java.util.concurrent.atomic.AtomicBoolean()
    private val clipboardClosed = java.util.concurrent.atomic.AtomicBoolean()
    private val clipboardNotify = java.util.concurrent.ThreadPoolExecutor(1, 1, 30, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(1), { runnable ->
            Thread(runnable, "hukori-clipboard-notify").apply {
                isDaemon = true
                uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, failure ->
                    android.util.Log.e("HukoriClipboard", "Clipboard listener delivery failed", failure)
                }
            }
        }).apply { allowCoreThreadTimeOut(true) }
    override fun registerClipboardListener(listener: IHukoriClipboardListener) = gate.withLease {
        val user = authorize()
        synchronized(clipboardListeners) {
            check(!clipboardClosed.get()) { "clipboard_closed" }
            // Re-registering the same Binder replaces its cookie without consuming a slot.
            val key = listener.asBinder()
            val existing = key in clipboardListenerKeys
            check(existing || clipboardListenerKeys.size < 32) { "clipboard_listener_limit" }
            clipboardListenerKeys.add(key)
            try { check(clipboardListeners.register(listener, user)) }
            catch (failure: Throwable) {
                if (!existing) clipboardListenerKeys.remove(key)
                throw failure
            }
        }
    }
    override fun unregisterClipboardListener(listener: IHukoriClipboardListener) {
        // Retirement blocks new work, but must still allow an owner to release its listener.
        if (!clipboardClosed.get()) authorize()
        synchronized(clipboardListeners) {
            clipboardListeners.unregister(listener)
            clipboardListenerKeys.remove(listener.asBinder())
        }
    }
    override fun openClipboard(id: String, kind: String): ParcelFileDescriptor = gate.withLease {
        val user = authorize()
        require(id.matches(Regex("[A-Za-z0-9-]{1,64}")) && kind in setOf("image", "thumbnail", "entry"))
        val identity = Binder.clearCallingIdentity()
        try { requireNotNull(clipboardFile) { "clipboard_unavailable" }(user, id, kind) }
        finally { Binder.restoreCallingIdentity(identity) }
    }
    fun notifyClipboard(user: Int, generation: Long) {
        if (clipboardClosed.get()) return
        clipboardChanges[user] = generation
        if (!clipboardQueued.compareAndSet(false, true)) return
        try { clipboardNotify.execute {
            try {
                while (clipboardChanges.isNotEmpty()) {
                    val changes = clipboardChanges.toMap()
                    changes.forEach { (user, generation) -> clipboardChanges.remove(user, generation) }
                    val count = clipboardListeners.beginBroadcast()
                    try { for (i in 0 until count) {
                        val selected = clipboardListeners.getBroadcastCookie(i) as Int
                        changes[selected]?.let { revision -> runCatching { clipboardListeners.getBroadcastItem(i).onClipboardChanged(revision) } }
                    } } finally { clipboardListeners.finishBroadcast() }
                }
            } finally {
                clipboardQueued.set(false)
                clipboardChanges.entries.firstOrNull()?.let { notifyClipboard(it.key, it.value) }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) { clipboardQueued.set(false) }
    }
    private val serial=Any()
    private val transfers=java.util.concurrent.ThreadPoolExecutor(1,2,30,java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(4),{r->Thread(r,"hukori-transfer").apply{isDaemon=true}})
    private val transferTimer=Executors.newSingleThreadScheduledExecutor{r->Thread(r,"hukori-transfer-timeout").apply{isDaemon=true}}
    private val outgoing=java.util.concurrent.ConcurrentHashMap.newKeySet<ParcelFileDescriptor>()
    private val transferSlots=java.util.concurrent.Semaphore(4)
    fun canReload():Boolean {
        val now=SystemClock.elapsedRealtime()
        synchronized(uploads) {uploads.entries.removeAll{(_,u)->if(now-u.touched>300000){u.file.delete();true}else false}}
        return outgoing.isEmpty()&&uploads.isEmpty()&&transfers.activeCount==0
    }
    fun close(){gate.pause();clipboardClosed.set(true);transfers.shutdownNow();transferTimer.shutdownNow();notify.shutdownNow();clipboardNotify.shutdownNow();clipboardListeners.kill();clipboardListenerKeys.clear();clipboardChanges.clear();outgoing.forEach{runCatching{it.close()}};outgoing.clear();listeners.kill()}
    fun awaitClosed(timeoutMs:Long):Boolean {
        val deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        return listOf(transfers,transferTimer,notify,clipboardNotify).all{it.awaitTermination((deadline-System.nanoTime()).coerceAtLeast(0),java.util.concurrent.TimeUnit.NANOSECONDS)}
    }
    override fun getTransportVersion():Int=gate.withLease{authorize();4}
    override fun openRule(bytes:ByteArray):ParcelFileDescriptor=gate.withLease {
        val user=authorize();require(bytes.size<=2048)
        val q=P.Request.parseFrom(bytes);require(q.version==VERSION&&q.userId==user&&q.operation=="rule")
        if(!transferSlots.tryAcquire())throw StoreException("transfer_busy")
        val identity=Binder.clearCallingIdentity()
        val data=try{users.withUser(user){users.get(user).store.rule(q.id)?.toByteArray() ?: throw StoreException("not_found")}}catch(e:Throwable){transferSlots.release();throw e}finally{Binder.restoreCallingIdentity(identity)}
        if(data.size>IndexedRuleStore.BODY_BYTES){transferSlots.release();throw StoreException("body_too_large")}
        val pipe=try{ParcelFileDescriptor.createReliablePipe()}catch(e:Throwable){transferSlots.release();throw e}
        outgoing.add(pipe[1])
        val timeout=try{transferTimer.schedule({runCatching{pipe[1].closeWithError("transfer_timeout")}},30,java.util.concurrent.TimeUnit.SECONDS)}
            catch(e:java.util.concurrent.RejectedExecutionException){outgoing.remove(pipe[1]);pipe.forEach{it.close()};transferSlots.release();throw StoreException("transfer_closed")}
        try{transfers.execute{
            try{ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use{it.write(data)}}catch(e:Exception){runCatching{pipe[1].closeWithError(e.message ?: "transfer_failed")}}finally{timeout.cancel(false);outgoing.remove(pipe[1]);transferSlots.release()}
        }}catch(e:java.util.concurrent.RejectedExecutionException){timeout.cancel(false);outgoing.remove(pipe[1]);pipe.forEach{it.close()};transferSlots.release();throw StoreException("transfer_busy")}
        pipe[0]
    }
    override fun openGesture(id:String):ParcelFileDescriptor=gate.withLease {
        val user=authorize();require(com.hewei.hukori.model.GestureCapabilities.validId(id))
        if(!transferSlots.tryAcquire())throw StoreException("transfer_busy")
        val identity=Binder.clearCallingIdentity()
        val metadata=try{users.withUser(user){GestureStore.metadata(users.get(user).store,id) ?: throw StoreException("gesture_missing")}}
            catch(t:Throwable){transferSlots.release();throw t}finally{Binder.restoreCallingIdentity(identity)}
        val pipe=try{ParcelFileDescriptor.createReliablePipe()}catch(t:Throwable){transferSlots.release();throw t}
        outgoing.add(pipe[1])
        val timeout=try{transferTimer.schedule({runCatching{pipe[1].closeWithError("transfer_timeout")}},60,java.util.concurrent.TimeUnit.SECONDS)}
            catch(t:Throwable){outgoing.remove(pipe[1]);pipe.forEach{it.close()};transferSlots.release();throw t}
        try{transfers.execute {
            try { writeReliableGesture(ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]),
                { failure -> pipe[1].closeWithError(failure.message?.take(512) ?: "gesture_transfer_failed") }) { output ->
                users.withUser(user){GestureStore.copy(users.get(user).store,metadata,output)}
            } }catch(t:Throwable){runCatching{pipe[1].closeWithError(t.message?.take(512) ?: "gesture_transfer_failed")}}
            finally{timeout.cancel(false);outgoing.remove(pipe[1]);transferSlots.release()}
        }}catch(t:Throwable){timeout.cancel(false);outgoing.remove(pipe[1]);pipe.forEach{it.close()};transferSlots.release();throw t}
        pipe[0]
    }
    override fun commitGesture(mutation:ParcelFileDescriptor):ByteArray=mutation.use { gate.withLease {
        val user=authorize()
        if(!transferSlots.tryAcquire())throw StoreException("transfer_busy")
        val identity=Binder.clearCallingIdentity()
        try {
            val stat=android.system.Os.fstat(mutation.fileDescriptor)
            require(android.system.OsConstants.S_ISREG(stat.st_mode) && stat.st_size in 1..MAX_UPLOAD.toLong()) { "gesture_transfer_size" }
            android.system.Os.lseek(mutation.fileDescriptor,0,android.system.OsConstants.SEEK_SET)
            val bytes=ParcelFileDescriptor.AutoCloseInputStream(mutation).use { input->
                val data=ByteArray(stat.st_size.toInt());java.io.DataInputStream(input).readFully(data);require(input.read()<0);data
            }
            val parsed=P.Mutation.parseFrom(bytes)
            require((parsed.putsList+parsed.removesList).any{it.domain in setOf(GestureStore.META,GestureStore.DATA)})
            commit(user,parsed,P.Response.newBuilder().setVersion(VERSION).setLibraryVersion(3)).build().toByteArray()
        } finally {Binder.restoreCallingIdentity(identity);transferSlots.release()}
    } }
    override fun request(bytes:ByteArray):ByteArray=gate.withLease{if(parallel)performRequest(bytes)else synchronized(serial){performRequest(bytes)}}
    override fun registerListener(listener: IHukoriStoreListener) { gate.withLease { listeners.register(listener,authorize()) } }
    override fun unregisterListener(listener: IHukoriStoreListener) { gate.withLease { authorize();listeners.unregister(listener) } }
    fun notifyVariableCommit(user:Int,commit:P.Commit) { broadcast(user,commit.generation) }
    fun notifyExternalCommit(user:Int,commit:P.Commit) { changed(user,commit);broadcast(user,commit.generation) }
    private fun broadcast(user:Int,generation:Long) { notify.execute {
        val n=listeners.beginBroadcast()
        try { repeat(n) { if(listeners.getBroadcastCookie(it)==user) runCatching { listeners.getBroadcastItem(it).onStoreChanged(user,generation) } } }
        finally { listeners.finishBroadcast() }
    } }
    private fun performRequest(bytes: ByteArray): ByteArray {
        var response=P.Response.newBuilder().setVersion(VERSION).setLibraryVersion(3)
        var authenticatedUser:Int?=null
        try {
            val user=authorize();authenticatedUser=user;require(bytes.size<=MAX_BYTES) { "request_too_large" }
            val request=P.Request.parseFrom(bytes)
            require(request.version==VERSION) { "protocol_version" };require(request.userId==user) { "user_mismatch" }
            val caller=Binder.getCallingUid();val identity=Binder.clearCallingIdentity()
            try {
                when(request.operation) {
                    "restore","clear" -> {
                        val perform={response=users.withUser(user,true){execute(user,caller,request)}}
                        resetVariables?.invoke(user,perform) ?: perform()
                    }
                    "clipboard","variables","commit","finish_upload" -> response=execute(user,caller,request)
                    else -> {
                        if(request.operation=="backup")flushVariables?.invoke(user)
                        response=users.withUser(user,request.operation=="select_engine"){execute(user,caller,request)}
                    }
                }
            } finally { Binder.restoreCallingIdentity(identity) }
        } catch(e: Throwable) {
            if(e is VirtualMachineError || e is ThreadDeath) throw e
            if(e is android.database.sqlite.SQLiteDatabaseCorruptException || (e is StoreException && e.code=="secret_unavailable"))
                authenticatedUser?.let { users.markReadOnly(it,e.message ?: "存储校验失败") }
            response=P.Response.newBuilder().setVersion(VERSION).setLibraryVersion(3).setError(if(e is StoreException)e.code else if(e is SecurityException)"forbidden" else "request_failed")
                .setMessage((e.message ?: e.javaClass.simpleName).take(512))
        }
        val encoded=response.build().toByteArray()
        return if(encoded.size<=MAX_BYTES) encoded else P.Response.newBuilder().setVersion(VERSION).setLibraryVersion(3).setError("response_too_large").build().toByteArray()
    }
    private fun execute(user:Int,caller:Int,q:P.Request): P.Response.Builder {
        val out=P.Response.newBuilder().setVersion(VERSION).setLibraryVersion(3)
        if(q.operation=="select_engine") { users.select(q.key);return out.setEngine(q.key) }
        if(q.operation=="hello") return out.setEngine(users.selection() ?: "pending")
        if(q.operation=="restore") {
                require(q.key=="RESTORE_HUKORI_BACKUP") { "confirmation_required" }
                users.restore(user);val result=P.Commit.newBuilder().setId("restore").setGeneration(users.get(user).store.generation()).setDurable(true).build()
                changed(user,result);broadcast(user,result.generation);return out.setGeneration(result.generation)
        }
        if(q.operation=="clear") {
                require(q.key=="DELETE_HUKORI_SYSTEM_DATA") { "confirmation_required" }
                uploads.entries.removeAll { (_,u)->if(u.user==user){u.file.delete();true}else false }
                users.clear(user);out.generation=0;changed(user,P.Commit.getDefaultInstance());broadcast(user,0);return out
        }
        if(q.operation=="clipboard") {
            val handler = clipboardRequest ?: throw StoreException("clipboard_unavailable")
            val body = q.payload.toStringUtf8()
            com.hewei.hukori.model.DictionaryValues.checkJsonDepth(body)
            val request = com.hewei.hukori.model.Wire.json.decodeFromString<com.hewei.hukori.model.GlobalClipboardRequest>(body)
            val reply = try { handler(user, request) }
                catch (failure: android.database.sqlite.SQLiteException) { throw StoreException("clipboard_storage_failed", failure.message ?: "剪贴板存储不可用") }
            val encoded = com.hewei.hukori.model.Wire.json.encodeToString(reply).toByteArray(Charsets.UTF_8)
            require(encoded.size <= MAX_BYTES - 4096) { "剪贴板结果超过传输预算，请分页或按 ID 读取完整内容" }
            return out.setPayload(ByteString.copyFrom(encoded))
        }
        if(q.operation=="variables") {
            val handler=variableRequest ?: throw StoreException("variables_unavailable")
            com.hewei.hukori.model.DictionaryValues.checkJsonDepth(q.payload.toStringUtf8())
            val request=com.hewei.hukori.model.Wire.json.decodeFromString<com.hewei.hukori.model.VariableRequest>(q.payload.toStringUtf8())
            return out.setPayload(ByteString.copyFromUtf8(com.hewei.hukori.model.Wire.json.encodeToString(handler(user,request))))
        }
        if(q.operation=="commit")return commit(user,q.mutation,out)
        if(q.operation=="finish_upload")return synchronized(uploads) {
            val u=uploads[q.uploadId] ?: throw StoreException("upload_missing");require(u.uid==caller&&u.user==user)
            val mutation=P.Mutation.parseFrom(u.file.readBytes())
            if(u.generation!=0L && mutation.expectedGeneration!=u.generation) throw StoreException("upload_generation")
            commit(user,mutation,out).also{uploads.remove(q.uploadId);u.file.delete()}
        }
        val opened=users.get(user);val store=opened.store
        out.generation=store.generation();out.readOnly=opened.readOnly;out.engine=store.engine;out.message=opened.problem
        fun writable() { if(opened.readOnly) throw StoreException("read_only") }
        when(q.operation) {
            "status" -> {}
            "rebuild_index" -> {writable();store.rebuildReadIndex()}
            "capabilities" -> out.payload=ByteString.copyFromUtf8(com.hewei.hukori.model.Wire.json.encodeToString(com.hewei.hukori.model.CapabilityPage.serializer(),
                CapabilityCatalog.query(store, com.hewei.hukori.model.Wire.json.decodeFromString(com.hewei.hukori.model.CapabilityQuery.serializer(), q.payload.toStringUtf8()))))
            "capability_usage" -> out.payload=ByteString.copyFromUtf8(com.hewei.hukori.model.Wire.json.encodeToString(kotlinx.serialization.builtins.ListSerializer(com.hewei.hukori.model.CapabilityUsage.serializer()),
                CapabilityCatalog.usage(store, com.hewei.hukori.model.CapabilityRef(q.id, q.offset.toInt()), q.key)))
            "query" -> {out.page=store.query(q.query);out.generation=out.page.generation}
            "rule" -> {
                val (generation,value)=store.backupSource.read {reader->
                    val generation=reader.get("m/generation")?.toString(Charsets.UTF_8)?.toLong() ?: 0
                    generation to (reader.get("b/${SearchIndex.hex(q.id)}") ?: throw StoreException("not_found"))
                }
                out.generation=generation
                if(q.generation!=0L && q.generation!=generation) throw StoreException("stale_read")
                out.readToken=ByteString.copyFrom(java.security.MessageDigest.getInstance("SHA-256").digest(value))
                require(q.offset in 0..value.size.toLong())
                out.totalBytes=value.size.toLong();out.payload=ByteString.copyFrom(value,q.offset.toInt(),minOf(MAX_BYTES-2048,value.size-q.offset.toInt()))
            }
            "entry" -> store.entry(q.domain,q.key)?.let { e ->
                out.readToken=ByteString.copyFrom(java.security.MessageDigest.getInstance("SHA-256").digest(e.toByteArray()))
                if(e.serializedSize>MAX_BYTES-2048) {
                    val v=e.value;require(q.offset in 0..v.size().toLong());out.totalBytes=v.size().toLong()
                    out.addEntries(e.toBuilder().setValue(v.substring(q.offset.toInt(),minOf(v.size(),q.offset.toInt()+MAX_BYTES-2048))))
                } else { out.addEntries(e);out.totalBytes=e.value.size().toLong() }
            }
            "entries" -> {
                for(e in store.entries(q.domain,q.key,50)) {
                    val row=if(e.serializedSize>MAX_BYTES-2048)e.toBuilder().clearValue().setChunked(true).build() else e
                    if(out.build().serializedSize+row.serializedSize>MAX_BYTES-2048)break
                    out.addEntries(row)
                }
            }
            "begin_upload" -> synchronized(uploads) {
                writable();val now=SystemClock.elapsedRealtime();uploads.entries.removeAll { (_,u)->if(now-u.touched>300000){u.file.delete();true}else false }
                check(uploads.size<2) { "too_many_uploads" };val id=UUID.randomUUID().toString()
                val dir=File(users.directory(user),"staging").apply { mkdirs() };val file=File(dir,"$id.part")
                android.system.Os.chmod(dir.path,448);file.createNewFile();android.system.Os.chmod(file.path,384)
                uploads[id]=Upload(caller,user,file,now,q.generation);out.uploadId=id
            }
            "upload" -> synchronized(uploads) {
                writable();val u=uploads[q.uploadId] ?: throw StoreException("upload_missing")
                require(u.uid==caller&&u.user==user && u.file.length()==q.offset && q.offset+q.payload.size()<=MAX_UPLOAD)
                RandomAccessFile(u.file,"rw").use { it.seek(q.offset);it.write(q.payload.toByteArray());it.fd.sync() }
                uploads[q.uploadId]=u.copy(touched=SystemClock.elapsedRealtime());out.totalBytes=u.file.length()
            }
            "backup" -> { writable();users.backup(user) }
            else -> throw StoreException("unknown_operation")
        }
        val status=store.readIndexStatus()
        out.readIndex=P.ReadIndex.newBuilder().setState(status.state).setSourceRevision(status.sourceRevision)
            .setIndexedRevision(status.indexedRevision).setPendingRules(status.pendingRules).setDetail(status.detail).build()
        return out
    }
    private fun commit(user:Int,mutation:P.Mutation,out:P.Response.Builder):P.Response.Builder {
        val perform={ users.withUser(user) {
            val opened=users.get(user)
            if(opened.readOnly)throw StoreException("read_only",opened.problem)
            opened.store.commit(mutation)
        } }
        val result=variableCommit?.invoke(user,mutation,perform) ?: perform()
        changed(user,result);broadcast(user,result.generation)
        return out.setCommit(result).setGeneration(result.generation)
    }

}
