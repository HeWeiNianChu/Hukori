package com.hewei.hukori.hook

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.os.UserHandle
import com.hewei.hukori.discovery.SystemMethodQuery
import com.hewei.hukori.discovery.SystemMethodNotFoundException
import com.hewei.hukori.model.TriggerEvent
import java.lang.reflect.*
import java.util.UUID
import java.util.function.Consumer

/** Observes system screenshot boundaries; does not change arguments, results or exceptions. */
internal class ScreenshotEventSources(
    private val context: Context,
    private val loader: ClassLoader,
    private val install: (Executable, String, SystemEventSources.Observer) -> AutoCloseable,
    deadline: (Long, () -> Unit) -> AutoCloseable,
    emit: (TriggerEvent, Long) -> Unit,
    private val problem: (String?) -> Unit,
) : ScreenshotSource {
    private val observations = ScreenshotObservations(deadline, emit, { problem("截图事件关联或输出达到容量限制") }, expired = { problem("截图保存关联超过 120 秒已释放，无法确认该次后续结果") })
    private var resources: SourceResources? = null
    private var prepared = false
    private var requirements = ScreenshotRequirements()
    private data class Scope(val capture: ScreenshotCapture?)
    private data class Frame(val previous: Scope?)
    private val scopes = ThreadLocal<Scope>()
    private val prefix = "com.android.systemui.screenshot."
    private val intType = Int::class.javaPrimitiveType!!
    private val longType = Long::class.javaPrimitiveType!!
    private val boolType = Boolean::class.javaPrimitiveType!!

    @Synchronized override fun update(needs: ScreenshotRequirements, user: Int, revision: Long) {
        if (needs.enabled && needs == requirements && prepared && resources != null) {
            observations.update(user, revision, true)
            problem(null)
            return
        }
        observations.update(user, revision, false)
        if (!needs.enabled) { close(); return }
        if (needs != requirements) { close(); requirements = needs }
        if (!prepared && resources != null) { resources!!.close(); resources = null }
        if (resources == null) {
            val owned = SourceResources()
            // Retain failed cleanup handles until a later explicit update/close retries them.
            resources = owned
            try {
                val prepared = prepare()
                prepared.forEach { (method, id, observer) -> owned.handles += install(method, id, owned.observer(observer)) }
                this.prepared = true
            } catch (failure: Throwable) {
                runCatching { owned.close(); resources = null }.onFailure(failure::addSuppressed)
                throw failure
            }
        }
        observations.update(user, revision, true)
        problem(null)
    }
    private data class Hook(val executable: Executable, val id: String, val observer: SystemEventSources.Observer)
    private fun contextObserver(read: (Any?, Array<Any?>) -> ScreenshotCapture?, requested: Boolean = false) = object : SystemEventSources.Observer {
        override fun before(receiver: Any?, args: Array<Any?>): Any {
            val capture = read(receiver, args)
            val previous = scopes.get()
            if (requested && capture != null) observations.requested(capture)
            scopes.set(Scope(capture))
            return Frame(previous)
        }
        private fun restore(state: Any?) { (state as? Frame)?.let { if (it.previous == null) scopes.remove() else scopes.set(it.previous) } }
        override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) = restore(state)
        override fun cancelled(state: Any?) = restore(state)
    }
    private fun currentOrUnknown(): ScreenshotCapture? = scopes.get()?.capture ?: if(scopes.get() == null) observations.capture(ScreenshotSnapshot()) else null
    private fun prepare(): List<Hook> {
        val methods = ScreenshotSourceMethods(context, loader)
        return methods.prepare { prepare(methods) }
    }
    private fun prepare(methods: ScreenshotSourceMethods): List<Hook> {
        val hooks = ArrayList<Hook>()
        fun observe(member: Executable, name: String, observer: SystemEventSources.Observer) { hooks += Hook(member, "screenshot.$name", observer) }
        fun exact(type: Class<*>, name: String, params: List<Class<*>>, result: Class<*>): Method {
            val candidate = type.getDeclaredMethod(name, *params.toTypedArray())
            check(candidate.returnType == result) { "screenshot_signature_mismatch：${type.name}#$name" }
            return methods.exact(candidate, "screenshot.$name.${type.simpleName}")
        }
        fun field(type: Class<*>, name: String, expected: Class<*>) = methods.field(type, name, expected)
        fun optionalField(type: Class<*>, name: String, expected: Class<*>) = try { field(type, name, expected) } catch (_: NoSuchFieldException) { null }
        val userIdentifier = UserHandle::class.java.getDeclaredMethod("getIdentifier").apply { check(returnType == intType); isAccessible = true }
        fun owner(value: Any?) = (value as? UserHandle)?.let { userIdentifier.invoke(it) as Int }
        fun snapshot(type: Int?, pkg: String?, display: Int?) = ScreenshotSnapshot(pkg?.takeIf(String::isNotBlank),
            when(type) { 1 -> "FULL"; 2 -> "REGION"; else -> "UNKNOWN" }, display?.takeIf { it >= 0 })

        // One request boundary per version: do not also observe its delegating Message handler.
        val service = requireNotNull(methods.type(prefix + "TakeScreenshotService"))
        val requestNames = listOf("com.android.internal.util.ScreenshotRequest", "com.android.internal.util.ScreenshotHelper\$ScreenshotRequest")
        fun frameworkType(name: String) = try { Class.forName(name, false, loader) } catch (_: ClassNotFoundException) { null }
        val directCandidates = service.declaredMethods.filter { it.name == "handleRequest" && it.returnType == Void.TYPE &&
            it.parameterCount == 3 && it.parameterTypes[0].name in requestNames &&
            Consumer::class.java.isAssignableFrom(it.parameterTypes[1]) &&
            it.parameterTypes[2].name in callbackNames() }
        check(directCandidates.size <= 1) { "screenshot_request_ambiguous" }
        val direct = directCandidates.singleOrNull()
        val requestTypes = direct?.parameterTypes?.get(0)?.let(::listOf) ?: requestNames.mapNotNull(::frameworkType)
        data class RequestReader(val type:Class<*>,val top:Method?,val kind:Method?,val user:Method?,val display:Method?)
        val readers = requestTypes.map { requestType ->
        fun getter(name: String, result: Class<*>): Method? = try { requestType.getDeclaredMethod(name).apply {
            check(returnType == result); isAccessible = true
        } } catch (_: NoSuchMethodException) { null }
        val top = getter("getTopComponent", ComponentName::class.java)
        val requestKind = getter("getType", intType)
        val requestUser = getter("getUserId", intType)
        val requestDisplay = getter("getDisplayId", intType)
            RequestReader(requestType,top,requestKind,requestUser,requestDisplay)
        }
        val requestMethod = direct?.let { methods.exact(it, "screenshot.request") }
            ?: service.declaredMethods.filter { it.name == "handleMessage" && it.returnType == boolType && it.parameterTypes.toList() == listOf(Message::class.java) }.singleOrNull()
                ?.let { methods.exact(it, "screenshot.message") }
            ?: try { methods.method(SystemMethodQuery("screenshot.message.optimized", service.name, "handleMessage", "boolean",
                listOf(listOf("android.os.Message")), listOf("Skipping screenshot because storage is locked!"), nestedClass = true)) }
            catch (_: SystemMethodNotFoundException) { methods.method(SystemMethodQuery("screenshot.message.legacy", service.name, "handleMessage", "void",
                listOf(listOf("android.os.Message")), listOf("Skipping screenshot because storage is locked!"), nestedClass = true)) }
        observe(requestMethod, "request", contextObserver({ _, args ->
            val message = args.firstOrNull() as? Message
            val value = message?.obj ?: args.firstOrNull()
            val reader = readers.singleOrNull { it.type.isInstance(value) }
            val request = value?.takeIf { reader != null }
            val kind = request?.let { reader?.kind?.invoke(it) as? Int } ?: message?.what
            if (kind !in 1..3 || kind == 3 && request == null) null else observations.capture(snapshot(kind,
                request?.let { (reader?.top?.invoke(it) as? ComponentName)?.packageName }, request?.let { reader?.display?.invoke(it) as? Int }),
                request?.let { reader?.user?.invoke(it) as? Int })
        }, requested = requirements.requested))

        // A request-only subscription must not depend on any save/export layout.
        if (!requirements.saved) { prepareLongRequests(methods, hooks); return hooks }
        methods.type(prefix + "GlobalScreenshot")?.let { legacy ->
            prepareLegacy(methods, legacy, hooks)
            return hooks
        }

        // Snapshot source identity before asynchronous dispatch, using only supplied source data.
        val dataType = methods.type(prefix + "ScreenshotData")
        val controller = methods.type(prefix + "ScreenshotController")
        if (dataType != null) {
            val dataTop = field(dataType, "topComponent", ComponentName::class.java)
            val dataKind = field(dataType, "type", intType)
            val dataUser = field(dataType, "userHandle", UserHandle::class.java)
            val display = optionalField(dataType, "displayId", intType)
            fun captureData(data: Any): ScreenshotCapture? = observations.capture(snapshot(dataKind.getInt(data),
                (dataTop.get(data) as? ComponentName)?.packageName, display?.getInt(data)), owner(dataUser.get(data)))
            val handlers = listOf("ScreenshotController", "HeadlessScreenshotHandler", "LegacyScreenshotController", "InteractiveScreenshotHandler")
                .mapNotNull { methods.type(prefix + it) }.filterNot { it.isInterface || Modifier.isAbstract(it.modifiers) }
            check(handlers.isNotEmpty()) { "screenshot_handler_missing" }
            handlers.forEach { handler ->
                val candidates = handler.declaredMethods.filter { m -> m.name == "handleScreenshot" && m.returnType == Void.TYPE && m.parameterCount == 3 &&
                    m.parameterTypes[0] == dataType && Consumer::class.java.isAssignableFrom(m.parameterTypes[1]) && m.parameterTypes[2].name in callbackNames() }
                check(candidates.size == 1) { "截图处理入口不唯一：${handler.name}" }
                observe(methods.exact(candidates.single(), "screenshot.context.${handler.simpleName}"), "context.${handler.simpleName}",
                    contextObserver({ _, args -> args[0]?.let(::captureData) }))
            }
        } else {
            // Android 12/12L/13: saveScreenshot is called for full, partial and supplied bitmaps.
            val base = listOf(Bitmap::class.java, Consumer::class.java, android.graphics.Rect::class.java, requireNotNull(methods.type("android.graphics.Insets")) { "screenshot_insets_contract_missing" })
            val save = requireNotNull(controller).declaredMethods.filter { it.name == "saveScreenshot" && it.returnType == Void.TYPE &&
                it.parameterTypes.toList() in listOf(base + boolType, base + listOf(ComponentName::class.java, boolType)) }.single()
            observe(methods.exact(save, "screenshot.legacy.context"), "legacy.context", contextObserver({ _, args ->
                val inherited = currentOrUnknown()
                val pkgIndex = save.parameterTypes.indexOf(ComponentName::class.java)
                inherited?.copy(snapshot = inherited.snapshot.copy(packageName =
                    if (pkgIndex < 0) inherited.snapshot.packageName else (args[pkgIndex] as? ComponentName)?.packageName))
            }))
        }

        // Old AsyncTask worker: constructor captures the original source; doInBackground restores it.
        methods.type(prefix + "SaveImageInBackgroundTask")?.let { worker ->
            val constructors = worker.declaredConstructors.filter { ctor ->
                val params = ctor.parameterTypes.map { it.name }
                params in workerConstructors(prefix)
            }
            check(constructors.size == 1) { "截图保存工作任务构造器不唯一" }
            observe(methods.constructor(constructors.single(), "screenshot.worker.constructor"), "worker.constructor", object : SystemEventSources.Observer {
                override fun before(receiver: Any?, args: Array<Any?>): Any? = currentOrUnknown()
                override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                    if (error == null && receiver != null && state is ScreenshotCapture) observations.workerCreated(receiver, state)
                }
            })
            val work = worker.declaredMethods.filter { it.name == "doInBackground" && !it.isBridge &&
                it.returnType == java.lang.Void::class.java && it.parameterTypes.toList() in listOf(listOf(Array<java.lang.Void>::class.java), listOf(Array<String>::class.java)) }.single()
                .let { methods.exact(it, "screenshot.worker.run") }
            observe(work, "worker.run", contextObserver({ receiver, _ -> receiver?.let(observations::takeWorker) }))
            val cancelled = exact(worker, "onCancelled", listOf(java.lang.Void::class.java), Void.TYPE)
            observe(cancelled, "worker.cancel", object : SystemEventSources.Observer {
                override fun before(receiver: Any?, args: Array<Any?>): Any? { receiver?.let(observations::takeWorker); return null }
            })
        }

        prepareLongRequests(methods, hooks)
        val scrollPackage = listOf(prefix, prefix + "scroll.").singleOrNull { methods.type(it + "LongScreenshotActivity") != null }
        if (scrollPackage != null) {
            val responseType = Class.forName("android.view.ScrollCaptureResponse", false, loader)
            val responsePackage = try { responseType.getDeclaredMethod("getPackageName").apply { check(returnType == String::class.java); isAccessible = true } } catch (_: NoSuchMethodException) { null }
            val longActivity = requireNotNull(methods.type(scrollPackage + "LongScreenshotActivity"))
            val response = field(longActivity, "mScrollCaptureResponse", responseType)
            val longUser = optionalField(longActivity, "mScreenshotUserHandle", UserHandle::class.java)
            val exportLong = exact(longActivity, "startExport", listOf(requireNotNull(methods.type(longActivity.name + "\$PendingAction"))), Void.TYPE)
            observe(exportLong, "long.context", contextObserver({ receiver, _ ->
                observations.capture(ScreenshotSnapshot(response.get(receiver)?.let { responsePackage?.invoke(it) as? String }, "LONG"), owner(longUser?.get(receiver)))
            }))
        }

        val task = requireNotNull(methods.type(prefix + "ImageExporter\$Task"))
        val result = requireNotNull(methods.type(prefix + "ImageExporter\$Result"))
        val taskId = field(task, "mRequestId", UUID::class.java)
        val uri = field(result, "uri", Uri::class.java)
        val name = field(result, "fileName", String::class.java)
        val timestamp = field(result, "timestamp", longType)
        val published = optionalField(result, "published", boolType)
        val constructors = task.declaredConstructors.filter { it.parameterTypes.map(SystemSourceMethods::typeName) in exportConstructors() }
        check(constructors.isNotEmpty()) { "截图导出构造器未适配" }
        // These exact AOSP overloads delegate to the longest constructor; install that one only.
        val canonical = constructors.filter { it.parameterCount == constructors.maxOf { c -> c.parameterCount } }.single()
        observe(methods.constructor(canonical, "screenshot.export.constructor"), "export.constructor", object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                // ImageExporter also serves other SystemUI features. Only a verified screenshot
                // context may admit an export; an unrelated task must never become a screenshot.
                val capture = scopes.get()?.capture ?: return null
                val bitmap = args[2] as? Bitmap ?: return null
                val userIndex = canonical.parameterTypes.indexOf(UserHandle::class.java)
                val owner = if (userIndex < 0) null else owner(args[userIndex])
                if (owner != null && owner != capture.stamp.user) return null
                return capture.copy(snapshot = capture.snapshot.copy(width = bitmap.width, height = bitmap.height))
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error == null && receiver != null && state is ScreenshotCapture)
                    observations.exportCreated((taskId.get(receiver) as UUID).toString(), state)
            }
        })
        val execute = methods.method(SystemMethodQuery("screenshot.export.complete", task.name, "execute", result.name,
            listOf(emptyList()), listOf("ImageExporter_execute")))
        data class Publication(val id: String, val previous: Publication?, var uri: String? = null)
        val publication = ThreadLocal<Publication>()
        if (published == null) {
            val exporter = requireNotNull(methods.type(prefix + "ImageExporter"))
            val publish = exporter.declaredMethods.filter { it.name in setOf("publishEntry", "-\$\$Nest\$smpublishEntry") &&
                Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                it.parameterTypes.toList() == listOf(android.content.ContentResolver::class.java, Uri::class.java) }.single()
            observe(methods.exact(publish, "screenshot.export.publish"), "export.publish", object : SystemEventSources.Observer {
                override fun before(receiver: Any?, args: Array<Any?>): Any? = publication.get()?.let { it to (args[1] as? Uri)?.toString() }
                override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                    @Suppress("UNCHECKED_CAST") val frame = state as? Pair<Publication, String?> ?: return
                    if (error == null && publication.get() === frame.first) frame.first.uri = frame.second
                }
            })
        }
        fun restore(frame: Publication) { if(frame.previous == null) publication.remove() else publication.set(frame.previous) }
        observe(execute, "export.complete", object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any = Publication((taskId.get(receiver) as UUID).toString(), publication.get()).also(publication::set)
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                val frame = state as? Publication ?: return
                try {
                val saved = if(error != null || result == null) null else ScreenshotSaved((uri.get(result) as? Uri)?.toString(),
                    name.get(result) as? String, timestamp.getLong(result), published?.getBoolean(result) ?: (frame.uri != null && frame.uri == (uri.get(result) as? Uri)?.toString()))
                observations.completed(frame.id, saved)
                } finally { restore(frame) }
            }
            override fun cancelled(state: Any?) { (state as? Publication)?.let { observations.completed(it.id, null); restore(it) } }
        })
        return hooks
    }
    private fun prepareLongRequests(methods: ScreenshotSourceMethods, hooks: MutableList<Hook>) {
        if (!requirements.requested) return
        val scrolls = listOf(prefix, prefix + "scroll.").mapNotNull { methods.type(it + "ScrollCaptureController") }
        if (scrolls.isEmpty()) return // No complete long-capture chain in the supplied Android 10/11 SystemUI.
        val scroll = scrolls.single()
        val responseType = Class.forName("android.view.ScrollCaptureResponse", false, loader)
        val responsePackage = try { responseType.getDeclaredMethod("getPackageName").apply { check(returnType == String::class.java); isAccessible = true } }
            catch (_: NoSuchMethodException) { null } // Pixel Android 12 redfin has no source-package contract.
        fun capture(value: Any?) = value?.takeIf(responseType::isInstance)?.let {
            observations.capture(ScreenshotSnapshot(responsePackage?.invoke(it) as? String, "LONG"))
        }
        val run = scroll.declaredMethods.filter { it.name == "run" && it.parameterTypes.toList() == listOf(responseType) &&
            it.returnType.name == "com.google.common.util.concurrent.ListenableFuture" }.singleOrNull()
        if (run != null) hooks += Hook(methods.exact(run, "screenshot.long.request"), "screenshot.long.request",
            contextObserver({ _, args -> capture(args[0]) }, requested = true))
        else {
            val start = methods.method(SystemMethodQuery("screenshot.long.request.optimized", scroll.name, "attachCompleter", "java.lang.Object",
                listOf(listOf("androidx.concurrent.futures.CallbackToFutureAdapter\$Completer")), listOf("<batch scroll capture>"), nestedClass = true))
            val response = start.declaringClass.declaredFields.filter { it.type == responseType }.single().apply { isAccessible = true }
            hooks += Hook(start, "screenshot.long.request", contextObserver({ receiver, _ -> capture(response.get(receiver)) }, requested = true))
        }
    }

    private fun prepareLegacy(methods: ScreenshotSourceMethods, controller: Class<*>, hooks: MutableList<Hook>) {
        fun observe(member: Executable, id: String, observer: SystemEventSources.Observer) { hooks += Hook(member, "screenshot.$id", observer) }
        val runnable = listOf("java.lang.Runnable", "boolean", "boolean")
        val consumer = listOf("java.util.function.Consumer", "java.lang.Runnable")
        val supplied = listOf("android.graphics.Bitmap", "android.graphics.Rect", "android.graphics.Insets", "int", "int", "android.content.ComponentName", "java.util.function.Consumer", "java.lang.Runnable")
        val entries = controller.declaredMethods.filter { it.returnType == Void.TYPE && (
            it.name in setOf("takeScreenshot", "takeScreenshotPartial") && it.parameterTypes.map { p -> p.name } in setOf(runnable, consumer) ||
            it.name == "handleImageAsScreenshot" && it.parameterTypes.map { p -> p.name } == supplied) }
        check(entries.count { it.name == "takeScreenshot" } == 1 && entries.count { it.name == "takeScreenshotPartial" } == 1) { "legacy_screenshot_context_missing" }
        entries.forEach { method ->
            val finisher = method.parameterTypes.indexOf(Consumer::class.java).takeIf { it >= 0 } ?: 0
            val pkg = method.parameterTypes.indexOf(ComponentName::class.java)
            observe(methods.exact(method, "screenshot.legacy.${method.name}"), "legacy.${method.name}", contextObserver({ _, args ->
                val inherited = currentOrUnknown()
                val capture = inherited?.copy(snapshot = inherited.snapshot.copy(
                    type = when(method.name) { "takeScreenshot" -> "FULL"; "takeScreenshotPartial" -> "REGION"; else -> "UNKNOWN" },
                    packageName = if(pkg < 0) inherited.snapshot.packageName else (args[pkg] as? ComponentName)?.packageName))
                if(capture != null) args[finisher]?.let { observations.workerCreated(it, capture) }
                capture
            }))
        }
        val save = controller.declaredMethods.filter { it.name == "saveScreenshotInWorkerThread" && it.returnType == Void.TYPE &&
            it.parameterTypes.map { p -> p.name } in setOf(listOf("java.lang.Runnable"), listOf("java.util.function.Consumer", prefix + "GlobalScreenshot\$ActionsReadyListener")) }.single()
        observe(methods.exact(save, "screenshot.legacy.save"), "legacy.save", contextObserver({ _, args -> args[0]?.let(observations::takeWorker) }))
        val worker = requireNotNull(methods.type(prefix + "SaveImageInBackgroundTask"))
        val constructors = worker.declaredConstructors.filter { it.parameterTypes.map { p -> p.name } in setOf(
            listOf("android.content.Context", prefix + "SaveImageInBackgroundData", "android.app.NotificationManager"),
            listOf("android.content.Context", prefix + "GlobalScreenshot\$SaveImageInBackgroundData")) }
        val constructor = constructors.single()
        val paramsType = constructor.parameterTypes[1]
        val params = methods.field(worker, "mParams", paramsType)
        val imageTime = methods.field(worker,"mImageTime",longType)
        val fileName = methods.field(worker,"mImageFileName",String::class.java)
        val errorCode = methods.field(paramsType, "errorMsgResId", intType)
        val image = methods.field(paramsType, "image", Bitmap::class.java)
        val imageDataType = methods.type(prefix + "GlobalScreenshot\$SavedImageData")
        val imageData = imageDataType?.let { methods.field(worker, "mImageData", it) }
        val uri = if(imageDataType == null) methods.field(paramsType, "imageUri", Uri::class.java) else methods.field(imageDataType, "uri", Uri::class.java)
        observe(methods.constructor(constructor, "screenshot.legacy.worker.constructor"), "legacy.worker.constructor", object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                val capture = scopes.get()?.capture ?: return null
                val bitmap = image.get(args[1]) as? Bitmap ?: return null
                return capture.copy(snapshot = capture.snapshot.copy(width = bitmap.width, height = bitmap.height))
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if(error == null && receiver != null && state is ScreenshotCapture) observations.workerCreated(receiver, state)
            }
        })
        val run = worker.getDeclaredMethod("doInBackground", Array<java.lang.Void>::class.java).apply { check(returnType == java.lang.Void::class.java && !isBridge) }
        observe(methods.exact(run, "screenshot.legacy.worker.run"), "legacy.worker.run", object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                val capture = receiver?.let(observations::takeWorker) ?: return null
                return UUID.randomUUID().toString().also { observations.exportCreated(it, capture) }
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                val id = state as? String ?: return
                var saved: ScreenshotSaved? = null
                try {
                    if(error == null && errorCode.getInt(params.get(receiver)) == 0) {
                        val target = if(imageData == null) params.get(receiver) else imageData.get(receiver)
                        saved = ScreenshotSaved((uri.get(target) as? Uri)?.toString(), fileName.get(receiver) as? String, imageTime.getLong(receiver), true)
                    }
                } finally { observations.completed(id, saved) }
            }
            override fun cancelled(state: Any?) { (state as? String)?.let { observations.completed(it, null) } }
        })
        val cancel = worker.getDeclaredMethod("onCancelled", java.lang.Void::class.java).apply { check(returnType == Void.TYPE) }
        observe(methods.exact(cancel, "screenshot.legacy.worker.cancel"), "legacy.worker.cancel", object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? { receiver?.let(observations::takeWorker); return null }
        })
    }
    @Synchronized override fun close() {
        observations.close()
        prepared = false
        resources?.close()
        resources = null
        // Every in-flight context restores its own thread-local frame in after/cancelled.
        scopes.remove()
    }
    companion object {
        private fun callbackNames() = setOf("com.android.systemui.screenshot.TakeScreenshotService\$RequestCallback", "com.android.systemui.screenshot.TakeScreenshotService\$RequestCallbackImpl")
        internal fun exportConstructors(): Set<List<String>> {
            val base = listOf("android.content.ContentResolver", "java.util.UUID", "android.graphics.Bitmap", "java.time.ZonedDateTime", "android.graphics.Bitmap\$CompressFormat", "int")
            return setOf(base + "boolean",
                base + listOf("boolean", "android.os.UserHandle", "com.android.systemui.flags.FeatureFlags"),
                base + listOf("boolean", "android.os.UserHandle", "com.android.systemui.flags.FeatureFlags", "java.lang.String"),
                base + listOf("boolean", "android.os.UserHandle", "com.android.systemui.flags.FeatureFlags", "java.lang.String", "boolean"),
                base + listOf("android.os.UserHandle", "java.lang.String"), base + listOf("android.os.UserHandle", "java.lang.String", "boolean"),
                base + listOf("android.os.UserHandle", "java.lang.String", "android.net.Uri"),
                base.take(4) + "java.lang.String" + base.drop(4) + listOf("boolean", "android.os.UserHandle", "com.android.systemui.flags.FeatureFlags"))
        }
        private fun workerConstructors(p: String) = setOf(
            listOf("android.content.Context", p + "ImageExporter", p + "ScreenshotSmartActions", p + "ScreenshotController\$SaveImageInBackgroundData", "java.util.function.Supplier"),
            listOf("android.content.Context", "com.android.systemui.flags.FeatureFlags", p + "ImageExporter", p + "ScreenshotSmartActions", p + "ScreenshotController\$SaveImageInBackgroundData", "java.util.function.Supplier", p + "ScreenshotNotificationSmartActionsProvider"),
            listOf("android.content.Context", "com.android.systemui.flags.FeatureFlags", p + "ImageExporter", p + "ScreenshotSmartActions", p + "ScreenshotController\$SaveImageInBackgroundData", p + "ScreenshotNotificationSmartActionsProvider"))
    }
}
