package com.hewei.hukori.hook

import android.content.pm.ShortcutInfo
import com.hewei.hukori.discovery.SystemMethodQuery
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.CapabilityCaptures
import java.lang.reflect.Executable

/** Observe exactly the public request entry. Never accept/intercept/replay the launcher's request. */
internal class PinShortcutSource(private val loader:ClassLoader,private val captures:CapabilityCaptures,
    private val shortcuts:SystemShortcutService,private val user:()->Int,
    private val install:(Executable,String,SystemEventSources.Observer)->AutoCloseable):AutoCloseable {
    private val resources=SourceResources()
    @Volatile private var closed=false
    fun ready()=!closed && resources.handles.isNotEmpty()
    private data class Stamp(val owner:Int,val user:Int,val pkg:String,val ids:List<String>)
    fun start() {
        check(!closed && resources.handles.isEmpty())
        val method=SystemSourceMethods(loader).service(SystemMethodQuery("shortcut.pin.capture/1",
            "com.android.server.pm.ShortcutService","requestPinShortcut","boolean",
            listOf(listOf("java.lang.String","android.content.pm.ShortcutInfo","android.content.IntentSender","int"))))
        resources.handles+=install(method,"shortcut:pin-capture",resources.observer(object:SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any? {
                val pkg=args.getOrNull(0) as? String ?: return null;val current=args.getOrNull(3) as? Int ?: return null
                val owner=user()
                val ids=captures.interested("PIN",current,pkg,owner=owner)
                return if(ids.isEmpty())null else Stamp(owner,current,pkg,ids)
            }
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                val stamp=state as? Stamp ?: return
                if(error!=null || result!=true || stamp.owner!=user())return
                val info=args.getOrNull(1) as? ShortcutInfo ?: return
                if(info.`package`!=stamp.pkg)return
                val captured=try {CapabilityCaptureResult("CAPTURED",shortcut=shortcuts.capture(info,stamp.user))}
                    catch(t:Throwable){CapabilityCaptureResult("FAILED",error=(t.message ?: "无法保真保存此快捷方式").take(512))}
                captures.complete(stamp.ids,captured)
            }
        }))
    }
    override fun close(){closed=true;resources.close()}
}
