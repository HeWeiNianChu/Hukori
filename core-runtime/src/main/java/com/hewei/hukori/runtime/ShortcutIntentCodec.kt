package com.hewei.hukori.runtime

import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.PersistableBundle
import com.hewei.hukori.model.*
import java.lang.reflect.Method

/** Only data-backed shortcut intents are portable. Unsupported data fails instead of being lost. */
object ShortcutIntentCodec {
    private fun optional(name:String,vararg parameters:Class<*>):Method? = try {
        Intent::class.java.getDeclaredMethod(name,*parameters).apply{isAccessible=true}
    } catch(_:NoSuchMethodException){null}
    private val identifier=optional("getIdentifier")
    private val setIdentifier=optional("setIdentifier",String::class.java)
    private val userHint=optional("getContentUserHint")
    private val setUserHint=optional("setContentUserHint",Int::class.javaPrimitiveType!!)
    private val launchToken=optional("getLaunchToken")
    private val extendedFlags=optional("getExtendedFlags")
    private class Budget {var bytes=0L;var nodes=0
        fun add(n:Long){bytes+=n;require(bytes<=ShortcutCapabilities.MAX_BYTES && ++nodes<=2048){"快捷方式快照超过预算"}}
        fun text(s:String?):String? {add(16L+(s?.length ?: 0)*3L);return s}
    }
    fun snapshot(intents:Array<Intent>):List<ShortcutIntent> {
        require(intents.isNotEmpty() && intents.size<=16){"快捷方式启动栈无效"}
        val budget=Budget();return intents.map{snapshot(it,budget,0)}
    }
    private fun snapshot(intent:Intent,budget:Budget,depth:Int):ShortcutIntent {
        require(depth<=4){"Intent selector 嵌套过深"};budget.add(128)
        require(intent.clipData==null && !intent.hasFileDescriptors()) {"快捷方式含不可持久化的 ClipData 或文件描述符"}
        require(launchToken?.invoke(intent)==null){"快捷方式含临时启动令牌，不能保存为固定项"}
        require((extendedFlags?.invoke(intent) as? Int ?: 0)==0){"快捷方式含尚未适配的扩展 Intent 标志"}
        val categories=intent.categories.orEmpty();require(categories.size<=64)
        return ShortcutIntent(budget.text(intent.action),budget.text(intent.dataString),budget.text(intent.type),
            budget.text(intent.`package`),budget.text(intent.component?.packageName),budget.text(intent.component?.className),
            intent.flags,categories.map{requireNotNull(budget.text(it))},budget.text(identifier?.invoke(intent) as? String),
            intent.sourceBounds?.let{listOf(it.left,it.top,it.right,it.bottom)},
            intent.extras?.let{entries(it,budget,0)},intent.selector?.let{snapshot(it,budget,depth+1)},userHint?.invoke(intent) as? Int)
    }
    @Suppress("DEPRECATION")
    private fun entries(bundle:android.os.BaseBundle,budget:Budget,depth:Int):Map<String,ShortcutExtra> {
        require(depth<=8 && bundle.size()<=256){"快捷方式附加数据嵌套或数量超过预算"}
        return bundle.keySet().associateWith { key ->budget.text(key);extra(bundle.get(key),budget,depth) }
    }
    private fun extra(value:Any?,budget:Budget,depth:Int):ShortcutExtra {
        budget.add(32)
        fun scalar(type:String,v:String?)=ShortcutExtra(type,budget.text(v))
        fun array(type:String,size:Int,items:()->List<String?>):ShortcutExtra {
            require(size<=4096){"快捷方式数组超过预算"};budget.add(size*8L)
            return ShortcutExtra(type,items=items().map{budget.text(it)})
        }
        return when(value) {
            null->ShortcutExtra("NULL")
            is String->scalar("STRING",value)
            is Boolean->scalar("BOOLEAN",value.toString())
            is Int->scalar("INT",value.toString());is Long->scalar("LONG",value.toString())
            is Double->scalar("DOUBLE",value.toString());is Float->scalar("FLOAT",value.toString())
            is Byte->scalar("BYTE",value.toString());is Short->scalar("SHORT",value.toString());is Char->scalar("CHAR",value.toString())
            is BooleanArray->array("BOOLEAN_ARRAY",value.size){value.map{it.toString()}}
            is IntArray->array("INT_ARRAY",value.size){value.map{it.toString()}}
            is LongArray->array("LONG_ARRAY",value.size){value.map{it.toString()}}
            is DoubleArray->array("DOUBLE_ARRAY",value.size){value.map{it.toString()}}
            is FloatArray->array("FLOAT_ARRAY",value.size){value.map{it.toString()}}
            is ByteArray->array("BYTE_ARRAY",value.size){value.map{it.toString()}}
            is ShortArray->array("SHORT_ARRAY",value.size){value.map{it.toString()}}
            is CharArray->array("CHAR_ARRAY",value.size){value.map{it.toString()}}
            is Array<*>->{require(value.javaClass.componentType==String::class.java){"不支持此快捷方式数组类型"};array("STRING_ARRAY",value.size){value.map{it as String?}}}
            is PersistableBundle->ShortcutExtra("PERSISTABLE_BUNDLE",entries=entries(value,budget,depth+1))
            is Bundle->ShortcutExtra("BUNDLE",entries=entries(value,budget,depth+1))
            else->error("快捷方式包含不可持久化的附加类型：${value.javaClass.name}")
        }
    }
    fun restore(target:ShortcutTarget):Array<Intent> {ShortcutCapabilities.validate(target);return target.intents.map(::restore).toTypedArray()}
    private fun restore(value:ShortcutIntent):Intent=Intent().apply {
        action=value.action;setDataAndType(value.data?.let(Uri::parse),value.mimeType);`package`=value.packageName
        value.componentPackage?.let { component=ComponentName(it,requireNotNull(value.componentClass)) }
        flags=value.flags;value.categories.forEach(::addCategory)
        if(value.identifier!=null)requireNotNull(setIdentifier){"系统不支持快捷方式 identifier"}.invoke(this,value.identifier)
        if(value.contentUserHint!=null)requireNotNull(setUserHint){"系统不支持快捷方式内容用户信息"}.invoke(this,value.contentUserHint)
        sourceBounds=value.sourceBounds?.let{Rect(it[0],it[1],it[2],it[3])}
        value.extras?.let{replaceExtras(bundle(it))};selector=value.selector?.let(::restore)
    }
    private fun bundle(values:Map<String,ShortcutExtra>)=Bundle().apply{values.forEach{(key,v)->put(this,key,v)}}
    private fun persistable(values:Map<String,ShortcutExtra>):PersistableBundle=PersistableBundle().apply {
        values.forEach{(k,v)->when(v.type){
            "NULL","STRING"->putString(k,v.value);"BOOLEAN"->putBoolean(k,v.value!!.toBooleanStrict())
            "INT"->putInt(k,v.value!!.toInt());"LONG"->putLong(k,v.value!!.toLong());"DOUBLE"->putDouble(k,v.value!!.toDouble())
            "STRING_ARRAY"->putStringArray(k,v.items.toTypedArray());"BOOLEAN_ARRAY"->putBooleanArray(k,v.items.map{it!!.toBooleanStrict()}.toBooleanArray())
            "INT_ARRAY"->putIntArray(k,v.items.map{it!!.toInt()}.toIntArray());"LONG_ARRAY"->putLongArray(k,v.items.map{it!!.toLong()}.toLongArray())
            "DOUBLE_ARRAY"->putDoubleArray(k,v.items.map{it!!.toDouble()}.toDoubleArray());"PERSISTABLE_BUNDLE"->putPersistableBundle(k,persistable(v.entries))
            else->error("PersistableBundle 不能保存 ${v.type}")
        }}
    }
    private fun put(b:Bundle,k:String,v:ShortcutExtra) {when(v.type){
        "NULL","STRING"->b.putString(k,v.value);"BOOLEAN"->b.putBoolean(k,v.value!!.toBooleanStrict())
        "INT"->b.putInt(k,v.value!!.toInt());"LONG"->b.putLong(k,v.value!!.toLong());"DOUBLE"->b.putDouble(k,v.value!!.toDouble())
        "FLOAT"->b.putFloat(k,v.value!!.toFloat());"BYTE"->b.putByte(k,v.value!!.toByte());"SHORT"->b.putShort(k,v.value!!.toShort());"CHAR"->b.putChar(k,v.value!!.single())
        "STRING_ARRAY"->b.putStringArray(k,v.items.toTypedArray());"BOOLEAN_ARRAY"->b.putBooleanArray(k,v.items.map{it!!.toBooleanStrict()}.toBooleanArray())
        "INT_ARRAY"->b.putIntArray(k,v.items.map{it!!.toInt()}.toIntArray());"LONG_ARRAY"->b.putLongArray(k,v.items.map{it!!.toLong()}.toLongArray())
        "DOUBLE_ARRAY"->b.putDoubleArray(k,v.items.map{it!!.toDouble()}.toDoubleArray());"FLOAT_ARRAY"->b.putFloatArray(k,v.items.map{it!!.toFloat()}.toFloatArray())
        "BYTE_ARRAY"->b.putByteArray(k,v.items.map{it!!.toByte()}.toByteArray());"SHORT_ARRAY"->b.putShortArray(k,v.items.map{it!!.toShort()}.toShortArray());"CHAR_ARRAY"->b.putCharArray(k,v.items.map{it!!.single()}.toCharArray())
        "BUNDLE"->b.putBundle(k,bundle(v.entries));"PERSISTABLE_BUNDLE"->b.putParcelable(k,persistable(v.entries))
        else->error("不支持的快捷方式附加类型")
    }}
}
