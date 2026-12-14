package com.hewei.hukori.ipc

import android.graphics.Bitmap
import com.hewei.hukori.model.GlobalClipboardEntry
import com.hewei.hukori.model.GlobalClipboardReply
import com.hewei.hukori.model.GlobalClipboardRequest

/** Blocking operations are called on an owned I/O worker, never from composition or a Hook. */
interface GlobalClipboardPort {
    val userId: Int get() = 0
    fun iconContext(base: android.content.Context): android.content.Context {
        check(android.os.Process.myUid() / 100000 == userId) { "图标用户与当前应用不一致" }
        return base.applicationContext ?: base
    }
    fun request(request: GlobalClipboardRequest): GlobalClipboardReply
    fun entry(id: String): GlobalClipboardEntry
    fun thumbnail(id: String): Bitmap?
    fun observe(changed: (Long) -> Unit): AutoCloseable
}

/** Called serially on the UI session's I/O writer; only the app supplies durable drafts. */
interface GlobalClipboardDraftStore {
    fun load(): com.hewei.hukori.model.GlobalClipboardEditorDraft?
    fun save(draft: com.hewei.hukori.model.GlobalClipboardEditorDraft)
    fun clear()
}
