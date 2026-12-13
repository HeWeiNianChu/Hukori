package com.hewei.hukori.hook

import android.os.IBinder
import android.os.SystemClock
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.discovery.SystemMethodQuery
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/** Source-backed complete signatures. No Android/ROM version whitelist. */
internal object KeyInputContracts {
    const val HOOK_PRIORITY = XposedInterface.PRIORITY_HIGHEST
    const val IMS = "com.android.server.input.InputManagerService"
    const val NATIVE = "com.android.server.input.NativeInputManagerService\$NativeImpl"
    val queue = SystemMethodQuery("keys.prequeue/1",IMS,"interceptKeyBeforeQueueing","int",listOf(listOf("android.view.KeyEvent","int")))
    val filter = SystemMethodQuery("keys.filter/1",IMS,"filterInputEvent","boolean",listOf(listOf("android.view.InputEvent","int")))
    val focus = SystemMethodQuery("keys.focus/1",IMS,"notifyFocusChanged","void",listOf(listOf("android.os.IBinder","android.os.IBinder")))
    val focusVariants = listOf(
        SystemMethodDescriptor(IMS,"notifyFocusChanged",listOf("android.os.IBinder","android.os.IBinder"),"void"),
        SystemMethodDescriptor("com.android.server.wm.WindowManagerService","updateFocusedWindowLocked",listOf("int","boolean"),"boolean"),
    )
    val keyguard = listOf(
        SystemMethodDescriptor("com.android.server.policy.keyguard.KeyguardStateMonitor","onShowingStateChanged",listOf("boolean","int"),"void"),
        SystemMethodDescriptor("com.android.server.policy.keyguard.KeyguardStateMonitor","onShowingStateChanged",listOf("boolean"),"void"),
        SystemMethodDescriptor("com.android.server.policy.keyguard.KeyguardServiceDelegate","onShowingStateChanged",listOf("boolean"),"void"),
    )
    val setFilter = SystemMethodQuery("keys.filterOwner/1",IMS,"setInputFilter","void",listOf(listOf("android.view.IInputFilter")))
    val nativeInject = listOf(
        SystemMethodDescriptor(NATIVE,"injectInputEvent",listOf("android.view.InputEvent","boolean","int","int","int","int"),"int"),
        SystemMethodDescriptor(IMS,"nativeInjectInputEvent",listOf("long","android.view.InputEvent","int","int","int","int","int"),"int"),
        SystemMethodDescriptor(IMS,"nativeInjectInputEvent",listOf("long","android.view.InputEvent","int","int","int","int","int","int"),"int"),
    )
    val nativeEnable = listOf(
        SystemMethodDescriptor(NATIVE,"setInputFilterEnabled",listOf("boolean"),"void"),
        SystemMethodDescriptor(IMS,"nativeSetInputFilterEnabled",listOf("long","boolean"),"void"),
    )
    const val POLICY_FILTERED = 0x04000000
    const val POLICY_PASS_TO_USER = 0x40000000
    const val POLICY_INTERACTIVE = 0x20000000
    const val POLICY_INJECTED = 0x01000000
    const val ACTION_PASS_TO_USER = 1
}

/** Contract calls are prepared once; injected test ports have no system endpoints. */
internal interface KeyInputPort {
    val service: Any
    val queueMethod: Method
    val filterMethod: Method?
    val setFilterMethod: Method?
    val focusMethod: Method
    val enableMethod: Method?
    fun isNativeReceiver(receiver: Any?, args: List<Any?>): Boolean
    fun enabledArg(): Int
    fun enable(value: Boolean)
    fun <T> withFilterLock(block: () -> T): T
    fun externalFilterEnabled(): Boolean
    fun originalPolicy(event: KeyEvent, flags: Int): Int
    fun display(event: InputEvent): Int
    fun retime(event: KeyEvent, offset: Long): KeyEvent
    fun retime(event: MotionEvent, offset: Long): MotionEvent
    fun cancelled(event: KeyEvent): KeyEvent
    fun originalFilter(event: InputEvent, flags: Int): Boolean
    fun injectFiltered(event: InputEvent, flags: Int): Boolean
}

