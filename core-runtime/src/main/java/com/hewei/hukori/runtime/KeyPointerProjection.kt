package com.hewei.hukori.runtime

/** Projects intercepted buttons out of a mouse stream without inventing DOWN/UP pairs. */
class KeyPointerProjection {
    data class Result(val action:Int,val buttons:Int,val actionButton:Int)
    private data class State(var buttons:Int,var touching:Boolean)
    private val states=HashMap<Long,State>()
    private fun key(device:Int,display:Int)=(device.toLong() shl 32) xor display.toLong().and(0xffffffffL)
    fun project(device:Int,display:Int,action:Int,buttons:Int,actionButton:Int,suppressed:Int,initialButtons:Int):Result? {
        val key=key(device,display)
        val state=states.getOrPut(key){State(initialButtons,initialButtons and TOUCH_BUTTONS!=0)}
        val visible=buttons and suppressed.inv()
        var resultAction=action
        if(action==BUTTON_PRESS || action==BUTTON_RELEASE) {
            if(actionButton and suppressed!=0)return null
            state.buttons=if(action==BUTTON_PRESS)state.buttons or actionButton else state.buttons and actionButton.inv()
            return Result(action,state.buttons,actionButton)
        }
        val touching=visible and TOUCH_BUTTONS!=0
        when(action) {
            DOWN,UP,MOVE,HOVER_MOVE -> resultAction=when {
                !state.touching && touching -> DOWN
                state.touching && !touching -> UP
                touching -> MOVE
                action==HOVER_MOVE -> HOVER_MOVE
                else -> {state.buttons=visible;if(buttons==0)states.remove(key);return null}
            }
            CANCEL -> {states.remove(key);return if(state.touching)Result(CANCEL,0,0) else null}
        }
        state.buttons=visible;state.touching=touching
        if(buttons==0 && !touching)states.remove(key)
        return Result(resultAction,visible,if(actionButton and suppressed!=0)0 else actionButton)
    }
    fun clear(){states.clear()}
    fun remove(device:Int){states.keys.removeAll{(it shr 32).toInt()==device}}
    companion object {
        const val DOWN=0;const val UP=1;const val MOVE=2;const val CANCEL=3;const val HOVER_MOVE=7
        const val BUTTON_PRESS=11;const val BUTTON_RELEASE=12
        // AOSP CursorInputMapper::isPointerDown: back/forward buttons are hover buttons.
        const val TOUCH_BUTTONS=1 or 2 or 4
    }
}
