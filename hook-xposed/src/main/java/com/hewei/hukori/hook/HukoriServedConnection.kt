package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.HukoriMethodContracts
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method

/** Reads only the live connection/view pair. It never creates, deactivates or closes a connection. */
internal class HukoriServedConnection(private val manager:Any,private val viewType:Class<*>,private val connectionType:Class<*>) {
    private val type=manager.javaClass
    private val wrapperField=listOf("mServedInputConnection","mServedInputConnectionWrapper").mapNotNull {field(type,it)}.singleOrNull()
        ?: throw CapabilityUnavailable("实际输入连接字段缺失或不唯一")
    private val lock=field(type,"mH")?.get(manager) ?: throw CapabilityUnavailable("输入连接同步对象缺失")
    private var cached:Pair<Class<*>,Layout>?=null // Accessed on this application's UI thread.
    private data class Layout(val connection:Method,val view:Method?,val viewField:Field?,val parent:Field?)

    private fun layout(wrapper:Any):Layout {
        cached?.takeIf {it.first===wrapper.javaClass}?.let {return it.second}
        val connection=HukoriMethodContracts.inherited(wrapper.javaClass,"getInputConnection",connectionType)
            ?: throw CapabilityUnavailable("包装器没有真实输入连接读取接口")
        val view=HukoriMethodContracts.inherited(wrapper.javaClass,"getServedView",viewType)
        val parent=if(view==null)field(wrapper.javaClass,"mParentInputMethodManager")?.also {
            if(!it.type.isInstance(manager))throw CapabilityUnavailable("输入连接所属管理器类型不符")
        } else null
        val viewField=if(view!=null)null else field(wrapper.javaClass,"mServedView")?.also {
            if(it.type!=WeakReference::class.java)throw CapabilityUnavailable("包装器视图字段不是已核对的弱引用")
        } ?: if(view==null)field(type,"mServedView")?.also {if(it.type!=viewType)throw CapabilityUnavailable("管理器视图字段类型不符")} else null
        if(view==null && (viewField==null || parent==null))throw CapabilityUnavailable("缺少已核对的输入连接/视图配对布局")
        return Layout(connection,view,viewField,parent).also {cached=wrapper.javaClass to it}
    }

    private fun view(wrapper:Any,access:Layout):Any? {
        if(wrapperField.get(manager)!==wrapper)return null
        access.parent?.let {if(it.get(wrapper)!==manager)return null}
        return when {
            access.view!=null -> HukoriMethodContracts.invoke(access.view,wrapper)
            access.viewField!!.declaringClass.isInstance(wrapper) -> (access.viewField.get(wrapper) as? WeakReference<*>)?.get()
            else -> access.viewField.get(manager)
        }
    }
    class Binding(val view: Any, val connection: Any, private val validate: () -> Boolean) {
        fun isCurrent(): Boolean = validate()
    }
    fun current():Pair<Any,Any>? = capture()?.let { it.view to it.connection }
    fun capture(): Binding? {
        val wrapper=synchronized(lock) {wrapperField.get(manager)} ?: return null
        val access=layout(wrapper)
        val view=synchronized(lock) {view(wrapper,access)} ?: return null
        if(!viewType.isInstance(view))throw CapabilityUnavailable("实际输入视图类型不符")
        val connection=HukoriMethodContracts.invoke(access.connection,wrapper) ?: return null
        // Never hold the IMM monitor while acquiring the wrapper's connection lock or editing.
        if(synchronized(lock) {view(wrapper,access)!==view})return null
        return Binding(view, connection) {
            if (synchronized(lock) { view(wrapper,access) !== view }) false
            else HukoriMethodContracts.invoke(access.connection,wrapper) === connection &&
                synchronized(lock) { view(wrapper,access) === view }
        }
    }
    fun clear() {cached=null}
    companion object {
        private fun field(owner:Class<*>,name:String):Field? {
            var current:Class<*>?=owner
            while(current!=null) {
                try {return current.getDeclaredField(name).apply {isAccessible=true}}
                catch(_:NoSuchFieldException) {current=current.superclass}
            }
            return null
        }
    }
}
