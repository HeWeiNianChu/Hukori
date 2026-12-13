package com.hewei.hukori.hook

import android.os.IBinder
import com.hewei.hukori.ipc.IHukoriPanelHost
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*

/** Borrowed Binder endpoint. Calls are made only from isolated control lanes, never NMS locks. */
internal class NotificationPanelConnection(private val connected: () -> Unit) : AutoCloseable {
    private class Peer(val host: IHukoriPanelHost, val death: IBinder.DeathRecipient)
    private val lock = Any()
    @Volatile private var peer: Peer? = null
    @Volatile private var closed = false
    val ready get() = !closed && peer?.host?.asBinder()?.isBinderAlive == true
    fun attach(host: IHukoriPanelHost) {
        val binder = host.asBinder(); val death = IBinder.DeathRecipient { detach(host) }
        binder.linkToDeath(death, 0)
        var accepted = false
        val old = synchronized(lock) {
            if (closed || !binder.isBinderAlive || peer?.host?.asBinder() == binder) null
            else peer.also { peer = Peer(host, death); accepted = true }
        }
        if (!accepted) { binder.unlinkToDeath(death, 0); return }
        old?.let { it.host.asBinder().unlinkToDeath(it.death, 0) }
        connected()
    }
    fun detach(host: IHukoriPanelHost) {
        val old = synchronized(lock) { peer?.takeIf { it.host.asBinder() == host.asBinder() }?.also { peer = null } }
        old?.let { it.host.asBinder().unlinkToDeath(it.death, 0) }
    }
    private fun current() = peer?.takeIf { !closed && it.host.asBinder().isBinderAlive }
        ?: throw CapabilityUnavailable("SystemUI 面板通道尚未就绪")
    private fun checkCurrent(selected: Peer) {
        check(selected === peer && !closed && selected.host.asBinder().isBinderAlive) { "SystemUI 通道代次已变化，结果未知" }
    }
    private inline fun <T> call(block: (Peer) -> T): T {
        val selected = current(); val value = block(selected)
        checkCurrent(selected); return value
    }
    private fun validate(value: String) { require(value.length <= 8192); DictionaryValues.checkJsonDepth(value, 8) }
    fun read(user: Int): NotificationPanelState = call { selected ->
        val raw = selected.host.read(user); validate(raw)
        Wire.json.decodeFromString<NotificationPanelState>(raw).also { require(it.user == user && it.session > 0 && it.sequence >= 0) }
    }
    fun execute(user: Int, plan: SystemControlPlan, token: RunToken): Any {
        token.check()
        return call { selected ->
            val host = selected.host
            val raw = host.read(user); validate(raw)
            val before = Wire.json.decodeFromString<NotificationPanelState>(raw)
            require(before.user == user && before.session > 0 && before.sequence >= 0); token.check()
            checkCurrent(selected)
            val answer = host.control(user, plan.provider, before.session); validate(answer)
            val reply = Wire.json.decodeFromString<NotificationPanelReply>(answer)
            check(reply.state.user == user && reply.state.session == before.session && reply.state.sequence >= before.sequence)
            check(reply.status in setOf("CONFIRMED", "SUBMITTED"))
            linkedMapOf<String, Any?>("status" to reply.status, "notificationOpen" to reply.state.notificationOpen,
                "quickSettingsOpen" to reply.state.quickSettingsOpen)
        }
    }
    fun readTile(user: Int, spec: String): Int = call { it.host.readTile(user, spec) }.also {
        if (it !in 0..2) throw CapabilityUnavailable("磁贴状态未知")
    }
    fun clickTile(user: Int, spec: String, token: RunToken): Any = call {
        token.check(); it.host.clickTile(user, spec)
        mapOf("status" to "SUBMITTED", "tileSpec" to spec)
    }
    fun prepareReplay(user: Int, key: String, time: Long, token: String) = call { it.host.prepareReplay(user, key, time, token) }
    fun cancelReplay(token: String) = call { it.host.cancelReplay(token) }
    override fun close() {
        val old = synchronized(lock) { closed = true; peer.also { peer = null } }
        old?.let { it.host.asBinder().unlinkToDeath(it.death, 0) }
    }
}
