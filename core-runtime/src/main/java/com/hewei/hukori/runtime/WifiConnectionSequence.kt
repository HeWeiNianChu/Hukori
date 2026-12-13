package com.hewei.hukori.runtime

/** Driven exclusively by initial read, WiFi events and the one connect callback. */
class WifiConnectionSequence(private val port: Port, private val check: () -> Unit, private val complete: () -> Unit) {
    enum class State { ENABLED, DISABLED, ENABLING, DISABLING, UNKNOWN }
    interface Port {
        fun connected(): Boolean
        fun state(): State
        fun stillSaved(): Boolean
        fun enable(): Boolean
        fun connect()
    }
    private var enableSubmitted = false
    private var connectSubmitted = false
    private var done = false
    fun changed() {
        if(done) return
        check()
        if(port.connected()) { done = true; complete(); return }
        when(port.state()) {
            State.ENABLED -> if(!connectSubmitted) {
                if(!port.stillSaved()) throw CapabilityUnavailable("待连接的已保存网络身份已变化")
                check(); connectSubmitted = true; port.connect()
            }
            State.DISABLED -> {
                if(connectSubmitted) throw CapabilityUnavailable("等待连接期间 WiFi 已关闭")
                // A queued initial/sticky callback can still observe DISABLED after enable was accepted.
                if(!enableSubmitted) { check(); enableSubmitted = true; if(!port.enable()) throw CapabilityUnavailable("系统拒绝开启 WiFi") }
            }
            State.ENABLING, State.DISABLING -> Unit
            State.UNKNOWN -> throw CapabilityUnavailable("WiFi 开关状态不可确认")
        }
    }
}
