package com.hewei.hukori.hook

import android.content.Context
import android.os.IBinder
import android.os.SystemClock
import android.view.*
import com.hewei.hukori.runtime.InputMotion
import com.hewei.hukori.runtime.HukoriMethodContracts
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.model.InputMethod

/** Exact sampled input-service contract, bound once. No shell process and no injection probing. */
internal class SystemInputEvents(private val context:Context,private val loader:ClassLoader) {
    private data class Service(val binder:IBinder,val target:HukoriCallTarget?)
    private var service:Service?=null
    @Volatile private var closed=false
    private val serviceLock=Any()
    private val routes=LinkedHashMap<Pair<Int,Int>,Route>(8,.75f,true)
    private val actionButton by lazy {HukoriMethodContracts.inherited(MotionEvent::class.java,"setActionButton",Void.TYPE,Integer.TYPE)}
    private val keyMap by lazy {KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)}
    class Route internal constructor(private val call:HukoriInputCalls,private val alive:()->Boolean) {
        internal fun send(event:InputEvent):Boolean {
            check(alive()) {"输入服务已变化，停止原输入操作"}
            return call.send(event)
        }
    }
    fun prepare(method:InputMethod,displayId:Int,mode:Int=2):Route? {
        check(!closed) {"输入端口已关闭"}
        if(method==InputMethod.MOUSE && actionButton==null)return null
        if(method==InputMethod.KEYBOARD)keyMap
        val previous=synchronized(serviceLock) {service?.takeIf {it.binder.isBinderAlive}}
        val bound=previous ?: run {
            val binder=Class.forName("android.os.ServiceManager",false,loader).getMethod("getService",String::class.java).invoke(null,"input") as? IBinder
                ?: throw CapabilityUnavailable("输入服务尚未就绪")
            val target=try {
                val iface=Class.forName("android.hardware.input.IInputManager",false,loader)
                val stub=Class.forName("android.hardware.input.IInputManager\$Stub",false,loader)
                val api=stub.getMethod("asInterface",IBinder::class.java).invoke(null,binder) ?: throw CapabilityUnavailable("输入接口不可用")
                HukoriCallTarget(api,iface)
            } catch(_:ClassNotFoundException) {null} catch(_:NoSuchMethodException) {null}
            val fresh=Service(binder,target)
            synchronized(serviceLock) {
                check(!closed) {"输入端口已关闭"}
                service?.takeIf {it.binder.isBinderAlive} ?: fresh.also {service=it;routes.clear()}
            }
        }
        synchronized(serviceLock) {routes[displayId to mode]?.let {return it}}
        val call=HukoriInputContracts.prepare(bound.target,InputEvent::class.java,displayId,{
            try {
                val type=Class.forName("android.hardware.input.InputManagerInternal",false,loader)
                Class.forName("com.android.server.LocalServices",false,loader).getMethod("getService",Class::class.java).invoke(null,type)?.let {HukoriCallTarget(it,type)}
            } catch(_:ClassNotFoundException) {null} catch(_:NoSuchMethodException) {null}
        },{
            context.getSystemService(android.hardware.input.InputManager::class.java)?.let {HukoriCallTarget(it,android.hardware.input.InputManager::class.java)}
        },mode) ?: return null
        val route=Route(call) {bound.binder.isBinderAlive}
        synchronized(serviceLock) {
            check(!closed) {"输入端口已关闭"}
            if(service===bound) {routes[displayId to mode]=route;while(routes.size>32)routes.remove(routes.keys.first())}
        }
        return route
    }
    fun canType(text:String)=keyMap.getEvents(text.toCharArray())!=null
    fun keys(text:String,route:Route,check:()->Unit):Boolean {
        val events=keyMap.getEvents(text.toCharArray()) ?: error("键盘无法表示这些字符")
        val pressed=LinkedHashMap<Int,KeyEvent>()
        try {
            for(event in events){check();if(event.action==KeyEvent.ACTION_DOWN)pressed[event.keyCode]=event
                if(!route.send(event))return false
                if(event.action==KeyEvent.ACTION_UP)pressed.remove(event.keyCode)}
            return true
        } finally {
            var failure:Throwable?=null
            pressed.values.forEach{down->runCatching{check(route.send(KeyEvent.changeAction(down,KeyEvent.ACTION_UP))){"按键释放被拒绝"}}
                .onFailure{if(failure==null)failure=it else failure!!.addSuppressed(it)}}
            failure?.let{throw it}
        }
    }
    fun enter(route:Route,check:()->Unit):Boolean {check();val now=SystemClock.uptimeMillis();val down=KeyEvent(now,now,KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_ENTER,0)
        var accepted=false
        try{accepted=route.send(down)}finally{check(route.send(KeyEvent.changeAction(down,KeyEvent.ACTION_UP))){"回车键释放被拒绝"}}
        return accepted
    }
    private val buffers=java.util.ArrayDeque<MotionScratch>()
    fun borrow():MotionScratch=synchronized(buffers) { check(!closed) {"输入端口已关闭"};if(buffers.isEmpty())MotionScratch() else buffers.removeFirst() }
    fun release(scratch:MotionScratch) { scratch.clear();synchronized(buffers) { if(!closed && buffers.size<32)buffers.addLast(scratch) } }
    fun motion(value:InputMotion,route:Route,downTime:Long,scratch:MotionScratch):Boolean {
        val action=when(value.phase){"DOWN"->MotionEvent.ACTION_DOWN;"UP"->MotionEvent.ACTION_UP;"MOVE"->MotionEvent.ACTION_MOVE;"CANCEL"->MotionEvent.ACTION_CANCEL;"HOVER_ENTER"->MotionEvent.ACTION_HOVER_ENTER;"HOVER_EXIT"->MotionEvent.ACTION_HOVER_EXIT;"SCROLL"->MotionEvent.ACTION_SCROLL;else->error("未知输入事件")}
        val button=when(value.button){"SECONDARY"->MotionEvent.BUTTON_SECONDARY;"TERTIARY"->MotionEvent.BUTTON_TERTIARY;else->MotionEvent.BUTTON_PRIMARY}
        val pressed=value.phase=="DOWN" || value.phase=="MOVE"
        scratch.set(value,pressed)
        val event=MotionEvent.obtain(downTime,SystemClock.uptimeMillis(),action,1,scratch.properties,scratch.coordinates,0,
            if(value.mouse&&pressed)button else 0,1f,1f,0,0,if(value.mouse)InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN,0)
        fun buttonEvent(phase:Int):Boolean {
            val changed=MotionEvent.obtain(event)
            return try {changed.action=phase;HukoriMethodContracts.invoke(requireNotNull(actionButton),changed,button);route.send(changed)}finally{changed.recycle()}
        }
        return try {
            when {
                value.mouse && value.phase=="DOWN" -> if(route.send(event))buttonEvent(MotionEvent.ACTION_BUTTON_PRESS) else false
                value.mouse && (value.phase=="UP" || value.phase=="CANCEL") -> {
                    val released=runCatching{buttonEvent(MotionEvent.ACTION_BUTTON_RELEASE)}
                    val ended=runCatching{route.send(event)}
                    released.exceptionOrNull()?.let{error->ended.exceptionOrNull()?.let(error::addSuppressed);throw error}
                    released.getOrThrow() && ended.getOrThrow()
                }
                else -> route.send(event)
            }
        }finally{event.recycle()}
    }
    // An in-flight Route owns its binding until final UP/CANCEL. Only preparation ownership ends.
    fun close() {synchronized(serviceLock) {closed=true;routes.clear();service=null};synchronized(buffers) {buffers.clear()}}
}

/** Owned by one session, including its final CANCEL/HOVER_EXIT. Never shared concurrently. */
internal class MotionScratch {
    val properties=arrayOf(MotionEvent.PointerProperties())
    val coordinates=arrayOf(MotionEvent.PointerCoords())
    fun clear() { properties[0].clear();coordinates[0].clear() }
    fun set(value:InputMotion,pressed:Boolean) {
        clear()
        properties[0].id=0
        properties[0].toolType=if(value.mouse)MotionEvent.TOOL_TYPE_MOUSE else MotionEvent.TOOL_TYPE_FINGER
        coordinates[0].apply {
            x=value.point.x.toFloat();y=value.point.y.toFloat();pressure=if(pressed)1f else 0f;size=1f
            setAxisValue(MotionEvent.AXIS_HSCROLL,value.horizontal.toFloat())
            setAxisValue(MotionEvent.AXIS_VSCROLL,value.vertical.toFloat())
        }
    }
}
