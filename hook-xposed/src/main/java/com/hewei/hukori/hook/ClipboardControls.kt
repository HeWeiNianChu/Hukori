package com.hewei.hukori.hook

import android.app.AppOpsManager
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.util.Base64
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.io.File

/** Cached exact Binder signatures. On pre-user APIs a different user cannot be represented. */
internal class ClipboardCalls(private val context: Context, private val access: SystemControlAccess, private val user: Int) : AutoCloseable {
    private val service = access.service("clipboard", "android.content.IClipboard")
    private val target = HukoriCallTarget(service.api, service.type)
    private val contract = ClipboardMethodContract(target, ClipData::class.java, context.packageName, user, Process.myUid() / 100000)
    private var trust: SystemControlAccess.Service? = null
    private val locked by lazy {
        val candidate = access.service("trust", "android.app.trust.ITrustManager")
        try { ClipboardUserAccess.locked(HukoriCallTarget(candidate.api, candidate.type), user).also { trust = candidate } }
        catch(t: Throwable) { candidate.close(); throw t }
    }
    val valid get() = service.valid && trust?.valid != false
    private val localReceiver by lazy {
        val api = service.api
        if (service.binder !is Binder || api !== service.binder ||
            api.javaClass.name != "com.android.server.clipboard.ClipboardService\$ClipboardImpl")
            throw CapabilityUnavailable("条件剪贴板回写需要本地系统服务")
        val owner = api.javaClass.getDeclaredField("this\$0").apply { isAccessible = true }
        check(owner.type.name == "com.android.server.clipboard.ClipboardService")
        requireNotNull(owner.get(api))
    }
    private val localMonitor by lazy {
        val receiver = localReceiver
        val field = try { receiver.javaClass.getDeclaredField("mLock") }
            catch (_: NoSuchFieldException) { null }
        if (field == null) service.api else {
            check(field.type == Any::class.java)
            requireNotNull(field.apply { isAccessible = true }.get(receiver))
        }
    }
    private val localWrite by lazy {
        // The verified legacy layout already performs its complete Binder call under `this`.
        if (localMonitor === service.api) null
        else ClipboardLocalWrite(localReceiver, service.api, context.packageName, user)
    }
    fun replaceCurrent(access: ClipboardCommitAccess, expectedToken: String, replacement: ClipData?, check: () -> Unit): Boolean {
        val receiver = localReceiver
        access.verifyMonitor(user, receiver, localMonitor)
        // Avoid permission/lockscreen work when an external copy already replaced our token.
        // The comparison inside replace is still required after these checks.
        if (!access.hasToken(user, receiver, expectedToken)) return false
        readable()
        // Resolve and perform the platform's permissions/URI checks before its commit monitor.
        // The modern locked body retains auto-clear and cross-profile propagation.
        val write = localWrite?.prepare(replacement) ?: run {
            val call = if (replacement == null) contract.clear else contract.write
            val legacyWrite: () -> Unit = {
                if (replacement == null) call.invokeWithArguments() else call.invokeWithArguments(replacement)
                Unit
            }
            legacyWrite
        }
        return access.replace(user, receiver, expectedToken) {
            check()
            write()
        }
    }
    fun forUser(selected: Int): Pair<Context, ClipboardCalls> {
        val scoped = access.context(context, selected)
        return scoped to ClipboardCalls(scoped, access, selected)
    }
    fun profiles(): List<Int> {
        val users = requireNotNull(context.getSystemService(UserManager::class.java))
        val ids = HukoriCallTarget(users, UserManager::class.java).required("getProfileIds", IntArray::class.java, Integer.TYPE, java.lang.Boolean.TYPE)
            .invokeWithArguments(user, false) as IntArray
        require(ids.size in 1..32 && user in ids) { "资料用户列表无效" }
        return ids.filter { it != user }
    }
    private fun readable() {
        val users = context.getSystemService(UserManager::class.java)
        if(users?.isUserUnlocked(UserHandle.getUserHandleForUid(user * 100000)) != true || locked.invokeWithArguments() != false) throw CapabilityUnavailable("用户尚未解锁，无法确认剪贴板内容")
        // New clipboard services may silently return null when focus/background access is denied.
        // The runtime is the android package; require its background privilege when that permission
        // exists rather than calling an inaccessible clipboard "empty".
        val permission = "android.permission.READ_CLIPBOARD_IN_BACKGROUND"
        val backgroundGate = try { context.packageManager.getPermissionInfo(permission, 0); true }
            catch(_: PackageManager.NameNotFoundException) { false }
        if(backgroundGate && context.packageManager.checkPermission(permission, context.packageName) != PackageManager.PERMISSION_GRANTED)
            throw CapabilityUnavailable("系统运行时缺少后台剪贴板读取权限")
        @Suppress("DEPRECATION")
        val mode = context.getSystemService(AppOpsManager::class.java)?.checkOpNoThrow("android:read_clipboard", user * 100000 + Process.myUid() % 100000, context.packageName)
        if(mode != AppOpsManager.MODE_ALLOWED) throw CapabilityUnavailable("系统未授予剪贴板读取权限")
    }
    fun read(): ClipData? {
        readable(); val clip = contract.read.invokeWithArguments() as? ClipData; readable()
        return clip
    }
    fun clear() { contract.clear.invokeWithArguments() }
    fun write(clip: ClipData) { contract.write.invokeWithArguments(clip) }
    override fun close() {
        var failure: Throwable? = null
        try { service.close() } catch(t: Throwable) { failure = t }
        try { trust?.close(); trust = null } catch(t: Throwable) { if(failure == null) failure = t else failure.addSuppressed(t) }
        failure?.let { throw it }
    }
}

