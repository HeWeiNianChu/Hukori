package com.hewei.hukori.hook

import android.content.ComponentName
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Message
import com.hewei.hukori.model.ScreenshotNativeEvents
import com.hewei.hukori.model.TriggerEvent
import java.io.OutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.UUID

/** Independent screenshot apps only. Mutable original objects never leave their call/worker. */
internal class VendorScreenshotEventSources(
    private val context: Context,
    private val loader: ClassLoader,
    private val install: (Executable, String, SystemEventSources.Observer) -> AutoCloseable,
    deadline: (Long, () -> Unit) -> AutoCloseable,
    emit: (TriggerEvent, Long) -> Unit,
    private val problem: (String?) -> Unit,
) : ScreenshotSource {
    private val observations = ScreenshotObservations(deadline, emit, { problem("厂商截图关联达到容量限制") })
    private data class PendingSave(val capture:ScreenshotCapture,val id:String,val uri:String,val name:String?,val time:Long?)
    private val pending=ScreenshotPendingPublication<PendingSave>(deadline,{problem("延后截图发布关联达到容量限制")})
    private var resources: SourceResources? = null
    private var prepared = false
    private var requirements = ScreenshotRequirements()
    private data class Scope(var capture: ScreenshotCapture?, val previous: Scope?, val id: String = UUID.randomUUID().toString(),
        val proof: ScreenshotSaveProof = ScreenshotSaveProof(), var uri: String? = null, var path: String? = null,
        var name: String? = null, var time: Long? = null, var pendingRegistered: Boolean = false)
    private val scopes = ThreadLocal<Scope>()
    private val media = ThreadLocal<Scope>()
    private data class Write(val scope: Scope, val previous: Write?, val uri: String?, val bitmap: WeakReference<Any>, var compressed: Boolean = false)
    private val writes = ThreadLocal<Write>()
    private data class Hook(val member: Executable, val id: String, val observer: SystemEventSources.Observer)
    private val intType = Int::class.javaPrimitiveType!!
    private val boolType = Boolean::class.javaPrimitiveType!!

    @Synchronized override fun update(needs: ScreenshotRequirements, user: Int, revision: Long) {
        if (needs.enabled && needs == requirements && prepared && resources != null) {
            if (!observations.ownedBy(user)) pending.close()
            observations.update(user, revision, true)
            problem(null)
            return
        }
        observations.update(user,revision,false); pending.close()
        if(!needs.enabled) { close(); return }
        if(needs != requirements) { close(); requirements=needs }
        if(!prepared && resources != null) { resources!!.close(); resources=null }
        if(resources == null) {
            val owned=SourceResources(); resources=owned
            try {
                val methods=ScreenshotSourceMethods(context,loader)
                val hooks=methods.prepare { when(context.packageName) {
                    ScreenshotNativeEvents.OPLUS -> prepareOplus(methods)
                    ScreenshotNativeEvents.MIUI -> prepareMiui(methods)
                    else -> error("unsupported_screenshot_source")
                } }
                hooks.forEach { owned.handles += install(it.member,it.id,owned.observer(it.observer)) }
                prepared = true
            } catch(t:Throwable) { runCatching { owned.close(); resources=null }.onFailure(t::addSuppressed); throw t }
        }
        observations.update(user,revision,true); problem(null)
    }
    private fun restore(scope: Scope) { if(scope.previous == null) scopes.remove() else scopes.set(scope.previous) }
    private fun finish(scope: Scope, successful: Boolean, oplus: Boolean) {
        try {
            val capture=scope.capture ?: return
            if(successful && observations.valid(capture) && scope.proof.complete(scope.uri,oplus)) {
                observations.exportCreated(scope.id,capture)
                observations.completed(scope.id,ScreenshotSaved(scope.uri,scope.name,scope.time,true))
            }
        } finally { restore(scope) }
    }
    private fun exact(methods: ScreenshotSourceMethods, type: Class<*>, name: String, result: Class<*>, vararg params: Class<*>): Method =
        methods.exact(type.getDeclaredMethod(name,*params).apply { check(returnType == result && !isBridge) },"screenshot.vendor.${type.name}.$name")
    private fun request(type: String, valid: (Array<Any?>)->Boolean = {true}) = object : SystemEventSources.Observer {
        override fun before(receiver: Any?, args: Array<Any?>): Any? {
            if(valid(args)) observations.capture(ScreenshotSnapshot(type=type))?.let(observations::requested)
            return null
        }
    }
    private fun mediaHooks(hooks: MutableList<Hook>, oplus: Boolean, requirePendingClear: Boolean = oplus) {
        val update=ContentResolver::class.java.getDeclaredMethod("update",Uri::class.java,ContentValues::class.java,String::class.java,Array<String>::class.java)
        check(update.returnType == intType)
        data class Commit(val scope: Scope,val uri:String?,val pending:Int?)
        hooks += Hook(update,"screenshot.vendor.media.update",object : SystemEventSources.Observer {
            override fun before(receiver: Any?,args:Array<Any?>):Any? {
                val scope=scopes.get()?.takeIf { it.capture != null } ?: return null
                val values=args[1] as? ContentValues ?: return null
                @Suppress("UNCHECKED_CAST") val uri=ScreenshotSaveProof.updatedUri((args[0] as? Uri)?.toString(),args[2] as? String,args[3] as? Array<String>)
                val pending=values.getAsInteger("is_pending")
                if(requirePendingClear && pending != 0) return null
                if(oplus && ScreenshotSaveProof.key(scope.uri) != uri) return null
                return Commit(scope,uri,pending)
            }
            override fun after(receiver: Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                val c=state as? Commit ?: return
                if(error == null && scopes.get() === c.scope) c.scope.proof.commit(c.uri,result as? Int ?: 0,c.pending)
            }
        })
        if(oplus) return
        val bundleUpdate=try { ContentResolver::class.java.getDeclaredMethod("update",Uri::class.java,ContentValues::class.java,Bundle::class.java) } catch(_:NoSuchMethodException) { null }
        if(bundleUpdate != null) {
        check(bundleUpdate.returnType == intType)
        hooks += Hook(bundleUpdate,"screenshot.vendor.media.update.bundle",object:SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any? {
                val scope=scopes.get()?.takeIf{it.capture!=null}?:return null
                if(args[2]!=null)return null
                val values=args[1] as? ContentValues?:return null
                if(values.getAsInteger("is_pending") != 0)return null
                return Commit(scope,(args[0] as? Uri)?.toString(),0)
            }
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                val c=state as? Commit?:return
                if(error==null&&scopes.get()===c.scope)c.scope.proof.commit(c.uri,result as? Int?:0,c.pending)
            }
        })
        }
        val insert=ContentResolver::class.java.getDeclaredMethod("insert",Uri::class.java,ContentValues::class.java)
        check(insert.returnType == Uri::class.java)
        hooks += Hook(insert,"screenshot.vendor.media.insert",object : SystemEventSources.Observer {
            override fun before(receiver: Any?,args:Array<Any?>):Any? {
                val scope=scopes.get()?.takeIf { it.capture != null && media.get() === it } ?: return null
                val values=args[1] as? ContentValues ?: return null
                return Commit(scope,null,values.getAsInteger("is_pending"))
            }
            override fun after(receiver: Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                val c=state as? Commit ?: return
                if(error == null && scopes.get() === c.scope) c.scope.proof.commit((result as? Uri)?.toString(),1,c.pending)
            }
        })
    }
    private fun prepareOplus(methods: ScreenshotSourceMethods): List<Hook> {
        val hooks=ArrayList<Hook>()
        if(requirements.requested) {
            val old=methods.type("com.oplus.screenshot.screenshot.core.ScreenshotContext")
            if(old != null) hooks += Hook(exact(methods,old,"start",Void.TYPE,Runnable::class.java,Bundle::class.java,boolType),"screenshot.oplus.request",request("UNKNOWN") { it[2] == false })
            else {
                val queue=requireNotNull(methods.type("com.oplus.screenshot.screenshot.task.TaskWorkerQueue"))
                val data=requireNotNull(methods.type("com.oplus.screenshot.common.core.ScreenshotRequest"))
                hooks += Hook(exact(methods,queue,"e",Void.TYPE,data),"screenshot.oplus.request",request("UNKNOWN"))
            }
            val long=requireNotNull(methods.type("com.oplus.screenshot.longshot.service.impl.LongshotServiceBinder"))
            hooks += Hook(exact(methods,long,"start",Void.TYPE,requireNotNull(methods.type("com.oplus.screenshot.IOplusLongshotCallback"))),"screenshot.oplus.long.request",request("LONG"))
        }
        if(!requirements.saved) return hooks
        val current=methods.type("com.oplus.screenshot.save.executor.StoreExecutor")
        val store=current ?: requireNotNull(methods.type("com.oplus.screenshot.save.executor.b"))
        val info=requireNotNull(methods.type(if(current == null) "gc.b" else "e6.b"))
        val modeType=requireNotNull(methods.type(if(current == null) "gc.e" else "com.oplus.screenshot.save.info.SaveMode"))
        check(modeType.isEnum && modeType.enumConstants.map { (it as Enum<*>).name }.containsAll(listOf("SCREENSHOT","LONGSHOT")))
        val mode=methods.field(store,"a",modeType)
        val name=info.getDeclaredMethod("getName").apply { check(returnType == String::class.java); isAccessible=true }
        val top=info.getDeclaredMethod("getTopActivity").apply { check(returnType == ComponentName::class.java); isAccessible=true }
        hooks += Hook(exact(methods,store,if(current == null) "e" else "d",Void.TYPE,Uri::class.java,info,intType),"screenshot.oplus.store",object : SystemEventSources.Observer {
            override fun before(receiver: Any?,args:Array<Any?>):Any {
                val type=when((mode.get(receiver) as Enum<*>).name) { "SCREENSHOT"->"UNKNOWN"; "LONGSHOT"->"LONG"; else->null }
                val uri=(args[0] as? Uri)?.toString()
                val capture=if(type == null || ScreenshotSaveProof.key(uri) == null) null else observations.capture(
                    ScreenshotSnapshot((top.invoke(args[1]) as? ComponentName)?.packageName,type),ScreenshotSaveProof.user(uri))
                return Scope(capture,scopes.get(),uri=uri,name=name.invoke(args[1]) as? String).also(scopes::set)
            }
            override fun after(receiver: Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) { (state as? Scope)?.let { finish(it,error == null,true) } }
            override fun cancelled(state:Any?) { (state as? Scope)?.let { finish(it,false,true) } }
        })
        hooks += Hook(exact(methods,store,if(current == null) "i" else "h",intType,ContentResolver::class.java,Uri::class.java),"screenshot.oplus.size",object : SystemEventSources.Observer {
            override fun before(receiver: Any?,args:Array<Any?>):Any? = scopes.get()?.takeIf { it.capture != null }?.let { it to (args[1] as? Uri)?.toString() }
            override fun after(receiver: Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                @Suppress("UNCHECKED_CAST") val pair=state as? Pair<Scope,String?> ?: return
                if(error == null && scopes.get() === pair.first) pair.first.proof.size(pair.second,result as? Int ?: 0)
            }
        })
        mediaHooks(hooks,true)
        return hooks
    }
    private fun prepareMiui(methods: ScreenshotSourceMethods): List<Hook> {
        val hooks=ArrayList<Hook>()
        val p="com.miui.screenshot."
        val hyper=methods.type(p+"core.domain.ScreenshotRequest") != null
        fun type(name:String)=requireNotNull(methods.type(name)) { "miui_screenshot_contract_missing:$name" }
        if(requirements.requested) {
            if(hyper) {
                val requestType=type(p+"core.domain.ScreenshotRequest")
                val kind=requestType.getDeclaredMethod("getType").apply{check(returnType==intType);isAccessible=true}
                val top=requestType.getDeclaredMethod("getTopComponent").apply{check(returnType==ComponentName::class.java);isAccessible=true}
                val display=requestType.getDeclaredMethod("getDisplayId").apply{check(returnType==intType);isAccessible=true}
                val user=requestType.getDeclaredMethod("getUserId").apply{check(returnType==intType);isAccessible=true}
                hooks += Hook(exact(methods,type(p+"TakeScreenshotService"),"j",Void.TYPE,requestType,java.util.function.Consumer::class.java,type(p+"TakeScreenshotService\$b")),"screenshot.hyper.request",object:SystemEventSources.Observer {
                    override fun before(receiver:Any?,args:Array<Any?>):Any? {
                        val request=args[0]?:return null
                        val mode=VendorScreenshotKinds.hyper(kind.invoke(request) as Int) ?: return null
                        observations.capture(ScreenshotSnapshot((top.invoke(request) as? ComponentName)?.packageName,mode,(display.invoke(request) as Int).takeIf{it>=0}),user.invoke(request) as Int)?.let(observations::requested)
                        return null
                    }
                })
                val controller=type(p+"GlobalScreenshotDisplay")
                hooks += Hook(exact(methods,controller,"f",Void.TYPE,controller,type(p+"GlobalScreenshotDisplay\$n")),"screenshot.hyper.long.request",request("LONG"))
            } else {
                hooks += Hook(exact(methods,type(p+"TakeScreenshotService"),"a",Void.TYPE,Message::class.java),"screenshot.miui.request",object : SystemEventSources.Observer {
                    override fun before(receiver:Any?,args:Array<Any?>):Any? {
                        val kind=when((args[0] as? Message)?.what) { 2,4->"FULL"; 3,5->"REGION"; else->return null }
                        observations.capture(ScreenshotSnapshot(type=kind))?.let(observations::requested); return null
                    }
                })
                hooks += Hook(exact(methods,type(p+"GlobalScreenshotDisplay"),"a",Void.TYPE,type(p+"GlobalScreenshotDisplay\$i")),"screenshot.miui.long.request",request("LONG"))
            }
        }
        if(!requirements.saved) return hooks
        val worker=type(p+if(hyper) "a0" else "m0"); val input=type(p+if(hyper) "X" else "l0"); val resultType=type(p+if(hyper) "h0" else "p0"); val log=type(if(hyper) "r1.a" else p+"r0")
        val resultField=methods.field(worker,"a",resultType)
        val image=methods.field(input,"b",Bitmap::class.java)
        val resultUri=methods.field(resultType,if(hyper) "g" else "a",Uri::class.java)
        val resultSuccess=methods.field(resultType,if(hyper) "h" else "b",java.lang.Boolean::class.java)
        val resultPath=methods.field(resultType,if(hyper) "k" else "e",String::class.java)
        val resultName=methods.field(resultType,if(hyper) "l" else "f",String::class.java)
        val resultTime=methods.field(resultType,if(hyper) "m" else "g",java.lang.Long::class.java)
        val width=methods.field(resultType,if(hyper) "n" else "h",java.lang.Integer::class.java)
        val height=methods.field(resultType,if(hyper) "o" else "i",java.lang.Integer::class.java)
        fun copyResult(scope:Scope,data:Any?) {
            if(data == null) return
            scope.uri=(resultUri.get(data) as? Uri)?.toString(); scope.path=resultPath.get(data) as? String
            scope.name=resultName.get(data) as? String; scope.time=(resultTime.get(data) as? Number)?.toLong()
            scope.capture=scope.capture?.let { it.copy(snapshot=it.snapshot.copy(width=(width.get(data) as? Number)?.toInt(),height=(height.get(data) as? Number)?.toInt())) }
        }
        fun rememberPublication(scope:Scope,data:Any) {
            if(scope.pendingRegistered || !observations.valid(scope.capture ?: return) || scope.uri == null ||
                !scope.proof.hasWrite(scope.uri) || scope.proof.complete(scope.uri,false)) return
            pending.put(data,PendingSave(requireNotNull(scope.capture),scope.id,requireNotNull(scope.uri),scope.name,scope.time))
            scope.pendingRegistered=true
        }
        fun contextObserver(kind:String)=object : SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any = Scope(observations.capture(ScreenshotSnapshot(type=kind)),scopes.get()).also(scopes::set)
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) { (state as? Scope)?.let(::restore) }
            override fun cancelled(state:Any?) { (state as? Scope)?.let(::restore) }
        }
        hooks += Hook(exact(methods,type(p+if(hyper) "z" else "h0"),if(hyper) "X1" else "a",Void.TYPE,type(p+if(hyper) "interfaces.ISaveCallback" else "w0.a"),type(p+if(hyper) "interfaces.ITotalFinishCallback" else "w0.b")),"screenshot.miui.full.context",contextObserver("FULL"))
        hooks += Hook(exact(methods,type(if(hyper) "k1.q" else "com.miui.partialscreenshot.e"),if(hyper) "o0" else "a",Void.TYPE,type(p+if(hyper) "interfaces.ISaveCallback" else "w0.a")),"screenshot.miui.region.context",contextObserver("REGION"))
        if(hyper) hooks += Hook(exact(methods,type(p+"GlobalScreenshotDisplay"),"v0",Void.TYPE,resultType,Bitmap::class.java),
            "screenshot.hyper.long.new.row",contextObserver("LONG"))
        val constructor=worker.getDeclaredConstructor(input,log)
        hooks += Hook(methods.constructor(constructor,"screenshot.miui.worker.constructor"),"screenshot.miui.worker.constructor",object : SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any? {
                val capture=scopes.get()?.capture ?: return null
                val bitmap=image.get(args[0]) as? Bitmap ?: return null
                return capture.copy(snapshot=capture.snapshot.copy(width=bitmap.width,height=bitmap.height))
            }
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                if(error == null && receiver != null && state is ScreenshotCapture) observations.workerCreated(receiver,state)
            }
        })
        hooks += Hook(exact(methods,worker,if(hyper) "d" else "a",input,java.lang.reflect.Array.newInstance(input,0).javaClass),"screenshot.miui.worker.run",object : SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any = Scope(receiver?.let(observations::takeWorker),scopes.get()).also(scopes::set)
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                val scope=state as? Scope ?: return
                var success=false
                try { if(error == null && scope.capture != null) { val data=resultField.get(receiver); copyResult(scope,data); success=resultSuccess.get(data) == true
                    if(hyper && success) rememberPublication(scope,data) } }
                finally { finish(scope,success,false) }
            }
            override fun cancelled(state:Any?) { (state as? Scope)?.let { finish(it,false,false) } }
        })
        // The actual AsyncTask cancellation result retires only this task's weak identity.
        val cancel=android.os.AsyncTask::class.java.getDeclaredMethod("cancel",boolType).apply { check(returnType == boolType) }
        hooks += Hook(cancel,"screenshot.miui.worker.cancel",object : SystemEventSources.Observer {
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                if(error == null && result == true && worker.isInstance(receiver)) observations.takeWorker(requireNotNull(receiver))
            }
        })
        val controller=type(p+"GlobalScreenshotDisplay"); val longWorker=type(p+if(hyper) "GlobalScreenshotDisplay\$a" else "GlobalScreenshotDisplay\$g")
        val parent=longWorker.declaredFields.single { it.type == controller }.apply { isAccessible=true }
        val dataField=controller.declaredFields.single { it.type == resultType }.apply { isAccessible=true }
        hooks += Hook(exact(methods,longWorker,"a",Bitmap::class.java,Array<java.lang.Void>::class.java),"screenshot.miui.long.run",object : SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any {
                val data=dataField.get(parent.get(receiver)); val uri=(resultUri.get(data) as? Uri)?.toString()
                val capture=if(ScreenshotSaveProof.key(uri) == null) null else observations.capture(ScreenshotSnapshot(type="LONG"),ScreenshotSaveProof.user(uri))
                return Scope(capture,scopes.get()).also { copyResult(it,data); scopes.set(it) }
            }
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                val scope=state as? Scope ?: return
                var success=false
                try { if(error == null && result is Bitmap && scope.capture != null) { copyResult(scope,dataField.get(parent.get(receiver))); success=true } }
                finally { finish(scope,success,false) }
            }
            override fun cancelled(state:Any?) { (state as? Scope)?.let { finish(it,false,false) } }
        })
        val mediaHelper=exact(methods,type(p+if(hyper) "util.MediaUtils" else "x0.j"),if(hyper) "q" else "a",Uri::class.java,Context::class.java,resultType,log)
        data class MediaFrame(val scope:Scope?,val previous:Scope?)
        hooks += Hook(mediaHelper,"screenshot.miui.media.context",object : SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any = MediaFrame(scopes.get(),media.get()).also { if(it.scope == null)media.remove() else media.set(it.scope) }
            private fun restoreMedia(frame:MediaFrame) { if(frame.previous == null) media.remove() else media.set(frame.previous) }
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                val frame=state as? MediaFrame ?: return
                try { if(error == null) frame.scope?.uri=(result as? Uri)?.toString() } finally { restoreMedia(frame) }
            }
            override fun cancelled(state:Any?) { (state as? MediaFrame)?.let(::restoreMedia) }
        })
        val writer=type(if(hyper) "u1.e\$a" else p+"x0.e\$a")
        fun writeObserver(path:Boolean)=object : SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any? {
                val scope=scopes.get()?.takeIf { it.capture != null } ?: return null
                val uri=if(path) { if(args[2] != scope.path) return null; scope.uri } else (args[2] as? Uri)?.toString()
                if(ScreenshotSaveProof.key(uri) == null || scope.uri != uri) return null
                return Write(scope,writes.get(),uri,WeakReference(requireNotNull(args[1]))).also(writes::set)
            }
            private fun restoreWrite(frame:Write) { if(frame.previous == null) writes.remove() else writes.set(frame.previous) }
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                val frame=state as? Write ?: return
                try { frame.scope.proof.written(frame.uri,frame.compressed,error == null && result == true) } finally { restoreWrite(frame) }
            }
            override fun cancelled(state:Any?) { (state as? Write)?.let(::restoreWrite) }
        }
        if(hyper) {
            val base=arrayOf(Context::class.java,Bitmap::class.java,Uri::class.java,OutputStream::class.java,Bitmap.CompressFormat::class.java,log,boolType,boolType)
            hooks += Hook(exact(methods,writer,"f",boolType,*base),"screenshot.hyper.write.long",writeObserver(false))
            hooks += Hook(exact(methods,writer,"j",boolType,*(base+intType)),"screenshot.hyper.write.normal",writeObserver(false))
            // Register before the original method schedules its publish worker. Registering only
            // at doInBackground exit races that worker. No original result object is retained.
            val notify=exact(methods,type(p+"util.MediaUtils"),"m",Void.TYPE,Context::class.java,resultType)
            hooks += Hook(notify,"screenshot.hyper.publish.schedule",object:SystemEventSources.Observer {
                override fun before(receiver:Any?,args:Array<Any?>):Any? {
                    val scope=scopes.get()?:return null
                    val data=args[1]?:return null
                    if(resultSuccess.get(data)==true) { copyResult(scope,data); rememberPublication(scope,data) }
                    return null
                }
            })
            // Delayed publication may run in a different original worker. Transfer only verified scalar proof.
            data class PublishFrame(val scope:Scope,val inherited:Boolean)
            val publish=exact(methods,type(p+"util.MediaUtils"),"l",Void.TYPE,Context::class.java,resultType)
            hooks += Hook(publish,"screenshot.hyper.publish",object:SystemEventSources.Observer {
                override fun before(receiver:Any?,args:Array<Any?>):Any? {
                    val data=args[1]?:return null
                    val existing=scopes.get()
                    val uri=(resultUri.get(data) as? Uri)?.toString()
                    if(existing?.capture != null && existing.uri==uri) { pending.take(data); return PublishFrame(existing,true) }
                    val saved=pending.take(data)?:return null
                    if(!observations.valid(saved.capture)||saved.uri!=uri || saved.capture.snapshot.width!=(width.get(data) as? Number)?.toInt() ||
                        saved.capture.snapshot.height!=(height.get(data) as? Number)?.toInt())return null
                    val scope=Scope(saved.capture,existing,id=saved.id,uri=saved.uri,name=saved.name,time=saved.time)
                    scope.proof.written(saved.uri,true,true);scopes.set(scope)
                    return PublishFrame(scope,false)
                }
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    (state as? PublishFrame)?.takeUnless{it.inherited}?.let{finish(it.scope,error==null,false)}
                }
                override fun cancelled(state:Any?) { (state as? PublishFrame)?.takeUnless{it.inherited}?.let{finish(it.scope,false,false)} }
            })
        } else {
            hooks += Hook(exact(methods,writer,"a",boolType,Context::class.java,Bitmap::class.java,Uri::class.java,OutputStream::class.java,Bitmap.CompressFormat::class.java,log,boolType),"screenshot.miui.write.uri",writeObserver(false))
            hooks += Hook(exact(methods,writer,"a",boolType,log,Bitmap::class.java,String::class.java,boolType),"screenshot.miui.write.path",writeObserver(true))
        }
        val compress=Bitmap::class.java.getDeclaredMethod("compress",Bitmap.CompressFormat::class.java,intType,OutputStream::class.java)
        check(compress.returnType == boolType)
        hooks += Hook(compress,"screenshot.miui.compress",object : SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any? = writes.get()?.takeIf { it.bitmap.get() === receiver }
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                (state as? Write)?.let { if(writes.get() === it) it.compressed=error == null && result == true }
            }
        })
        mediaHooks(hooks,false,hyper)
        return hooks
    }
    @Synchronized override fun close() {
        prepared=false
        try {
            SourceResources.closeAll(observations,pending,AutoCloseable { resources?.close(); resources=null })
        } finally { scopes.remove(); media.remove(); writes.remove() }
    }
}
