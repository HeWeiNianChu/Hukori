package com.hewei.hukori.runtime

/** MotionEvent buttonState is authoritative. DOWN/BUTTON_PRESS duplicate notifications collapse. */
class KeyMouseButtons(private val slop: Float) {
    data class Transition(val button: Int, val down: Boolean, val stroke: Long)
    data class Change(val transitions: List<Transition>, val held: Set<Long>, val dragged: Set<Long>)
    private data class State(var buttons: Int = 0, var x: Float = 0f, var y: Float = 0f,
        var dragging: Boolean = false, val strokes: MutableMap<Int,Long> = LinkedHashMap())
    private val states = HashMap<Long,State>()
    private var cachedDevice=Int.MIN_VALUE
    private var cachedDisplay=Int.MIN_VALUE
    private var cached:State?=null
    private fun key(device:Int,display:Int)=(device.toLong() shl 32) xor (display.toLong() and 0xffffffffL)
    private fun state(device:Int,display:Int):State?{
        if(cachedDevice==device && cachedDisplay==display)return cached
        cachedDevice=device;cachedDisplay=display;cached=states[key(device,display)];return cached
    }
    fun update(device: Int, display: Int, reportedButtons: Int, x: Float, y: Float,
        actionButton:Int=0, buttonDown:Boolean?=null, nextStroke: () -> Long): Change {
        val old=state(device,display)
        // CursorInputMapper emits a full-state DOWN/MOVE, then incremental BUTTON_PRESS
        // snapshots. Reading those partial snapshots as a new full state invents releases.
        val buttons=if(actionButton!=0 && buttonDown!=null) {
            val previous=old?.buttons ?: 0
            if(buttonDown)previous or actionButton else previous and actionButton.inv()
        } else reportedButtons
        if(old==null && buttons==0)return EMPTY
        if(old==null && states.size>=32)return EMPTY
        val s=old ?: State(x=x,y=y).also {states[key(device,display)]=it;cached=it}
        if(s.buttons==0 && buttons!=0) {s.x=x;s.y=y;s.dragging=false}
        val changed=s.buttons xor buttons
        val dx=x-s.x;val dy=y-s.y
        if(changed==0 && (s.dragging || dx*dx+dy*dy<=slop*slop))return EMPTY
        val transitions=ArrayList<Transition>(Integer.bitCount(changed))
        var mask=changed
        while(mask!=0) {
            val button=Integer.lowestOneBit(mask);mask=mask xor button
            if(buttons and button !=0) {val stroke=nextStroke();s.strokes[button]=stroke;transitions.add(Transition(button,true,stroke))}
            else s.strokes[button]?.let {transitions.add(Transition(button,false,it))}
        }
        val held=s.strokes.values.toSet()
        val drag=if(!s.dragging && s.buttons!=0 && dx*dx+dy*dy>slop*slop) {s.dragging=true;held} else emptySet()
        transitions.filter { !it.down }.forEach {s.strokes.remove(it.button)}
        s.buttons=buttons
        if(buttons==0){states.remove(key(device,display));cached=null}
        return Change(transitions,held,drag)
    }
    fun hasButtons(device: Int, display: Int) = state(device,display)?.buttons?.let{it!=0}==true
    fun buttons(device: Int, display: Int) = state(device,display)?.buttons ?: 0
    fun active(device: Int, display: Int) = state(device,display)?.strokes?.values?.toSet().orEmpty()
    fun remove(device: Int) {states.keys.removeAll { (it shr 32).toInt()==device };if(cachedDevice==device)cached=null}
    fun clear() {states.clear();cached=null}
    companion object {private val EMPTY=Change(emptyList(),emptySet(),emptySet())}
}