/** Holds the loaded receiver and immutable API102 invokers, never a callback Chain. */
internal class KeyInputPlatform(private val api: XposedInterface, private val loader: ClassLoader, needsFilter: Boolean) : KeyInputPort {
    private val methods=SystemSourceMethods(loader)
    private val type=Class.forName(KeyInputContracts.IMS,false,loader)
    override val service: Any = run {
        val binder=Class.forName("android.os.ServiceManager",false,loader).getMethod("getService",String::class.java).invoke(null,"input") as? IBinder
            ?: error("input_service_unavailable")
        val stub=Class.forName("android.hardware.input.IInputManager\$Stub",false,loader)
        requireNotNull(stub.getMethod("asInterface",IBinder::class.java).invoke(null,binder)).also {
            check(type.isInstance(it) && it.javaClass.classLoader === type.classLoader) { "input_service_receiver_mismatch" }
        }
    }
    private fun select(id:String,variants:List<SystemMethodDescriptor>,ordered:Boolean=false):SystemMethodQuery {
        val candidates=variants.filter { spec ->
            try {spec.resolve(loader,Class.forName(spec.owner,false,loader).classLoader);true}
            catch(_:ClassNotFoundException){false}
            catch(_:NoSuchMethodException){false}
        }
        check(candidates.isNotEmpty() && (ordered || candidates.size==1)) {"key_contract_unavailable:$id"}
        val selected=if(ordered)candidates.first()else candidates.single()
        return SystemMethodQuery(id,selected.owner,selected.name,selected.result,listOf(selected.parameters))
    }
    private val focusQuery=select("keys.focusCommit/2",KeyInputContracts.focusVariants,ordered=true)
    private val enableQuery=if(needsFilter)select("keys.nativeFilter/1",KeyInputContracts.nativeEnable)else null
    private val injectQuery=if(needsFilter)select("keys.nativeReplay/1",KeyInputContracts.nativeInject)else null
    private val queries=methods.services(listOf(KeyInputContracts.queue,focusQuery) + if(needsFilter)
        listOf(KeyInputContracts.filter,KeyInputContracts.setFilter,requireNotNull(enableQuery),requireNotNull(injectQuery))else emptyList())
    override val queueMethod=queries.getValue(KeyInputContracts.queue)
    override val filterMethod=queries[KeyInputContracts.filter]
    override val setFilterMethod=queries[KeyInputContracts.setFilter]
    override val focusMethod=queries.getValue(focusQuery)
    private val policy=api.getInvoker(queueMethod).setType(XposedInterface.Invoker.Type.Chain.FULL)
    private val filtering=filterMethod?.let {api.getInvoker(it).setType(XposedInterface.Invoker.Type.Chain.FULL)}
    private val copies=KeyInputEventCopies()
    private val filterLock=if(needsFilter)SystemSourceMethods.field(type,"mInputFilterLock","java.lang.Object").get(service)!! else Any()
    private val externalFilter=if(needsFilter)SystemSourceMethods.field(type,"mInputFilter","android.view.IInputFilter") else null
    private val nativeTarget: Any?
    override val enableMethod: Method?
    private val inject: Method?
    private val pointer: Long?
    init {
        if(needsFilter) {
            enableMethod=queries.getValue(requireNotNull(enableQuery))
            inject=queries.getValue(requireNotNull(injectQuery))
            val modern=enableMethod.declaringClass.name==KeyInputContracts.NATIVE
            check(modern==(inject.declaringClass.name==KeyInputContracts.NATIVE)) { "input_native_layout_mismatch" }
            nativeTarget=if(modern)SystemSourceMethods.field(type,"mNative","com.android.server.input.NativeInputManagerService").get(service) else null
            pointer=if(modern)null else SystemSourceMethods.field(type,"mPtr","long").getLong(service)
            check(!modern || enableMethod.declaringClass.isInstance(nativeTarget)) { "input_native_receiver_mismatch" }
        } else { enableMethod=null;inject=null;nativeTarget=null;pointer=null }
    }
    override fun isNativeReceiver(receiver: Any?, args: List<Any?>) = if(nativeTarget!=null)receiver===nativeTarget else args.firstOrNull()==pointer
    override fun enabledArg()=if(nativeTarget!=null)0 else 1
    override fun enable(value: Boolean) { requireNotNull(enableMethod).invoke(nativeTarget,*if(nativeTarget!=null)arrayOf<Any?>(value) else arrayOf<Any?>(pointer,value)) }
    override fun <T> withFilterLock(block: () -> T): T = synchronized(filterLock,block)
    override fun externalFilterEnabled() = externalFilter?.get(service)!=null
    override fun originalPolicy(event: KeyEvent, flags: Int): Int = policy.invoke(service,event,flags) as Int
    override fun display(event:InputEvent)=copies.display(event)
    override fun retime(event:KeyEvent,offset:Long)=copies.retime(event,offset)
    override fun retime(event:MotionEvent,offset:Long)=copies.retime(event,offset)
    override fun cancelled(event:KeyEvent)=copies.cancelled(event)
    /** False transfers the copied event to the existing filter. True means IMS recycled it. */
    override fun originalFilter(event: InputEvent, flags: Int): Boolean = requireNotNull(filtering).invoke(service,event,flags) as Boolean
    override fun injectFiltered(event: InputEvent, flags: Int): Boolean {
        val method=requireNotNull(inject)
        val args=when(method.parameterTypes.size) {
            6 -> arrayOf(event,false,-1,0,0,flags or KeyInputContracts.POLICY_FILTERED)
            7 -> arrayOf(pointer,event,0,0,0,0,flags or KeyInputContracts.POLICY_FILTERED)
            8 -> arrayOf(pointer,event,0,0,0,0,0,flags or KeyInputContracts.POLICY_FILTERED)
            else -> error("input_native_layout_mismatch")
        }
        return method.invoke(nativeTarget,*args) == 0 // InputEventInjectionResult.SUCCEEDED
    }
}