/** Outlives prepared actions only while an owned image is still on the clipboard. */
internal class ClipboardImageOwner(private val context: Context, private val calls: ClipboardCalls,
    private val dispatch: (() -> Unit) -> Unit) : AutoCloseable {
    private val manager by lazy { context.getSystemService(ClipboardManager::class.java) }
    private val endpoint = Uri.parse("content://com.hewei.hukori.clipboard-images")
    private val owned = LinkedHashSet<String>()
    private var watching = false
    private var registrationFailure: Throwable? = null
    private data class Profile(val context: Context, val calls: ClipboardCalls, var watching: Boolean = false)
    private val profiles = LinkedHashMap<Int, Profile>()
    @Volatile private var closed = false
    private val refreshQueued = java.util.concurrent.atomic.AtomicBoolean()
    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        if(!closed && refreshQueued.compareAndSet(false, true)) try {
            dispatch { refreshQueued.set(false); if(!closed) reconcile() }
        } catch(t: java.util.concurrent.RejectedExecutionException) {
            refreshQueued.set(false)
            android.util.Log.w("HukoriClipboard", "Clipboard cleanup delivery rejected; owned files retained", t)
        }
    }
    private fun normalize(value: String): String {
        val uri = Uri.parse(value)
        // Related profiles carry the provider owner's user in the authority.
        return if(uri.authority?.substringAfter('@') == endpoint.authority)
            uri.buildUpon().authority(endpoint.authority).build().toString() else value
    }
    private fun ours(value: String) = Uri.parse(value).authority == endpoint.authority
    private fun uris(clip: ClipData?): Set<String> {
        if(clip == null) return emptySet()
        require(clip.itemCount <= 64) { "剪贴板条目超过读取上限" }
        return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri?.toString()?.let(::normalize) }.toSet()
    }
    private fun current(): Set<String> {
        val related = calls.profiles()
        for(id in related) if(id !in profiles) {
            val (scoped, access) = calls.forUser(id); profiles[id] = Profile(scoped, access)
        }
        val result = uris(calls.read()).toMutableSet()
        for(id in related) result += uris(profiles.getValue(id).calls.read())
        return result
    }
    fun prepare() {
        check(!closed)
        val current = try { current().filter(::ours) } catch(_: CapabilityUnavailable) { null }
        if(current != null) {
            context.contentResolver.call(endpoint, "collect", null, Bundle().apply { putStringArrayList("keep", ArrayList(current)) })
            owned.addAll(current)
        }
        watch()
    }
    private fun watch() {
        registrationFailure?.let { throw it }
        try {
            if(!watching) { watching = true; manager.addPrimaryClipChangedListener(listener) }
            profiles.values.forEach { if(!it.watching) { it.watching = true; it.context.getSystemService(ClipboardManager::class.java).addPrimaryClipChangedListener(listener) } }
        } catch(t: Throwable) {
            try { stopWatching() } catch(cleanup: Throwable) { t.addSuppressed(cleanup); registrationFailure = t }
            throw t
        }
    }
    private fun stopWatching() {
        var failure: Throwable? = null
        try { if(watching) { manager.removePrimaryClipChangedListener(listener); watching = false } } catch(t: Throwable) { failure = t }
        profiles.entries.toList().forEach { (id, profile) -> try {
            if(profile.watching) { profile.context.getSystemService(ClipboardManager::class.java).removePrimaryClipChangedListener(listener); profile.watching = false }
            profile.calls.close(); profiles.remove(id)
        } catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) } }
        failure?.let { throw it }
    }
    fun write(source: String, label: String, token: RunToken, beforeWrite: (ClipData) -> Unit = {}): String {
        var published = ""
        writeImages(mapOf("image" to source), token, { uris, types ->
            published = uris.getValue("image").toString()
            ClipData(label, arrayOf(types.getValue("image")), ClipData.Item(uris.getValue("image")))
        }, beforeWrite)
        return published
    }
    fun writeImages(sources: Map<String, String>, token: RunToken,
        create: (Map<String, Uri>, Map<String, String>) -> ClipData, beforeWrite: (ClipData) -> Unit) {
        require(sources.size in 1..64)
        prepare()
        val imported = LinkedHashMap<String, Uri>()
        val types = LinkedHashMap<String, String>()
        var submitted = false
        try {
            sources.forEach { (key, source) ->
                token.check()
                val extras = Bundle()
                var descriptor: ParcelFileDescriptor? = null
                try {
                    if (source.startsWith("data:image/")) {
                        require(source.length <= DeviceInteractions.MAX_IMAGE_TEXT && source.substringBefore(',').endsWith(";base64"))
                        extras.putByteArray("data", Base64.decode(source.substringAfter(','), Base64.DEFAULT).also {
                            require(it.size <= DeviceInteractions.MAX_IMAGE_BYTES)
                        })
                    } else {
                        descriptor = if (source.startsWith("content://")) context.contentResolver.openFileDescriptor(Uri.parse(source), "r")
                            else ParcelFileDescriptor.open(File(if (source.startsWith("file://")) requireNotNull(Uri.parse(source).path) else source), ParcelFileDescriptor.MODE_READ_ONLY)
                        extras.putParcelable("fd", requireNotNull(descriptor))
                    }
                    val reply = requireNotNull(context.contentResolver.call(endpoint, "import", null, extras))
                    val uri = requireNotNull(reply.getString("uri"))
                    owned.add(uri); imported[key] = Uri.parse(uri)
                    types[key] = requireNotNull(reply.getString("mimeType"))
                } finally { descriptor?.close() }
            }
            val clip = create(imported, types)
            token.check(); beforeWrite(clip)
            submitted = true
            context.contentResolver.call(endpoint, "publish", imported.values.first().toString(), Bundle().apply { putParcelable("clip", clip) })
            reconcile()
        } catch (failure: Throwable) {
            // Unknown publication must be reconciled against a real clipboard snapshot.
            if (submitted) runCatching { reconcile() }.onFailure(failure::addSuppressed)
            else imported.values.forEach { uri -> runCatching { release(uri.toString()) }.onFailure(failure::addSuppressed) }
            throw failure
        } finally { if (owned.isEmpty()) stopWatching() }
    }
    private fun release(uri: String) { context.contentResolver.call(endpoint, "release", uri, null); owned.remove(uri) }
    fun reconcile() {
        val current = try { current() } catch(_: CapabilityUnavailable) { return }
        watch()
        owned.toList().filterNot { it in current }.forEach(::release)
        if(owned.isEmpty()) stopWatching()
    }
    override fun close() {
        // A clipboard URI must survive a runtime retirement. The next owner reconciles persisted files.
        closed = true
        stopWatching(); owned.clear()
    }
}

