package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.PersistableBundle
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.ShortcutIntentCodec

/** Pure data round trips in the owned test process; never launches an activity or calls a service. */
object ShortcutContractChecks {
    @JvmStatic fun run(runner:Instrumentation) {
        val results=Bundle()
        try {
            val extra=Bundle().apply {
                putString("nullable",null);putBoolean("boolean",true);putInt("int",Int.MIN_VALUE);putLong("long",Long.MAX_VALUE)
                putByte("byte",(-128).toByte());putShort("short",Short.MAX_VALUE);putChar("char",'弦')
                putFloat("float",Float.NaN);putDouble("double",Double.NEGATIVE_INFINITY)
                putBooleanArray("booleans",booleanArrayOf(true,false));putIntArray("ints",intArrayOf(Int.MIN_VALUE,Int.MAX_VALUE))
                putLongArray("longs",longArrayOf(Long.MIN_VALUE,Long.MAX_VALUE));putFloatArray("floats",floatArrayOf(-0.0f,Float.POSITIVE_INFINITY))
                putDoubleArray("doubles",doubleArrayOf(Double.MIN_VALUE,Double.MAX_VALUE));putByteArray("bytes",byteArrayOf(-128,127))
                putShortArray("shorts",shortArrayOf(Short.MIN_VALUE,Short.MAX_VALUE));putCharArray("chars",charArrayOf('应','弦'))
                putStringArray("strings",arrayOf("",null,"text"))
                putBundle("nested",Bundle().apply {putString("key","value")})
                putParcelable("persistable",PersistableBundle().apply {putLong("id",Long.MAX_VALUE);putPersistableBundle("child",PersistableBundle().apply{putBoolean("ok",true)})})
            }
            val first=Intent("owned.first").apply {
                setDataAndType(Uri.parse("owned://stack/first"),"text/plain");`package`="owned.publisher"
                component=ComponentName("owned.publisher","owned.publisher.Entry");addCategory("owned.category")
                flags=Intent.FLAG_ACTIVITY_CLEAR_TOP;sourceBounds=Rect(1,2,30,40);putExtras(extra)
            }
            val second=Intent("owned.second").apply {selector=Intent("owned.selector").apply {putExtra("retained",Long.MAX_VALUE)}}
            val snapshot=ShortcutIntentCodec.snapshot(arrayOf(first,second))
            val portable=ShortcutTarget(packageName="owned.publisher",id="owned",intents=snapshot)
            val decoded=Wire.json.decodeFromString<ShortcutTarget>(Wire.json.encodeToString(portable))
            val restored=ShortcutIntentCodec.restore(decoded)
            check(restored.size==2 && restored[0].action=="owned.first" && restored[1].action=="owned.second")
            check(restored[0].getLongExtra("long",0)==Long.MAX_VALUE && restored[0].getLongArrayExtra("longs")!!.contentEquals(longArrayOf(Long.MIN_VALUE,Long.MAX_VALUE)))
            check(restored[0].extras!!.containsKey("nullable") && restored[0].extras!!.get("nullable")==null)
            check(ShortcutIntentCodec.snapshot(restored)==snapshot){"Intent stack/type/data changed during round trip"}
            fun rejects(intent:Intent){check(runCatching{ShortcutIntentCodec.snapshot(arrayOf(intent))}.isFailure)}
            rejects(Intent("owned.clip").apply {clipData=ClipData.newPlainText("owned","text")})
            rejects(Intent("owned.unsupported").putExtra("unknown",java.util.Date(0)))
            rejects(Intent("owned.large").putExtra("bytes",ByteArray(4097)))
            results.putString("shortcutContracts","PASS: full stack, primitive/array/nested types, exact long/null, nonportable/budget rejection; no system launch")
            runner.finish(Activity.RESULT_OK,results)
        } catch(error:Throwable) {
            results.putString("shortcutContracts","FAIL: ${error.javaClass.name}: ${error.message}")
            runner.finish(Activity.RESULT_CANCELED,results)
        }
    }
}
