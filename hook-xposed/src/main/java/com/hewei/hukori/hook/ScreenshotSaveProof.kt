package com.hewei.hukori.hook

import java.net.URI

/** Original-call evidence only; no media query, file read, bitmap retention or periodic work. */
internal class ScreenshotSaveProof {
    private val committed = LinkedHashSet<String>()
    private val written = LinkedHashSet<String>()
    private val sized = LinkedHashSet<String>()
    fun commit(uri: String?, rows: Int, pending: Int?) { if(rows == 1 && (pending == null || pending == 0)) key(uri)?.let { if(committed.size < 4) committed += it } }
    fun written(uri: String?, compressed: Boolean, helper: Boolean) { if(compressed && helper) key(uri)?.let { if(written.size < 4) written += it } }
    fun size(uri: String?, value: Int) { if(value > 0) key(uri)?.let { if(sized.size < 4) sized += it } }
    fun hasWrite(uri:String?)=key(uri)?.let{it in written}==true
    fun complete(uri: String?, oplus: Boolean) = key(uri)?.let { it in committed && it in if(oplus) sized else written } == true
    companion object {
        fun key(value: String?): String? = try {
            val uri = URI(value ?: "")
            if(value == null || value.length > 2048 || uri.scheme != "content" || uri.rawFragment != null ||
                uri.rawAuthority?.matches(Regex("(?:[0-9]+@)?media")) != true || uri.rawPath?.matches(Regex("/[A-Za-z0-9_/-]+/[0-9]+")) != true ||
                uri.rawQuery !in setOf(null,"notifyMtp=1")) null else "content://${uri.rawAuthority}${uri.rawPath}"
        } catch (_: Exception) { null }
        fun updatedUri(uri: String?, selection: String?, args: Array<String>?): String? = when {
            selection == null && args == null -> key(uri)
            selection == "_id=?" && args?.size == 1 && args[0].matches(Regex("[0-9]+")) -> key("${uri?.trimEnd('/')}/${args[0]}")
            else -> null
        }
        fun user(uri: String?): Int? = try { URI(uri ?: "").rawUserInfo?.toIntOrNull() } catch (_: Exception) { null }
    }
}