internal class ClipboardControls(private val context: Context, private val calls: ClipboardCalls,
    private val images: ClipboardImageOwner, private val history: SystemClipboardHistoryService? = null, private val user: Int = 0) : SystemControlBinding {
    override val valid get() = calls.valid
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        if(plan.provider == DeviceInteractions.READ) return (read(plan, token) as ClipboardSnapshot).asMap()
        token.check()
        if (plan.provider == GlobalClipboardCapabilities.CLEAR) { calls.clear(); return mapOf("status" to "SUBMITTED") }
        return if(plan.text("type") == "IMAGE") {
            val source = plan.content?.let(DeviceInteractions::imageReference) ?: plan.text("image")
            val uri = images.write(source, plan.text("label"), token) { clip ->
                history?.markWrite(user, clip, policy = plan.values["recordHistory"] ?: "FOLLOW_SETTING")
            }
            mapOf("status" to "SUBMITTED", "type" to "IMAGE", "uri" to uri)
        } else {
            val clip = ClipData.newPlainText(plan.text("label"), plan.text("text"))
            history?.markWrite(user, clip, policy = plan.values["recordHistory"] ?: "FOLLOW_SETTING")
            calls.write(clip)
            mapOf("status" to "SUBMITTED", "type" to "TEXT")
        }
    }
    override fun read(plan: SystemControlPlan, token: RunToken): Any {
        token.check(); val clip = calls.read() ?: return ClipboardSnapshot()
        require(clip.itemCount <= 64 && clip.description.mimeTypeCount <= 64) { "剪贴板内容超过读取上限" }
        val mimeTypes = (0 until clip.description.mimeTypeCount).map(clip.description::getMimeType)
        var length = 0
        val items = (0 until clip.itemCount).map { index ->
            token.check(); val item = clip.getItemAt(index)
            val text = item.text?.toString(); val uri = item.uri?.toString(); val intent = item.intent?.toUri(0)
            length += (text?.length ?: 0) + (uri?.length ?: 0) + (intent?.length ?: 0)
            require(length <= DeviceInteractions.MAX_CLIP_TEXT) { "剪贴板内容超过读取上限" }
            val types = if(item.uri != null) {
                val actual = context.contentResolver.getType(item.uri)
                if(actual != null) listOf(actual) else if(clip.itemCount == 1) mimeTypes else emptyList()
            } else if(text != null) listOf("text/plain") else if(intent != null) listOf("text/vnd.android.intent") else emptyList()
            ClipboardItem(text, uri, intent, types)
        }
        token.check(); return ClipboardSnapshot(items, mimeTypes)
    }
    override fun sampleKey(plan: SystemControlPlan): Any = "clipboard-snapshot"
    override fun matches(plan: SystemControlPlan, value: Any) = (value as ClipboardSnapshot).matches(plan)
    // Calls and image owner belong to the module/user; condition preparation only borrows them.
}
