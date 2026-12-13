package com.hewei.hukori.model

object ControlCycles {
    fun ringer(current:Int,vibration:Boolean):Int=when(current) {
        2->if(vibration)1 else 0
        1->0
        0->2
        else->error("铃声模式未知")
    }
}
