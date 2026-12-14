package com.hewei.hukori.hook

import android.content.Context
import com.hewei.hukori.ipc.IHukoriSystemBarHost
import java.util.concurrent.atomic.AtomicLong
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

internal class SystemControlService(private val context: Context, loader: ClassLoader,
    private val floatingReady: (Int, RunToken) -> HukoriFloatingReply.Profile,
    private val install: (Method, String, XposedInterface.Hooker) -> AutoCloseable,
    private val user: () -> Int,
    hidePersistence: NotificationHidePersistence, bootId: String,
    private val mainPanelOverride: (Int) -> Boolean,
    private val screenTime: () -> ScreenEventSources?,
    private val applicationSetPackages: (Collection<String>,Int,Int,() -> Unit) -> List<String>,
    private val currentCommand: (String) -> RuleDefinition?, private val directoryProfiles: SystemDirectoryProfiles,
    private val applicationDirectory: SystemApplicationDirectory,
    private val clipboardHistory: SystemClipboardHistoryService,
    private val inputRuntime: InputRuntime,
    private val clipboardPanel: (SystemControlPlan, RunToken) -> Any?,
    private val clipboardRegex: (SystemControlPlan, List<String>, RunToken) -> Set<Int>) : AutoCloseable {
    @Volatile private var barWindows: SystemBarWindows? = null
    private val barEpoch = AtomicLong()
    private val panelUi: NotificationPanelConnection = NotificationPanelConnection {
        if (!closing.get()) controller.dispatch(ControlDomain.NOTIFICATION_HIDE) { hiding.resume(user()) }
    }
    private val hiding: NotificationHideService = NotificationHideService(context, loader, hidePersistence, bootId, user, panelUi,
        { work -> controller.dispatch(ControlDomain.NOTIFICATION_HIDE, work) }, install)
    private val hideRetirement = AtomicBoolean()
    @Volatile private var hideRetired = false
    private val barUi = SystemBarUiConnection({ state -> barWindows?.uiChanged(state) }, {
        if (!closing.get()) controller.dispatch(ControlDomain.BARS) { barWindows?.reconnect() }
    })
    private val barRetirement = AtomicBoolean()
    @Volatile private var barsRetired = false
    private val audioFocus = java.util.concurrent.ConcurrentHashMap<Int, ApplicationAudioFocus>() // AUDIO_FOCUS lane only.
    private val focusRetirement = AtomicBoolean()
    @Volatile private var focusRetired = false
    private fun clearAudioFocus() {
        var failure: Throwable? = null
        audioFocus.entries.toList().forEach { (id, owner) -> try { owner.close(); audioFocus.remove(id) }
            catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) } }
        failure?.let { throw it }
    }
    private val focusRulesKey = Any()
    fun rulesChanged(ids: List<String>, reload: Boolean) {
        if(ids.isEmpty() && !reload) return
        controller.dispatchTerminal(ControlDomain.AUDIO_FOCUS, focusRulesKey) {
            var failure: Throwable? = null
            audioFocus.values.forEach { owner -> try { owner.rulesChanged() }
                catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) } }
            failure?.let { throw it }
        }
    }
    private val applicationSwitches = ApplicationSwitchSessions(android.os.SystemClock::elapsedRealtime)
    private val access = SystemControlAccess(loader)
    private val methods = SystemSourceMethods(loader)
    private val awake = HukoriKeepAwakeOwner { selected ->
        SystemKeepAwake(access.context(context, selected), access, methods, install) { work ->
            controllerDispatch(work)
        }
    }
    private class ClipboardOwner(val calls: ClipboardCalls, val images: ClipboardImageOwner) : AutoCloseable {
        var inFlight = 0
        var retiring = false
        override fun close() {
            var failure: Throwable? = null
            try { images.close() } catch (error: Throwable) { failure = error }
            try { calls.close() } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
            failure?.let { throw it }
        }
    }
    private val clipboards = HashMap<Int, ClipboardOwner>() // Only the clipboard lane mutates this map.
    private val retiredClipboards = LinkedHashSet<ClipboardOwner>()
    private val clipboardInFlight = java.util.concurrent.atomic.AtomicInteger()
    private val clipboardRetirement = AtomicBoolean()
    @Volatile private var clipboardRetired = false
    private fun retireClipboard(owner: ClipboardOwner) {
        owner.retiring = true
        retiredClipboards.add(owner)
        if (owner.inFlight == 0) { owner.close(); retiredClipboards.remove(owner) }
    }
    private fun clearClipboards() {
        var error: Throwable? = null
        clipboards.entries.toList().forEach { (selected, owner) ->
            try { retireClipboard(owner); clipboards.remove(selected) }
            catch (failure: Throwable) { if (error == null) error = failure else error!!.addSuppressed(failure) }
        }
        retiredClipboards.toList().filter { it.inFlight == 0 }.forEach { owner ->
            try { owner.close(); retiredClipboards.remove(owner) }
            catch (failure: Throwable) { if (error == null) error = failure else error!!.addSuppressed(failure) }
        }
        error?.let { throw it }
    }
    private fun finishClipboardRetirement() {
        if (closing.get() && clipboards.isEmpty() && retiredClipboards.isEmpty() && clipboardInFlight.get() == 0 && !clipboardRetired) {
            clipboardRetired = true
            clipboardLifetime.close()
        }
    }
    // All system-key plans share the actual injected keyboard, including after a cleanup failure.
    private var keys: KeyControls? = null
    private val keyRetirement = AtomicBoolean()
    @Volatile private var keysRetired = false
    private val closing = AtomicBoolean()
    private val retirementQueued = AtomicBoolean()
    @Volatile private var retired = false
    private val controller: SystemControlController = SystemControlController(object : SystemControlBackend {
        override fun awakeSnapshot(user: Int): AwakeSnapshot = awake.snapshot(user)
        override fun bind(domain: ControlDomain, user: Int): SystemControlBinding {
            val selected = user
            if (domain == ControlDomain.CLIPBOARD_HISTORY) return ClipboardHistoryControls(selected, this@SystemControlService.user,
                clipboardHistory, applicationSetPackages, { entry, paste, restore, token -> applyClipboard(selected, entry, paste, restore, token) }, clipboardPanel, clipboardRegex,
                { entry, token -> applyClipboard(selected, entry, false, false, token, onlyIfCurrent = true) })
            if (domain == ControlDomain.NOTIFICATION_HIDE) return object : SystemControlBinding {
                override fun execute(plan: SystemControlPlan, token: RunToken): Any = hiding.update(selected, plan, token)
                override fun read(plan: SystemControlPlan, token: RunToken): Any = error("隐藏规则不是条件")
                override fun matches(plan: SystemControlPlan, value: Any) = error("隐藏规则不是条件")
            }
            if (domain == ControlDomain.PANELS) return object : SystemControlBinding {
                override fun execute(plan: SystemControlPlan, token: RunToken): Any = if (plan.provider == QuickSettingsTiles.CLICK) panelUi.clickTile(selected, plan.text("tileSpec"), token) else panelUi.execute(selected, plan, token)
                override fun read(plan: SystemControlPlan, token: RunToken): Any { token.check(); return if (plan.provider == QuickSettingsTiles.STATE) panelUi.readTile(selected, plan.text("tileSpec")) else panelUi.read(selected) }
                override fun sampleKey(plan: SystemControlPlan): Any = if (plan.provider == QuickSettingsTiles.STATE) "tile" to plan.text("tileSpec") else "notification-panel-state"
                override fun matches(plan: SystemControlPlan, value: Any): Boolean {
                    if (plan.provider == QuickSettingsTiles.STATE) return (value as Int) == when (plan.text("state")) { "UNAVAILABLE" -> 0; "INACTIVE" -> 1; "ACTIVE" -> 2; else -> error("无效磁贴状态") }
                    val sample = value as NotificationPanelState
                    val actual = sample.value(plan.provider) ?: throw CapabilityUnavailable(sample.failure ?: "面板状态不可观察")
                    return actual == NotificationPanels.opened(plan.provider)
                }
            }
            if (domain == ControlDomain.AWAKE) {
                val generation = awake.generation
                return object : SystemControlBinding {
                    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
                        token.check(); check(!closing.get())
                        awake.configure(selected, generation, plan, token)
                        return mapOf("status" to "SUBMITTED")
                    }
                    override fun read(plan: SystemControlPlan, token: RunToken): Any { token.check(); return awakeSnapshot(selected) }
                    override fun matches(plan: SystemControlPlan, value: Any) = (value as AwakeSnapshot).matches(plan)
                    override fun fastSample(plan: SystemControlPlan) = awakeSnapshot(selected)
                    override fun sampleKey(plan: SystemControlPlan) = SystemControls.AWAKE_MATCH
                }
            }
            if (domain == ControlDomain.BARS) {
                val generation = barEpoch.get()
                val windows = barWindows ?: SystemBarWindows(loader, this@SystemControlService.user, barUi, install,
                    { work -> controller.dispatch(ControlDomain.BARS, work) }).also { barWindows = it }
                return object : SystemControlBinding {
                    private val observations = java.util.concurrent.ConcurrentHashMap<Int, AutoCloseable>()
                    override val valid get() = generation == barEpoch.get() && !closing.get() && selected == this@SystemControlService.user()
                    override fun execute(plan: SystemControlPlan, token: RunToken): Any { check(valid); return windows.execute(selected, plan, token) }
                    override fun read(plan: SystemControlPlan, token: RunToken): Any {
                        check(valid); token.check()
                        val display = SystemBars.spec(plan).display()
                        // Keep event observation for this prepared condition's lifetime. A cold
                        // animation can be unknown; subsequent native frames establish its state.
                        observations.computeIfAbsent(display) { windows.observe(selected, it) }
                        return windows.read(selected, display, SystemBars.bar(plan.provider), token)
                    }
                    override fun sampleKey(plan: SystemControlPlan): Any = SystemBars.spec(plan).display() to SystemBars.bar(plan.provider)
                    override fun matches(plan: SystemControlPlan, value: Any): Boolean {
                        check(valid)
                        val sample = value as SystemBarWindows.Sample
                        return (if (SystemBars.bar(plan.provider) == SystemBar.STATUS) sample.status else sample.navigation).matches(SystemBars.mode(plan.provider))
                    }
                    override fun close() {
                        var failure: Throwable? = null
                        observations.entries.toList().forEach { (display, owner) -> try {
                            owner.close(); observations.remove(display, owner)
                        } catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) } }
                        failure?.let { throw it }
                    }
                    // This node borrows the module's persistent controller. Only module/user retirement clears it.
                }
            }
            val scoped = access.context(context, selected)
            return when (domain) {
                ControlDomain.NFC_ADAPTER -> NfcControls(scoped, access)
                ControlDomain.POWER_MENU -> PowerMenuControls(access)
                ControlDomain.PHONE_RINGING -> RingingControls(access)
                ControlDomain.WIRED_AUDIO -> WiredHeadsetControls(access)
                ControlDomain.WIFI_SIGNAL -> WifiSignalControls(scoped, access)
                ControlDomain.VPN_STATE -> VpnStateControls(access, selected)
                ControlDomain.PACKAGE_ENABLEMENT, ControlDomain.PACKAGE_STANDBY, ControlDomain.RECENT_CARDS ->
                    ApplicationControls(scoped, access, selected, applicationSwitches, applicationSetPackages)
                ControlDomain.APP_SERVICES -> ApplicationIntentControls(scoped, selected, access)
                ControlDomain.APP_PROCESS -> ApplicationProcessControls(scoped, access, selected)
                ControlDomain.APP_SUSPEND -> ApplicationSuspensionControls(scoped, access, selected)
                ControlDomain.APP_STATE -> ApplicationServiceStateControls(access, selected)
                ControlDomain.SIM_CONTROL -> ApplicationSimControls(scoped, access, selected)
                ControlDomain.AUDIO_FOCUS -> object : InteractionAction() {
                    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
                        check(!closing.get())
                        val owner = audioFocus.getOrPut(selected) { ApplicationAudioFocus(scoped, selected, { key, work -> controller.dispatchTerminal(ControlDomain.AUDIO_FOCUS, key, work) }, currentCommand) }
                        return owner.execute(plan, token)
                    }
                }
                ControlDomain.APP_CONTROL, ControlDomain.APP_STORAGE, ControlDomain.APP_SWITCH -> ApplicationControls(scoped, access, selected, applicationSwitches, applicationSetPackages)
                ControlDomain.APP_INFO, ControlDomain.APP_INFO_INDEX, ControlDomain.APP_INFO_DETAILS, ControlDomain.APP_INFO_STORAGE -> ApplicationInfoControls(scoped, access, selected, directoryProfiles, applicationDirectory)
                ControlDomain.DELAY -> DelayControls(context, ::after)
                ControlDomain.CLIPBOARD -> {
                    var owner = clipboards[selected]
                    if(owner?.calls?.valid == false) { retireClipboard(owner); clipboards.remove(selected); owner = null }
                    if(owner == null) {
                        val calls = ClipboardCalls(scoped, access, selected)
                        owner = ClipboardOwner(calls, ClipboardImageOwner(scoped, calls) { work -> controller.dispatch(ControlDomain.CLIPBOARD, work) })
                        clipboards[selected] = owner
                    }
                    ClipboardControls(scoped, owner.calls, owner.images, clipboardHistory, selected)
                }
                ControlDomain.LINK -> LinkControls(scoped, selected) { work -> controller.cleanup(ControlDomain.LINK, work) }
                ControlDomain.KEYS -> {
                    val owner = keys ?: KeyControls(context, loader, ::after) { work -> controller.dispatch(ControlDomain.KEYS, work) }.also { keys = it }
                    object : InteractionAction() {
                        override fun execute(plan: SystemControlPlan, token: RunToken): Any = owner.execute(plan, token)
                    }
                }
                ControlDomain.VIBRATION -> VibrationControls(scoped, access)
                ControlDomain.SPEECH -> SpeechControls(scoped, { work -> controller.dispatch(ControlDomain.SPEECH, work) }, ::after)
                ControlDomain.MEDIA -> MediaControls(scoped, access, selected, directoryProfiles)
                ControlDomain.NOTIFICATION_POST -> NotificationPoster(scoped, selected)
                ControlDomain.NOTIFICATIONS, ControlDomain.DND -> {
                    val service = access.service("notification", "android.app.INotificationManager")
                    try { if (domain == ControlDomain.DND) DndControls(service) else NotificationControls(scoped, access, selected, service, floatingReady) }
                    catch (t: Throwable) {
                        try { service.close() } catch (cleanup: Throwable) { t.addSuppressed(cleanup); throw ControlBindingFailure(service, t) }
                        throw t
                    }
                }
                ControlDomain.SMS_QUERY, ControlDomain.SMS_SEND -> SmsControls(scoped, { work -> controllerCleanup(domain, work) }, ::after)
                ControlDomain.BATTERY -> StateConditionBindings.battery(scoped, access)
                ControlDomain.CALL_STATE -> StateConditionBindings.calls(access)
                ControlDomain.IME_STATE -> StateConditionBindings.ime(access, selected)
                ControlDomain.SCREEN_STATE -> object : SystemControlBinding {
                    private val stateHolder = lazy { StateConditionBindings.screen(scoped, access) { mainPanelOverride(selected) } }
                    private val state get() = stateHolder.value
                    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
                        token.check()
                        return (screenTime() ?: throw CapabilityUnavailable("屏幕事件来源尚未就绪")).readTime(plan.text("mode"))
                    }
                    override fun read(plan: SystemControlPlan, token: RunToken): Any {
                        token.check()
                        return if (plan.provider == ScreenTimeControls.MATCH)
                            (screenTime() ?: throw CapabilityUnavailable("屏幕事件来源尚未就绪")).matchesTime(plan.text("seconds").toLong())
                        else state.read(plan, token)
                    }
                    override fun matches(plan: SystemControlPlan, value: Any) = if (plan.provider == ScreenTimeControls.MATCH) value as Boolean else state.matches(plan, value)
                    override fun close() { if(stateHolder.isInitialized()) state.close() }
                }
                ControlDomain.PACKAGE_STATE -> StateConditionBindings.application(scoped, access, selected)
                ControlDomain.APPLICATION_PROCESS, ControlDomain.APPLICATION_ACTIVITY -> ApplicationExecutionControls(scoped,access,selected,domain==ControlDomain.APPLICATION_PROCESS)
                ControlDomain.APPEARANCE -> AppearanceControls(access, selected)
                ControlDomain.ROTATION -> RotationControls(scoped, access)
                ControlDomain.RECENTS -> RecentsControls(access)
                ControlDomain.APP_AUDIO, ControlDomain.PROCESS_STATE -> ApplicationStateControls(scoped, access, selected)
                ControlDomain.BATTERY_PLUGGED -> PluggedControls(scoped, access)
                ControlDomain.WIFI_NETWORK -> WifiNetworkControls(scoped, access, { work -> controller.dispatch(domain, work) }, { work -> controllerCleanup(domain, work) })
                ControlDomain.DATA_SIM -> DefaultDataControls(scoped, access, { work -> controller.dispatch(domain, work) }, { work -> controllerCleanup(domain, work) })
                ControlDomain.DISPLAY -> DisplayControls(scoped, access)
                ControlDomain.AUDIO -> AudioControls(scoped, access)
                ControlDomain.POWER -> PowerControls(scoped, access)
                ControlDomain.SENSOR_PRIVACY, ControlDomain.SENSOR_UID -> SensorControlBinding(SystemSensorAccess(context, loader, domain == ControlDomain.SENSOR_UID), selected) { plan, owner ->
                    val profile = ApplicationProfileKey.parse(plan.text("userId"))
                    if (plan.text("user") != "SPECIFIC" || profile == null) SensorCapabilities.selectedUser(plan, owner)
                    else directoryProfiles.resolve(owner, profile).userId.also { target ->
                        require(target == owner) { "跨资料目录授权不能用于修改或读取其他用户的传感器策略" }
                    }
                }
                ControlDomain.LOCK -> LockControls(scoped, access, selected)
                ControlDomain.AWAKE, ControlDomain.BARS, ControlDomain.NOTIFICATION_HIDE, ControlDomain.PANELS -> error("handled above")
            }
        }
    }, user) { android.util.Log.e("HukoriControls", "Control cleanup/dispatch failed; owner retained", it) }
    // Close/reset run after in-flight awake work on the same lane. Keep it alive until cleanup is real.
    private val lifetime = controller.retainLifetime()
    private val barsLifetime = controller.retainLifetime()
    private val keysLifetime = controller.retainLifetime()
    private val clipboardLifetime = controller.retainLifetime()
    private val focusLifetime = controller.retainLifetime()
    private val hideLifetime = controller.retainLifetime()
    fun savedWifiNetworks(): List<SavedWifiNetwork> {
        val selected = user()
        val result = java.util.concurrent.CompletableFuture<List<SavedWifiNetwork>>()
        controller.dispatch(ControlDomain.WIFI_NETWORK) {
            if(!result.isDone) try {
                check(!closing.get() && selected == user()) { "用户或运行服务已变化" }
                val networks = SavedWifiNetworks.read(access.context(context, selected))
                check(!closing.get() && selected == user()) { "用户或运行服务已变化" }
                result.complete(networks)
            } catch(t: Throwable) { result.completeExceptionally(t) }
        }
        return try { result.get(5, java.util.concurrent.TimeUnit.SECONDS) }
        catch(t: Throwable) { result.cancel(false); throw t }
    }
    fun clipboardRequest(selected: Int, request: GlobalClipboardRequest, token: RunToken): GlobalClipboardReply {
        token.check()
        if (request.operation == "copy") {
            val row = token.awaitCompletion(clipboardHistory.submit(selected) { it.get(request.id) ?: error("clipboard_entry_missing") })
            token.awaitCompletion(applyClipboard(selected, row, false, false, token))
            return clipboardHistory.request(selected, GlobalClipboardRequest(operation = "stats"))
        }
        val reply = clipboardHistory.request(selected, request)
        if (request.operation != "edit" || reply.entries.isEmpty()) return reply
        val saved = reply.entries.single()
        return try {
            val row = token.awaitCompletion(clipboardHistory.submit(selected) { it.get(saved.id) ?: error("clipboard_entry_missing") })
            token.awaitCompletion(applyClipboard(selected, row, false, false, token, onlyIfCurrent = true))
            reply
        } catch (failure: Throwable) {
            // The edit has committed. Return that identity so retry cannot create a duplicate.
            reply.copy(message = "历史已保存，当前系统剪贴板未同步：${failure.message.orEmpty()}")
        }
    }

    fun applyClipboard(selected: Int, entry: GlobalClipboardEntry, paste: Boolean, restore: Boolean,
        token: RunToken, target: InputTargetGuard? = null, copyOnNoFocus: Boolean = false,
        onlyIfCurrent: Boolean = false): java.util.concurrent.CompletableFuture<Any?> {
        val result = java.util.concurrent.CompletableFuture<Any?>()
        try { controller.dispatch(ControlDomain.CLIPBOARD) {
            var retained: ClipboardOwner? = null
            var inFlight = false
            var asynchronous = false
            var completed: Any? = null
            var problem: Throwable? = null
            fun release() {
                if (inFlight) { inFlight = false; clipboardInFlight.decrementAndGet() }
                retained?.let { owner ->
                    retained = null
                    owner.inFlight--
                    if (owner.retiring && owner.inFlight == 0) { owner.close(); retiredClipboards.remove(owner) }
                }
                finishClipboardRetirement()
            }
            try {
                check(!closing.get() && selected == user()); token.check()
                if (onlyIfCurrent && (entry.images.isNotEmpty() || !clipboardHistory.mayBeApplied(selected, entry.id))) {
                    result.complete(mapOf("applied" to false, "pasted" to false))
                    return@dispatch
                }
                // Preserve the existing clipboard in place when only text input is needed.
                // This keeps its original URI grants and concurrent external copies intact.
                val preserveClipboard = !onlyIfCurrent && entry.images.isEmpty() && paste && restore && entry.text.isNotEmpty()
                val active = if (preserveClipboard) null else {
                    var owner = clipboards[selected]
                    if (owner?.calls?.valid == false) { retireClipboard(owner); clipboards.remove(selected); owner = null }
                    if (owner == null) {
                        val scoped = access.context(context, selected)
                        val calls = ClipboardCalls(scoped, access, selected)
                        owner = ClipboardOwner(calls, ClipboardImageOwner(scoped, calls) { work -> controller.dispatch(ControlDomain.CLIPBOARD, work) })
                        clipboards[selected] = owner
                    }
                    owner.also { it.inFlight++; retained = it }
                }
                clipboardInFlight.incrementAndGet(); inFlight = true
                if (onlyIfCurrent) {
                    val expected = clipboardHistory.appliedToken(selected, entry.id)
                    if (expected == null) completed = mapOf("applied" to false, "pasted" to false)
                    else {
                        val clip = clipboardHistory.toClip(entry)
                        val writeId = clipboardHistory.markWrite(selected, clip, entry.id)
                        val replaced = try { clipboardHistory.replaceCurrent(selected, requireNotNull(active).calls, expected, clip, token) }
                        catch (failure: Throwable) { clipboardHistory.forgetWrite(writeId); throw failure }
                        if (!replaced) clipboardHistory.forgetWrite(writeId)
                        completed = mapOf("applied" to replaced, "pasted" to false)
                    }
                } else if (entry.images.isNotEmpty()) {
                    requireNotNull(active).images.writeImages(clipboardHistory.imagePaths(selected, entry), token,
                        { uris, _ -> clipboardHistory.toClip(entry, uris) },
                        { clip -> clipboardHistory.markWrite(selected, clip, entry.id) })
                    completed = mapOf("applied" to true, "pasted" to false, "message" to "已复制图片，可在输入框粘贴")
                } else {
                    var clipboardToken: String? = null
                    if (!preserveClipboard) {
                        val clip = clipboardHistory.toClip(entry)
                        val writeId = clipboardHistory.markWrite(selected, clip, entry.id)
                        // ACTION_PASTE consumes the whole ClipData. Only offer it when
                        // that is exactly the text requested by this input operation.
                        clipboardToken = writeId.takeIf {
                            clip.itemCount == 1 && clip.getItemAt(0).text?.toString() == entry.text &&
                                clip.getItemAt(0).uri == null && clip.getItemAt(0).intent == null
                        }
                        try { requireNotNull(active).calls.write(clip) }
                        catch (failure: Throwable) { clipboardHistory.forgetWrite(writeId); throw failure }
                    }
                    if (!paste || entry.text.isEmpty()) completed = mapOf("applied" to true, "pasted" to false,
                        "message" to "已写入系统剪贴板，可在输入框粘贴")
                    else {
                        val operation = inputRuntime.execute(InputActionSpec(InputActions.TEXT, InputMethod.AUTO,
                            InputTargetSpec(kind = InputTargetKind.FOCUSED, waitMs = 400), text = entry.text, restoreClipboard = false), token, target, preserveClipboard = preserveClipboard, clipboardToken = clipboardToken)
                        asynchronous = true
                        operation.future.whenComplete { _, failure ->
                            // A cancelled result can precede InputSession.awaitRetired(). The
                            // clipboard owner and the original task guard remain alive until both finish.
                            requireNotNull(operation.retirement).whenComplete { _, retiredFailure ->
                                controller.dispatchTerminal(ControlDomain.CLIPBOARD, result) {
                                    var completed: Any? = null
                                    var problem = retiredFailure ?: failure
                                    try {
                                        var cause = problem
                                        while (cause is java.util.concurrent.CompletionException || cause is java.util.concurrent.ExecutionException) {
                                            cause = cause.cause ?: break
                                        }
                                        if (problem == null) completed = mapOf("applied" to true, "pasted" to true)
                                        else if (copyOnNoFocus && !preserveClipboard && cause is InputTargetUnavailable && !token.cancelled && selected == user()) {
                                            completed = mapOf("applied" to true, "pasted" to false,
                                                "message" to "已写入系统剪贴板，可在输入框粘贴")
                                            problem = null
                                        }
                                    } catch (error: Throwable) { problem = error }
                                    finally {
                                        try { release() } catch (cleanup: Throwable) {
                                            if (problem == null) problem = cleanup else problem.addSuppressed(cleanup)
                                        }
                                    }
                                    if (problem == null) result.complete(completed) else result.completeExceptionally(problem)
                                }
                            }
                        }
                    }
                }
            } catch (failure: Throwable) { problem = failure }
            finally {
                if (!asynchronous) {
                    try { release() } catch (cleanup: Throwable) {
                        if (problem == null) problem = cleanup else problem.addSuppressed(cleanup)
                    }
                    if (problem == null) result.complete(completed) else result.completeExceptionally(problem)
                }
            }
        } } catch (failure: Throwable) { result.completeExceptionally(failure) }
        return result
    }
    fun restoreHiddenOnStart() = controller.dispatch(ControlDomain.NOTIFICATION_HIDE) { hiding.resume(user()) }
    fun attachPanels(host: com.hewei.hukori.ipc.IHukoriPanelHost) = panelUi.attach(host)
    fun detachPanels(host: com.hewei.hukori.ipc.IHukoriPanelHost) = panelUi.detach(host)
    private fun <T> hidingCall(block: () -> T): T {
        val answer = java.util.concurrent.CompletableFuture<T>()
        controller.dispatch(ControlDomain.NOTIFICATION_HIDE) {
            try { answer.complete(block()) } catch (t: Throwable) { answer.completeExceptionally(t) }
        }
        return answer.get(15, java.util.concurrent.TimeUnit.SECONDS)
    }
    fun hiddenRules(selected: Int): String = hidingCall { Wire.json.encodeToString(hiding.list(selected)) }
    fun restoreHidden(selected: Int, id: String, all: Boolean): String = hidingCall {
        val result = hiding.restore(selected, id, all, RunToken()) as Map<*, *>
        Wire.json.encodeToString(kotlinx.serialization.json.JsonObject(result.mapKeys { it.key.toString() }.mapValues { (_, value) ->
            when (value) { is Boolean -> kotlinx.serialization.json.JsonPrimitive(value); is Number -> kotlinx.serialization.json.JsonPrimitive(value)
                else -> kotlinx.serialization.json.JsonPrimitive(value.toString()) }
        }))
    }
    private fun controllerCleanup(domain: ControlDomain, work: () -> Unit) = controller.cleanup(domain, work)
    private fun controllerDispatch(work: () -> Unit) = controller.dispatch(ControlDomain.AWAKE, work)
    private fun after(delay: Long, work: () -> Unit) = controller.after(delay, work)
    fun register(handlers: CapabilityHandlers, host: RuntimeHost, notifications: NotificationRuntime? = null) = SystemControlRuntime.register(handlers, host, controller, notifications)
    fun attachBars(host: IHukoriSystemBarHost, uid: Int, pid: Int) = barUi.attach(host, uid, pid)
    fun detachBars(host: IHukoriSystemBarHost) = barUi.detach(host)
    fun isIdle() = clipboardInFlight.get() == 0 && audioFocus.values.all { it.empty } && !focusRetirement.get() && keys?.idle != false && !keyRetirement.get() && !clipboardRetirement.get() && hiding.idle && !hideRetirement.get() && controller.isIdle && awake.idle && barWindows?.idle != false && barUi.idle && !retirementQueued.get() && !barRetirement.get()
    fun reset() {
        barEpoch.incrementAndGet(); barWindows?.invalidate()
        val next = awake.invalidate()
        controller.reset()
        applicationSwitches.clear()
        controller.dispatch(ControlDomain.AUDIO_FOCUS) { clearAudioFocus() }
        controller.dispatch(ControlDomain.CLIPBOARD) { clearClipboards() }
        controller.dispatch(ControlDomain.AWAKE) { awake.clearBefore(next) }
        controller.dispatch(ControlDomain.BARS) { barWindows?.reset() }
        controller.dispatch(ControlDomain.NOTIFICATION_HIDE) { hiding.resume(user()) }
    }
    fun awaitClosed(timeoutMs: Long): Boolean {
        val end = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        fun remaining() = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(maxOf(0L, end - System.nanoTime()))
        // close() queues owner cleanup on the existing domain lanes. These flags become
        // final only after their workers exit; reading them first can falsely reject reload.
        if (!controller.awaitClosed(remaining())) return false
        return focusRetired && keysRetired && clipboardRetired && hideRetired && retired && barsRetired &&
            awake.empty && hiding.awaitClosed(remaining()) && barUi.awaitClosed(remaining())
    }
    override fun close() {
        if (focusRetired && retired && barsRetired && hideRetired && clipboardRetired && keysRetired) return
        closing.set(true)
        barEpoch.incrementAndGet(); barWindows?.invalidate()
        var error: Throwable? = null
        fun record(t: Throwable) { if (error == null) error = t else if (error !== t) error!!.addSuppressed(t) }
        if (!focusRetired && focusRetirement.compareAndSet(false, true)) {
            try { controller.dispatch(ControlDomain.AUDIO_FOCUS) {
                try { clearAudioFocus(); focusRetired = true; focusLifetime.close() }
                finally { focusRetirement.set(false) }
            } } catch(failure: Throwable) { focusRetirement.set(false); record(failure) }
        }
        if (!keysRetired && keyRetirement.compareAndSet(false, true)) {
            try { controller.dispatch(ControlDomain.KEYS) {
                try { keys?.close(); keys = null; keysRetired = true; keysLifetime.close() }
                finally { keyRetirement.set(false) }
            } } catch(failure: Throwable) { keyRetirement.set(false); record(failure) }
        }
        if (!clipboardRetired && clipboardRetirement.compareAndSet(false, true)) {
            try { controller.dispatch(ControlDomain.CLIPBOARD) {
                try { clearClipboards(); finishClipboardRetirement() }
                finally { clipboardRetirement.set(false) }
            } } catch(failure: Throwable) { clipboardRetirement.set(false); record(failure) }
        }
        if (!hideRetired && hideRetirement.compareAndSet(false, true)) {
            try { controller.dispatch(ControlDomain.NOTIFICATION_HIDE) {
                try { hiding.close(); panelUi.close(); hideRetired = true; hideLifetime.close() }
                finally { hideRetirement.set(false) }
            } } catch (failure: Throwable) { hideRetirement.set(false); record(failure) }
        }
        if (!barsRetired && barRetirement.compareAndSet(false, true)) {
            try { controller.dispatch(ControlDomain.BARS) {
                try {
                    var failure: Throwable? = null
                    try { barWindows?.close(); barWindows = null } catch (t: Throwable) { failure = t }
                    try { barUi.close() } catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) }
                    failure?.let { throw it }
                    barsRetired = true; barsLifetime.close()
                }
                finally { barRetirement.set(false) }
            } } catch (failure: Throwable) { barRetirement.set(false); record(failure) }
        }
        if (!retired && retirementQueued.compareAndSet(false, true)) {
            try { controller.dispatch(ControlDomain.AWAKE) {
                try { awake.close(); retired = true; lifetime.close() }
                finally { retirementQueued.set(false) }
            } } catch (failure: Throwable) { retirementQueued.set(false); record(failure) }
        }
        try { controller.close() } catch (failure: Throwable) { record(failure) }
        applicationSwitches.clear()
        error?.let { throw it }
    }
}
