package com.hewei.hukori.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.hewei.hukori.model.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URI

object ShareActions {
    private fun readBounded(stream: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
        while(out.size() <= CommandTransfer.MAX_INPUT_BYTES) {
            val count = stream.read(buffer,0,minOf(buffer.size,CommandTransfer.MAX_INPUT_BYTES + 1-out.size()))
            if(count < 0) break
            out.write(buffer,0,count)
        }
        return out.toByteArray()
    }
    fun share(context: Context, rules: List<RuleDefinition>, collections: List<CommandCollection> = emptyList(), components: List<CapabilityDefinition> = emptyList(),
        extraGestures:Set<String> = emptySet(), dynamicConfirmed:Boolean=false): Boolean {
        val repository=(context.applicationContext as com.hewei.hukori.HukoriApplication).repository
        val dependencies=GestureReferences.collect(rules,components) { ref->components.firstOrNull{it.key==ref.key} ?: repository.capability(ref) }
        if(dependencies.dynamic.isNotEmpty() && !dynamicConfirmed) {
            repository.gestureShareRequest.value=GestureShareRequest(rules,collections,components,dependencies);return false
        }
        val dir = File(context.cacheDir, "shares").apply { mkdirs() }
        val ids=dependencies.ids+extraGestures
        val bundled=ids.isNotEmpty() || dependencies.dynamic.isNotEmpty()
        val file = File.createTempFile("Hukori-", ".${if(bundled)"hukori" else "json"}", dir)
        val assets=ImageAssetStore.get(context).export(WallpaperAction.references(rules,components))
        val text=CommandTransfer.export(rules, collections, components,repository.contextMenus.value.entries,assets)
        val resources=mutableListOf<GestureResource>()
        try {
            if(bundled) {
                ids.forEach{resources+=repository.exportGesture(it,dir)}
                val command=Wire.json.decodeFromString<CommandShare>(text)
                file.outputStream().use{GesturePackage.write(it,command,resources,dependencies.dynamic)}
            } else file.writeText(text)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.share", file)
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = if(bundled)"application/octet-stream" else "application/json"; putExtra(Intent.EXTRA_STREAM, uri)
                clipData = android.content.ClipData.newUri(context.contentResolver, "应弦指令", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }, "分享指令").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return true
        } catch(t:Throwable){file.delete();throw t}finally{resources.forEach{it.file.delete()}}
    }
    fun readPreview(context:Context,uri:Uri):ImportPreview {
        val name=context.contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)?.use { if(it.moveToFirst())it.getString(0) else "" }.orEmpty()
        if(!name.endsWith(".pb",true))return context.contentResolver.openInputStream(uri)?.use{readPreview(context,it)} ?: error("无法读取文件")
        val data=context.contentResolver.openInputStream(uri)?.use { input ->
            val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
            while(true){val n=input.read(buffer);if(n<0)break;require(out.size()+n<=64*1024*1024);out.write(buffer,0,n)};out.toByteArray()
        } ?: error("无法读取文件")
        return com.hewei.hukori.store.ShortXPbImport.parse(data,name)
    }
    fun readPreview(context:Context,stream:java.io.InputStream):ImportPreview {
        val input=java.io.PushbackInputStream(stream.buffered(),4);val prefix=ByteArray(4)
        var n=0
        while(n<4) { val count=input.read(prefix,n,4-n);if(count<0)break;require(count>0);n+=count }
        if(n>0)input.unread(prefix,0,n)
        return if(n==4 && prefix[0]==80.toByte() && prefix[1]==75.toByte())GesturePackage.read(input,File(context.cacheDir,"gesture-import"))
        else {val bytes=readBounded(input);require(bytes.size<=CommandTransfer.MAX_INPUT_BYTES);CommandTransfer.parse(bytes.toString(Charsets.UTF_8))}
    }
    fun read(context: Context, uri: Uri): String = context.contentResolver.openInputStream(uri)?.use { stream ->
        val bytes = readBounded(stream)
        require(bytes.size <= CommandTransfer.MAX_INPUT_BYTES) { "文件超过 64 MB" }; bytes.toString(Charsets.UTF_8)
    } ?: error("无法读取文件")
    fun download(context:Context,raw: String): ImportPreview {
        var url = URI(raw.trim()).toURL()
        repeat(6) {
            require(url.protocol == "https") { "请输入 HTTPS 分享链接" }
            val connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 12000; readTimeout = 20000; instanceFollowRedirects = false
                setRequestProperty("Accept", "application/octet-stream,application/zip,application/json,text/plain")
            }
            try {
                if(connection.responseCode in 300..399) {
                    url = URI(url.toString()).resolve(connection.getHeaderField("Location") ?: error("无效重定向")).toURL()
                } else {
                    check(connection.responseCode in 200..299) { "下载失败：HTTP ${connection.responseCode}" }
                    return connection.inputStream.use { stream -> readPreview(context,stream) }
                }
            } finally { connection.disconnect() }
        }
        error("重定向次数过多")
    }
}
