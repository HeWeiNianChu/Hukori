package com.hewei.hukori.data

import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import com.hewei.hukori.ipc.GlobalClipboardPort
import com.hewei.hukori.ipc.StoreClient
import com.hewei.hukori.model.GlobalClipboardRequest

/** Each page binds to one authenticated connection; reconnect creates a fresh subscription. */
class GlobalClipboardRepository(private val client: StoreClient) : GlobalClipboardPort {
    override val userId get() = client.user
    override fun request(request: GlobalClipboardRequest) = client.clipboard(request)
    override fun entry(id: String) = client.clipboardEntry(id)
    override fun thumbnail(id: String) = ParcelFileDescriptor.AutoCloseInputStream(client.remote.openClipboard(id, "thumbnail")).use {
        BitmapFactory.decodeStream(it)
    }
    override fun observe(changed: (Long) -> Unit) = client.observeClipboard(changed)
}

/** Reuses the encrypted draft domain through the captured user's authenticated store connection. */
class GlobalClipboardDraftRepository(client: StoreClient) : com.hewei.hukori.ipc.GlobalClipboardDraftStore {
    private val user = client.user
    @Volatile private var client = client
    private val key = "clipboard:$user:editor"

    /** A reconnect may settle an old draft only through the same authenticated user. */
    fun reconnect(next: StoreClient) {
        require(next.user == user) { "剪贴板草稿用户不匹配" }
        client = next
    }
    // Each call captures one connection; the session drains old writes before a new editor loads.
    override fun load(): com.hewei.hukori.model.GlobalClipboardEditorDraft? =
        client.entry("draft", key)?.value?.toStringUtf8()?.let { com.hewei.hukori.model.Wire.json.decodeFromString(it) }

    override fun save(draft: com.hewei.hukori.model.GlobalClipboardEditorDraft) {
        val body = com.hewei.hukori.model.Wire.json.encodeToString(draft)
        require(body.toByteArray().size <= com.hewei.hukori.store.IndexedRuleStore.BODY_BYTES)
        client.commit(com.hewei.hukori.store.proto.StoreProto.Mutation.newBuilder().addPuts(
            com.hewei.hukori.store.proto.StoreProto.Entry.newBuilder().setDomain("draft").setKey(key)
                .setValue(com.google.protobuf.ByteString.copyFromUtf8(body))).build())
    }
    override fun clear() {
        client.commit(com.hewei.hukori.store.proto.StoreProto.Mutation.newBuilder().addRemoves(
            com.hewei.hukori.store.proto.StoreProto.Entry.newBuilder().setDomain("draft").setKey(key)).build())
    }
}
