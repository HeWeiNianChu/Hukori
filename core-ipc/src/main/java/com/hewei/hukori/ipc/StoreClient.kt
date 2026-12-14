package com.hewei.hukori.ipc

import com.google.protobuf.ByteString
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P
import java.util.UUID

class StoreClient(val remote: IHukoriStore,val user: Int,private val useFileDescriptors:Boolean=true) {
    private val transport by lazy {runCatching{remote.transportVersion}.getOrDefault(1)}
    fun request(operation:String,configure:P.Request.Builder.()->Unit = {}): P.Response {
        val request=P.Request.newBuilder().setVersion(StoreEndpoint.VERSION).setUserId(user).setOperation(operation).apply(configure).build()
        require(request.serializedSize<=StoreEndpoint.MAX_BYTES)
        val reply=P.Response.parseFrom(remote.request(request.toByteArray()))
        if(reply.version!=StoreEndpoint.VERSION) throw StoreException("protocol_version")
        if(reply.error.isNotEmpty()) throw StoreException(reply.error,reply.message.ifEmpty { reply.error })
        return reply
    }
    fun variables(query:com.hewei.hukori.model.VariableRequest):com.hewei.hukori.model.VariableReply = com.hewei.hukori.model.Wire.json.decodeFromString(
        request("variables") { payload=ByteString.copyFromUtf8(com.hewei.hukori.model.Wire.json.encodeToString(query)) }.payload.toStringUtf8())
    fun clipboard(query: com.hewei.hukori.model.GlobalClipboardRequest): com.hewei.hukori.model.GlobalClipboardReply =
        com.hewei.hukori.model.Wire.json.decodeFromString(request("clipboard") {
            payload = ByteString.copyFromUtf8(com.hewei.hukori.model.Wire.json.encodeToString(query))
        }.payload.toStringUtf8())
    fun clipboardEntry(id: String): com.hewei.hukori.model.GlobalClipboardEntry {
        check(transport >= 4) { "剪贴板运行时需要更新" }
        android.os.ParcelFileDescriptor.AutoCloseInputStream(remote.openClipboard(id, "entry")).use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16384)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= 1024 * 1024) { "clipboard_body_too_large" }
                output.write(buffer, 0, count)
            }
            val bytes = output.toByteArray()
            return com.hewei.hukori.model.Wire.json.decodeFromString(bytes.toString(Charsets.UTF_8))
        }
    }
    fun observeClipboard(changed: (Long) -> Unit): AutoCloseable {
        check(transport >= 4) { "剪贴板运行时需要更新" }
        val listener = object : IHukoriClipboardListener.Stub() {
            override fun onClipboardChanged(generation: Long) = changed(generation)
        }
        remote.registerClipboardListener(listener)
        return AutoCloseable {
            try { remote.unregisterClipboardListener(listener) }
            catch (_: android.os.DeadObjectException) { /* The owning process and its callback list are gone. */ }
        }
    }
    fun query(q:P.Query)=request("query") { query=q }.page
    fun rule(id:String): P.Rule {
        var generation=0L;val result=java.io.ByteArrayOutputStream();var readToken:ByteString?=null
        do {
            val chunk=request("rule") { this.id=id;offset=result.size().toLong();this.generation=generation }
            require(chunk.totalBytes<=IndexedRuleStore.BODY_BYTES)
            if(result.size()==0 && chunk.totalBytes>StoreEndpoint.MAX_BYTES && useFileDescriptors && transport>=2)return ruleFromDescriptor(id)
            if(generation!=0L && generation!=chunk.generation) throw StoreException("stale_read")
            if(readToken!=null&&readToken!=chunk.readToken)throw StoreException("stale_read")
            readToken=chunk.readToken
            generation=chunk.generation;result.write(chunk.payload.toByteArray())
            if(result.size().toLong()==chunk.totalBytes) break
            require(!chunk.payload.isEmpty && result.size()<chunk.totalBytes)
        } while(true)
        return P.Rule.parseFrom(result.toByteArray())
    }
    fun ruleFromDescriptor(id:String):P.Rule {
        if(!useFileDescriptors||transport<2)return rule(id)
        val request=P.Request.newBuilder().setVersion(StoreEndpoint.VERSION).setUserId(user).setOperation("rule").setId(id).build()
        val descriptor=remote.openRule(request.toByteArray())
        android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use{input->
            val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(32768)
            while(true){val read=input.read(buffer);if(read<0)break;require(output.size()+read<=IndexedRuleStore.BODY_BYTES);output.write(buffer,0,read)}
            descriptor.checkError();return P.Rule.parseFrom(output.toByteArray())
        }
    }
    fun entries(domain:String): List<P.Entry> {
        val all=ArrayList<P.Entry>();var key=""
        while(true) {
            val page=request("entries") { this.domain=domain;this.key=key }.entriesList
            if(page.isEmpty()) break
            all+=page.map { if(it.chunked) entry(it.domain,it.key) ?: throw StoreException("stale_read") else it };key=page.last().key
        }
        return all
    }
    fun entry(domain:String,key:String): P.Entry? {
        val out=java.io.ByteArrayOutputStream();var result:P.Entry?=null;var generation=0L;var readToken:ByteString?=null
        while(true) {
            val response=request("entry") { this.domain=domain;this.key=key;offset=out.size().toLong() }
            if(response.entriesCount==0) return null
            if(generation!=0L && generation!=response.generation) throw StoreException("stale_read")
            if(readToken!=null&&readToken!=response.readToken)throw StoreException("stale_read")
            readToken=response.readToken
            generation=response.generation;result=response.entriesList.single();out.write(result.value.toByteArray())
            require(out.size()<=IndexedRuleStore.BODY_BYTES)
            if(out.size().toLong()==response.totalBytes) break
            require(!result.value.isEmpty)
        }
        return result!!.toBuilder().setValue(ByteString.copyFrom(out.toByteArray())).build()
    }
    fun copyGesture(id:String,output:java.io.OutputStream) {
        require(transport>=3) { "手势资源需要加载新版系统存储" }
        val fd=remote.openGesture(id)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use{input->
            val buffer=ByteArray(32768);var total=0L
            while(true){val n=input.read(buffer);if(n<0)break;total+=n;require(total<=com.hewei.hukori.model.GestureLimits.BYTES);output.write(buffer,0,n)}
            fd.checkError()
        }
    }
    fun commitGesture(value:P.Mutation,directory:java.io.File):P.Commit {
        require(transport>=3) { "手势资源需要加载新版系统存储" }
        val mutation=value.toBuilder().apply{if(requestId.isBlank())requestId=UUID.randomUUID().toString()}.build()
        require(mutation.serializedSize<=StoreEndpoint.MAX_UPLOAD)
        val file=java.io.File.createTempFile("hukori-gesture-transfer-",".pb",directory)
        try {
            file.outputStream().use{mutation.writeTo(it)}
            val bytes=android.os.ParcelFileDescriptor.open(file,android.os.ParcelFileDescriptor.MODE_READ_ONLY).use{remote.commitGesture(it)}
            val reply=P.Response.parseFrom(bytes);require(reply.version==StoreEndpoint.VERSION)
            if(reply.error.isNotEmpty())throw StoreException(reply.error,reply.message)
            return reply.commit
        } finally {file.delete()}
    }
    fun commit(value:P.Mutation): P.Commit {
        val mutation=value.toBuilder().apply { if(requestId.isBlank()) requestId=UUID.randomUUID().toString() }.build()
        if(mutation.serializedSize<StoreEndpoint.MAX_BYTES-2048) return request("commit") { this.mutation=mutation }.commit
        val data=mutation.toByteArray();require(data.size<=StoreEndpoint.MAX_UPLOAD)
        val upload=request("begin_upload") { generation=mutation.expectedGeneration }.uploadId
        var at=0
        while(at<data.size) {
            val size=minOf(128*1024,data.size-at)
            request("upload") { uploadId=upload;offset=at.toLong();payload=ByteString.copyFrom(data,at,size) };at+=size
        }
        return request("finish_upload") { uploadId=upload }.commit
    }
}
