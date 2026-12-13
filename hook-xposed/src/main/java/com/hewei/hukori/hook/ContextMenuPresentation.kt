package com.hewei.hukori.hook

import android.view.MenuItem
import com.hewei.hukori.model.ContextMenuSettings
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/** Presentation-only proxies: a remote toolbar resolves clicks by ID, not object identity. */
internal object ContextMenuPresentation {
    fun items(original: List<MenuItem>, order: List<String>, key: (MenuItem) -> String): List<MenuItem> {
        val sorted=ContextMenuSettings.sorted(original,order,key)
        val counts=original.groupingBy { it.itemId }.eachCount()
        val used=original.map { it.itemId }.toMutableSet()
        var synthetic=0x0e000000
        return sorted.mapIndexed { rank,item ->
            val id=if(counts[item.itemId]==1)item.itemId else {
                while(synthetic in used)synthetic++
                synthetic.also { used+=it;synthetic++ }
            }
            Proxy.newProxyInstance(MenuItem::class.java.classLoader,arrayOf(MenuItem::class.java),Presentation(item,rank,id)) as MenuItem
        }
    }
    fun unwrap(item: MenuItem): MenuItem = if(Proxy.isProxyClass(item.javaClass))
        (Proxy.getInvocationHandler(item) as? Presentation)?.original ?: item else item
    private class Presentation(val original:MenuItem,val rank:Int,val id:Int):InvocationHandler {
        override fun invoke(proxy:Any,method:Method,args:Array<out Any?>?):Any? = when(method.name) {
            "requiresOverflow","requiresActionButton" -> false
            "getOrder" -> rank
            "getItemId" -> id
            "equals" -> proxy===args?.getOrNull(0)
            "hashCode" -> System.identityHashCode(proxy)
            else -> try { method.invoke(original,*(args ?: emptyArray())) }
                catch(t:InvocationTargetException) { throw t.targetException }
        }
    }
}
