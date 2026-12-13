package com.hewei.hukori.screenshot

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.IBinder
import android.view.SurfaceControl
import com.hewei.hukori.model.*
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer
import java.util.function.ObjIntConsumer

/** An entered async submission is unknown until its actual callback; never retry that request. */
class CaptureSubmissionUnknown(cause: Throwable) : RuntimeException("截图提交结果未知：${cause.message}",cause)
/** Only a completed capture/readback (or the protected setter before submission) may retry. */
internal class CaptureAttemptFailure(cause: Throwable) : RuntimeException(cause.message,cause)

/** Contracts are prepared once per host/loader; protected capture may retry once with redaction. */
class CaptureBackend private constructor(
    val name: String,
    val capabilities: ScreenshotCapabilities,
    private val execute: (ScreenshotCaptureTarget, ScreenshotRect, ScreenshotSpec, (Result<Bitmap>) -> Unit) -> Unit,
) {
    fun capture(token: IBinder, rect: ScreenshotRect, rotation: Int, spec: ScreenshotSpec, complete: (Result<Bitmap>) -> Unit) =
        capture(ScreenshotCaptureTarget(token,rotation=rotation),rect,spec,complete)
    fun capture(target: ScreenshotCaptureTarget, rect: ScreenshotRect, spec: ScreenshotSpec, complete: (Result<Bitmap>) -> Unit) =
        capture(target,rect,spec,{},complete)
    fun capture(target: ScreenshotCaptureTarget, rect: ScreenshotRect, spec: ScreenshotSpec,
        beforeCapture: () -> Unit, complete: (Result<Bitmap>) -> Unit) {
        val uncertain=AtomicBoolean()
        fun attempt(selected: ScreenshotSpec, previous: Throwable?=null) {
            fun finish(result: Result<Bitmap>) {
                val failure=result.exceptionOrNull()
                if(previous!=null && failure!=null && failure!==previous)failure.addSuppressed(previous)
                complete(result)
            }
            try { capabilities.validate(selected);beforeCapture() }
            catch(t:Throwable) { finish(Result.failure(t));return }
            execute(target,rect,selected) { result ->
                val failure=result.exceptionOrNull()
                if(failure is CaptureSubmissionUnknown)uncertain.set(true)
                if(selected.protectedContent==ScreenshotProtection.CAPTURE && failure is CaptureAttemptFailure && !uncertain.get())
                    attempt(selected.copy(protectedContent=ScreenshotProtection.REDACT),failure)
                else finish(result)
            }
        }
        attempt(capabilities.resolveProtectedContent(spec))
    }

    companion object {
        private val integer=Int::class.javaPrimitiveType!!
        private val boolean=Boolean::class.javaPrimitiveType!!
        private val float=Float::class.javaPrimitiveType!!
        private fun retryableFailure(error: Throwable): Throwable {
            val cause=if(error is InvocationTargetException)error.targetException else error
            return if(cause is Exception && cause !is CancellationException && cause !is InterruptedException &&
                cause !is CaptureSubmissionUnknown)CaptureAttemptFailure(cause) else cause
        }
        private class ListenerLease { var listener: Any?=null;var consumer: Any?=null;var arguments: Any?=null }
        private data class Route(val constructor: Constructor<*>,val build: Method,val crop: Method,val size: Method?,
            val secure: Method,val protected: Method,val policies: Boolean,val options: Map<ScreenshotFeature,Method>,
            val async: Method?,val sync: Method?,val children: Method?)
        fun prepare(loader: ClassLoader, decoder: Executor): CaptureBackend {
            val failures=ArrayList<String>()
            for(name in listOf("android.window.ScreenCaptureInternal","android.window.ScreenCapture","android.view.SurfaceControl")) {
                try { return modern(loader,name,decoder) }
                catch(t: ReflectiveOperationException) { failures += "$name: ${t.message}" }
                catch(t: LinkageError) { failures += "$name: ${t.message}" }
            }
            try {
                val legacy=LegacyScreenshotCapture.prepare(loader)
                return CaptureBackend("SurfaceControl.screenshotToBuffer / system_server",legacy.capabilities) { target,_,spec,complete ->
                    try {
                        legacy.capabilities.validate(spec)
                        check(target.graphicBuffer!=null) { "旧版捕获需要 system_server 提供图像句柄，请加载新版模块" }
                        complete(Result.success(LegacyScreenshotCapture.decode(target)))
                    } catch(t:Throwable) { complete(Result.failure(t.cause ?: t)) }
                }
            } catch(t: ReflectiveOperationException) { failures += "legacy: ${t.message}" }
            error("当前系统捕获契约不匹配：${failures.joinToString()}")
        }
        private fun modern(loader: ClassLoader, name: String, decoder: Executor): CaptureBackend {
            fun type(suffix: String)=Class.forName(name+suffix,false,loader)
            val api=type("");val result=type("\$ScreenshotHardwareBuffer")
            val hardware=result.getMethod("getHardwareBuffer");val color=result.getMethod("getColorSpace")
            val wrap=Bitmap::class.java.getMethod("wrapHardwareBuffer",HardwareBuffer::class.java,ColorSpace::class.java)
                .also { if(it.returnType!=Bitmap::class.java || !Modifier.isStatic(it.modifiers))throw NoSuchMethodException("未知硬件位图读回契约") }
            if(hardware.returnType!=HardwareBuffer::class.java || color.returnType!=ColorSpace::class.java)
                throw NoSuchMethodException("未知捕获缓冲契约")
            val gainmap=runCatching { result.getDeclaredField("mGainmap").apply { isAccessible=true } }.getOrNull()
            val listenerType=runCatching { type("\$ScreenCaptureListener") }.getOrNull()
            fun optional(type:Class<*>,method:String,vararg parameters:Class<*>)=runCatching {
                type.getMethod(method,*parameters).apply { isAccessible=true }
            }.getOrNull()
            val consumerCtor=listenerType?.takeUnless { it.isInterface }?.let { optionalConstructor(it,ObjIntConsumer::class.java) }
            val oldConsumerCtor=if(consumerCtor==null)listenerType?.takeUnless { it.isInterface }?.let { optionalConstructor(it,Consumer::class.java) } else null
            val interfaceCallback=listenerType?.takeIf { it.isInterface }?.let { optional(it,"onScreenCaptureComplete",result) }
            val validListener=consumerCtor!=null || oldConsumerCtor!=null || interfaceCallback?.returnType==Void.TYPE
            fun route(layer:Boolean):Route {
                val stem=if(layer)"LayerCaptureArgs" else "DisplayCaptureArgs"
                val args=type("\$$stem");val builder=type("\$$stem\$Builder")
                val ctor=builder.getConstructor(if(layer)Class.forName("android.view.SurfaceControl",false,loader) else IBinder::class.java)
                val crop=builder.getMethod("setSourceCrop",Rect::class.java).apply { isAccessible=true }
                val build=builder.getMethod("build").apply { isAccessible=true }
                if(!args.isAssignableFrom(build.returnType))throw NoSuchMethodException("未知 capture arguments 返回类型")
                val securePolicy=optional(builder,"setSecureContentPolicy",integer)
                val protectedPolicy=optional(builder,"setProtectedContentPolicy",integer)
                val policies=securePolicy!=null && protectedPolicy!=null
                val secure=if(policies)securePolicy!! else builder.getMethod("setCaptureSecureLayers",boolean).apply { isAccessible=true }
                val protected=if(policies)protectedPolicy!! else builder.getMethod("setAllowProtected",boolean).apply { isAccessible=true }
                val method=if(layer)"captureLayers" else "captureDisplay"
                val async=if(validListener)optional(api,method,args,listenerType!!)?.takeIf {
                    Modifier.isStatic(it.modifiers) && it.returnType in listOf(integer,Void.TYPE)
                } else null
                val sync=if(async==null)optional(api,method,args)?.takeIf { Modifier.isStatic(it.modifiers) && it.returnType==result } else null
                if(async==null && sync==null)throw NoSuchMethodException("$method 缺少已核对的完成契约")
                val options=mapOf(
                    ScreenshotFeature.FRAME_SCALE to optional(builder,"setFrameScale",float,float),
                    ScreenshotFeature.GRAYSCALE to optional(builder,"setGrayscale",boolean),
                    ScreenshotFeature.UID_FILTER to optional(builder,"setUid",Long::class.javaPrimitiveType!!),
                    ScreenshotFeature.EXCLUDE_LAYERS to optional(builder,"setExcludeLayers",Array<SurfaceControl>::class.java),
                    ScreenshotFeature.EXCLUSION_MASK to optional(builder,"setExclusionMask",integer),
                    ScreenshotFeature.PRESERVE_COLORS to optional(builder,"setPreserveDisplayColors",boolean),
                    ScreenshotFeature.INSTALLATION_ORIENTATION to optional(builder,"setUseDisplayInstallationOrientation",boolean),
                    ScreenshotFeature.SYSTEM_OVERLAYS to optional(builder,"setIncludeSystemOverlays",boolean),
                    ScreenshotFeature.OPTIMIZED to optional(builder,"setCaptureMode",integer),
                ).mapNotNull { (k,v)->v?.let { k to it } }.toMap()
                val size=if(layer)null else builder.getMethod("setSize",integer,integer).apply { isAccessible=true }
                val children=if(layer)builder.getMethod("setChildrenOnly",boolean).apply { isAccessible=true } else null
                return Route(ctor,build,crop,size,secure,protected,policies,options,async,sync,children)
            }
            val display=route(false)
            val layer=try { route(true) } catch(_:ReflectiveOperationException) { null }
            val features=buildSet {
                add(ScreenshotFeature.SECURE_CAPTURE);add(ScreenshotFeature.PROTECTED_CAPTURE);add(ScreenshotFeature.FRAME_SCALE)
                addAll(display.options.keys)
                if(layer!=null) { add(ScreenshotFeature.LAYER_CAPTURE);if(ScreenshotFeature.EXCLUDE_LAYERS in layer.options)add(ScreenshotFeature.EXCLUDE_LAYERS) }
                // These setters cross JNI, but the reviewed SF implementation does not apply them.
                remove(ScreenshotFeature.SYSTEM_OVERLAYS);remove(ScreenshotFeature.INSTALLATION_ORIENTATION)
                if(layer==null || ScreenshotFeature.EXCLUSION_MASK !in layer.options)remove(ScreenshotFeature.EXCLUSION_MASK)
                if(display.policies && (layer==null || ScreenshotFeature.UID_FILTER !in layer.options))remove(ScreenshotFeature.UID_FILTER)
            }
            val layerRequired=buildSet {
                if(ScreenshotFeature.EXCLUDE_LAYERS !in display.options)add(ScreenshotFeature.EXCLUDE_LAYERS)
                add(ScreenshotFeature.EXCLUSION_MASK)
                if(display.policies)add(ScreenshotFeature.UID_FILTER)
            }
            val layerFeatures=if(layer==null)emptySet() else (layer.options.keys + setOf(ScreenshotFeature.SECURE_CAPTURE,
                ScreenshotFeature.PROTECTED_CAPTURE,ScreenshotFeature.LAYER_CAPTURE)) -
                setOf(ScreenshotFeature.SYSTEM_OVERLAYS,ScreenshotFeature.INSTALLATION_ORIENTATION,ScreenshotFeature.OPTIMIZED)
            val caps=ScreenshotCapabilities(features=features,asynchronous=display.async!=null,layerRequired=layerRequired,layerFeatures=layerFeatures,reasons=mapOf(
                ScreenshotFeature.SECURE_THROW to "所核合成实现未执行遇到安全图层即失败的策略",
                ScreenshotFeature.PROTECTED_THROW to "所核合成实现未执行遇到硬件受保护内容即失败的策略",
                ScreenshotFeature.SYSTEM_OVERLAYS to if(ScreenshotFeature.SYSTEM_OVERLAYS in display.options)"系统声明了此参数，但所核合成实现未执行；可使用图层排除中的系统覆盖窗口" else "当前接口没有系统覆盖层参数；可使用图层排除",
                ScreenshotFeature.INSTALLATION_ORIENTATION to if(ScreenshotFeature.INSTALLATION_ORIENTATION in display.options)"系统声明了此参数，但所核合成实现未执行" else "当前接口没有安装方向参数"))
            val pending=java.util.concurrent.ConcurrentHashMap.newKeySet<ListenerLease>()
            return CaptureBackend(name,caps) { target,rectangle,spec,complete ->
                val done=AtomicBoolean();val lease=ListenerLease()
                val submission=Any()
                var submissionExited=false
                var early:Pair<Any?,Int>?=null
                fun releaseListener() { pending.remove(lease);lease.listener=null;lease.consumer=null;lease.arguments=null }
                fun releaseBuffer(value:Any?) {
                    if(value!=null) {
                        runCatching { (hardware.invoke(value) as? HardwareBuffer)?.close() }
                        runCatching { (gainmap?.get(value) as? HardwareBuffer)?.close() }
                    }
                }
                fun received(value:Any?,status:Int,callbackCompleted:Boolean=true) {
                    val first=done.compareAndSet(false,true)
                    var bitmap:Bitmap?=null
                    try {
                        check(status==0 && value!=null) { "系统截图失败（状态 $status）" }
                        val buffer=hardware.invoke(value) as? HardwareBuffer ?: error("系统未返回图像缓冲")
                        check(buffer.usage and HardwareBuffer.USAGE_PROTECTED_CONTENT==0L) { "硬件受保护内容无法读回或编码" }
                        if(first) {
                            val expected=ScreenshotAction.outputSize(spec,rectangle)
                            check(buffer.width==expected.first && buffer.height==expected.second) { "系统返回尺寸与请求缩放不一致" }
                            val wrapped=wrap.invoke(null,buffer,color.invoke(value) as? ColorSpace) as? Bitmap ?: error("无法读取截图缓冲")
                            try { bitmap=wrapped.copy(Bitmap.Config.ARGB_8888,false) ?: error("无法复制截图缓冲") }
                            finally { wrapped.recycle() }
                        }
                    } catch(t:Throwable) {
                        bitmap?.recycle();bitmap=null
                        if(first) {
                            releaseBuffer(value);releaseListener()
                            // A null synchronous wrapper result can mean an internal wait timed out.
                            complete(Result.failure(if(callbackCompleted || value!=null)retryableFailure(t) else t))
                            return
                        }
                    }
                    releaseBuffer(value)
                    if(first) {
                        releaseListener()
                        complete(Result.success(requireNotNull(bitmap)))
                    }
                }
                fun decode(value:Any?,status:Int) {
                    try { decoder.execute { received(value,status) } }
                    catch(t:Throwable) {
                        releaseBuffer(value)
                        if(done.compareAndSet(false,true)) { releaseListener();complete(Result.failure(t)) }
                    }
                }
                fun enqueue(value:Any?,status:Int) {
                    val queued=synchronized(submission) {
                        if(submissionExited)false else {
                            if(early==null)early=value to status
                            else if(early?.first!==value)releaseBuffer(value)
                            true
                        }
                    }
                    if(!queued)decode(value,status)
                }
                var invoking=false
                var asyncSubmission=false
                var rejection:Throwable?=null
                try {
                    caps.validate(spec)
                    val useLayer=(spec.excludeLayers.isNotEmpty() && ScreenshotFeature.EXCLUDE_LAYERS !in display.options) ||
                        spec.exclusionMask.isNotEmpty() || (display.policies && spec.uidMode!=ScreenshotUidMode.ALL)
                    val selected=if(useLayer)requireNotNull(layer) { "过滤截图缺少可用的图层捕获契约" } else display
                    val source=if(useLayer)requireNotNull(target.root) { "目标显示屏根图层不可用" } else requireNotNull(target.token) { "目标显示屏令牌不可用" }
                    val b=selected.constructor.newInstance(source)
                    selected.crop.invoke(b,Rect(rectangle.left,rectangle.top,rectangle.right,rectangle.bottom))
                    val size=ScreenshotAction.outputSize(spec,rectangle)
                    selected.size?.invoke(b,size.first,size.second)
                    selected.children?.invoke(b,false)
                    selected.secure.invoke(b,if(selected.policies)spec.secureContent.policy else spec.secureContent==ScreenshotProtection.CAPTURE)
                    try { selected.protected.invoke(b,if(selected.policies)spec.protectedContent.policy else spec.protectedContent==ScreenshotProtection.CAPTURE) }
                    catch(t:InvocationTargetException) { throw retryableFailure(t) }
                    selected.options[ScreenshotFeature.FRAME_SCALE]?.invoke(b,spec.scaleX.toFloat(),spec.scaleY.toFloat())
                    if(spec.grayscale)requireNotNull(selected.options[ScreenshotFeature.GRAYSCALE]).invoke(b,true)
                    if(spec.uidMode!=ScreenshotUidMode.ALL)requireNotNull(selected.options[ScreenshotFeature.UID_FILTER]).invoke(b,spec.uid.toLong())
                    if(spec.excludeLayers.isNotEmpty())requireNotNull(selected.options[ScreenshotFeature.EXCLUDE_LAYERS]).invoke(b,target.excluded.toTypedArray() as Any)
                    if(spec.exclusionMask.isNotEmpty())requireNotNull(selected.options[ScreenshotFeature.EXCLUSION_MASK]).invoke(b,spec.exclusionMask.fold(0) { mask,item->mask or item.mask })
                    if(spec.preserveDisplayColors)requireNotNull(selected.options[ScreenshotFeature.PRESERVE_COLORS]).invoke(b,true)
                    if(spec.installationOrientation)requireNotNull(selected.options[ScreenshotFeature.INSTALLATION_ORIENTATION]).invoke(b,true)
                    if(spec.includeSystemOverlays)requireNotNull(selected.options[ScreenshotFeature.SYSTEM_OVERLAYS]).invoke(b,true)
                    if(spec.captureMode==ScreenshotCaptureMode.REQUIRE_OPTIMIZED)requireNotNull(selected.options[ScreenshotFeature.OPTIMIZED]).invoke(b,1)
                    val arguments=selected.build.invoke(b);lease.arguments=arguments
                    if(selected.async==null) {
                        invoking=true
                        received(requireNotNull(selected.sync).invoke(null,arguments),0,false)
                    } else {
                        val listener=when {
                            interfaceCallback!=null->Proxy.newProxyInstance(loader,arrayOf(listenerType)) { proxy,m,values -> when(m.name) {
                                "onScreenCaptureComplete"->{enqueue(values?.get(0),0);null}
                                "hashCode"->System.identityHashCode(proxy)
                                "equals"->proxy===values?.get(0)
                                "toString"->"HukoriScreenCaptureListener"
                                else->null
                            } }
                            consumerCtor!=null->consumerCtor.newInstance(ObjIntConsumer<Any?> { value,status->enqueue(value,status) }.also { lease.consumer=it })
                            else->oldConsumerCtor!!.newInstance(Consumer<Any?> { value->enqueue(value,0) }.also { lease.consumer=it })
                        }
                        lease.listener=listener;pending.add(lease)
                        asyncSubmission=true;invoking=true
                        val status=selected.async.invoke(null,arguments,listener)
                        if(status is Int && status!=0 && done.compareAndSet(false,true)) {
                            rejection=retryableFailure(IllegalStateException("系统拒绝截图（状态 $status）"))
                        }
                    }
                } catch(t:Throwable) {
                    if(invoking && asyncSubmission && t is InvocationTargetException) {
                        if(!done.get())complete(Result.failure(CaptureSubmissionUnknown(t.cause ?: t)))
                    } else if(done.compareAndSet(false,true)) {
                        releaseListener();complete(Result.failure(if(t is InvocationTargetException)t.targetException else t))
                    }
                } finally {
                    val pending=synchronized(submission) { submissionExited=true;early.also { early=null } }
                    val failure=rejection
                    if(failure!=null) {
                        pending?.let { releaseBuffer(it.first) }
                        releaseListener();complete(Result.failure(failure))
                    } else pending?.let { decode(it.first,it.second) }
                }
            }
        }
        private fun optionalConstructor(type:Class<*>,parameter:Class<*>)=runCatching { type.getConstructor(parameter) }.getOrNull()
    }
}
