package com.hewei.hukori.hook

import android.content.Context
import android.view.ActionMode
import android.view.Menu
import android.widget.TextView
import com.hewei.hukori.discovery.SystemDexResolver
import com.hewei.hukori.discovery.SystemMethodDescriptor
import java.io.File
import java.lang.reflect.Method

/** Full signatures and real boot-loader ownership, verified before publishing any hooks. */
internal class ContextMenuBindings(context:Context,loader:ClassLoader) {
    private val callback=Class.forName("android.widget.Editor\$TextActionModeCallback",false,loader)
    private val editor=Class.forName("android.widget.Editor",false,loader)
    private val owner=SystemSourceMethods.field(callback,"this\$0",editor.name)
    private val text=SystemSourceMethods.field(editor,"mTextView",TextView::class.java.name)
    val methods:Map<String,Method>
    init {
        check(callback.classLoader===TextView::class.java.classLoader && editor.classLoader===TextView::class.java.classLoader)
        val candidates=linkedMapOf(
            "create" to callback.getDeclaredMethod("onCreateActionMode",ActionMode::class.java,Menu::class.java),
            "prepare" to callback.getDeclaredMethod("onPrepareActionMode",ActionMode::class.java,Menu::class.java),
            "destroy" to callback.getDeclaredMethod("onDestroyActionMode",ActionMode::class.java))
        // Both the old nested popup and the newer standalone popup accept MenuItem interfaces.
        val popups=listOf(
            "com.android.internal.widget.FloatingToolbar\$FloatingToolbarPopup" to "layoutMenuItems",
            "com.android.internal.widget.floatingtoolbar.LocalFloatingToolbarPopup" to "show",
            "com.android.internal.widget.floatingtoolbar.RemoteFloatingToolbarPopup" to "show")
        popups.forEach { (name,method) ->
            val type=try { Class.forName(name,false,loader) } catch(_:ClassNotFoundException) { null }
            if(type!=null) {
                check(type.classLoader===TextView::class.java.classLoader)
                val parameters=if(method=="show")arrayOf(List::class.java,android.view.MenuItem.OnMenuItemClickListener::class.java,android.graphics.Rect::class.java)
                    else arrayOf(List::class.java,android.view.MenuItem.OnMenuItemClickListener::class.java,Integer.TYPE)
                candidates["popup:$name"]=type.getDeclaredMethod(method,*parameters)
            }
        }
        check(candidates.keys.any { it.startsWith("popup:") }) { "context_menu_presentation_contract_missing" }
        candidates.forEach { (id,m) -> check(m.returnType==if(id in setOf("create","prepare"))java.lang.Boolean.TYPE else Void.TYPE) }
        val descriptors=candidates.mapValues { (_,m)->SystemMethodDescriptor(m.declaringClass.name,m.name,m.parameterTypes.map(SystemSourceMethods::typeName),SystemSourceMethods.typeName(m.returnType)) }
        val verified=SystemSourceMethods(loader,SystemDexResolver(File(context.codeCacheDir,"hukori-context-menu-dex"))).prepare(descriptors.values)
        methods=descriptors.mapValues { (_,d)->verified.getValue(d).getOrThrow() }
    }
    fun view(callback:Any):TextView=text.get(owner.get(callback)) as TextView
}
