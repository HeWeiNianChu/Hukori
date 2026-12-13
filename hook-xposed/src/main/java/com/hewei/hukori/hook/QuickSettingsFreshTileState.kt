package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** A source read, followed by the original mapper, without consuming the tile's input flow.
 * Only checked current reads or independently initialized cold sources are admitted here.
 * Shared repository replays and custom-tile binding flows require their own provenance contract.
 */
internal class QuickSettingsFreshTileState(m: SystemBarMembers, private val calls: QuickSettingsForeignCalls,
    private val networkRead: () -> ((Int) -> Any?) = { throw CapabilityUnavailable("系统磁贴网络通道尚未连接") },
    private val sensorRead: () -> ((Int, Int) -> Boolean) = { throw CapabilityUnavailable("系统磁贴隐私通道尚未连接") },
    private val colorRead: () -> ((Int, Boolean) -> Boolean) = { throw CapabilityUnavailable("系统磁贴颜色通道尚未连接") },
    private val mobileRead: () -> ((Int) -> IntArray) = { throw CapabilityUnavailable("系统磁贴电话通道尚未连接") },
    private val subscriptionRead: () -> ((Int) -> Int) = { throw CapabilityUnavailable("系统磁贴订阅通道尚未连接") },
    private val roots: () -> Collection<Any> = { emptyList() },
    private val validateUser: (Int) -> Unit = {},
    private val retain: () -> AutoCloseable = { AutoCloseable {} }) {
    private val adapterName = "com.android.systemui.qs.tiles.base.ui.viewmodel.QSTileViewModelAdapter"
    private val modelName = "com.android.systemui.qs.tiles.base.ui.viewmodel.QSTileViewModelImpl"
    private val configName = "com.android.systemui.qs.tiles.base.shared.model.QSTileConfig"
    private val stateName = "com.android.systemui.qs.tiles.base.shared.model.QSTileState"
    private val mapperName = "com.android.systemui.qs.tiles.base.ui.model.QSTileDataToStateMapper"
    private val flowName = "kotlinx.coroutines.flow.Flow"
    private val userName = "android.os.UserHandle"
    private val modelType = m.type(modelName)
    private val ownerField = m.field(adapterName, "qsTileViewModel")
    private val uiDispatcher = m.field(adapterName, "uiBgDispatcher", "kotlinx.coroutines.CoroutineDispatcher")
    private val background = m.field(modelName, "backgroundDispatcher", "kotlinx.coroutines.CoroutineDispatcher")
    private val provider = m.field(modelName, "tileDataInteractor", "kotlin.jvm.functions.Function0")
    private val mapperProvider = m.field(modelName, "mapper", "kotlin.jvm.functions.Function0")
    private val currentUser = m.method(modelName, "getCurrentTileUser", "int")
    private val getConfig = m.method(modelName, "getConfig", configName)
    private val value = m.method("kotlin.jvm.functions.Function0", "invoke", "java.lang.Object")
    private val userOf = m.method(userName, "of", userName, "int")
    private val map = m.method(mapperName, "map", stateName, configName, "java.lang.Object")
    private val activation = m.optional(stateName, "getActivationState", "$stateName\$ActivationState")
    private val activationField = if (activation == null) m.field(stateName, "activationState", "$stateName\$ActivationState") else null
    private val legacyState = m.method("$stateName\$ActivationState", "getLegacyState", "int")
    private data class Source(val type: Class<*>, val binding: Result<(Any, Any) -> Any?>, val cold: Boolean,
        val dispatcher: Result<Any>? = null, val activationMapper: Result<Class<*>>? = null)
    private val sources = buildList {
        for (suffix in listOf("fontscaling.domain.interactor.FontScalingTileDataInteractor", "notes.domain.interactor.NotesTileDataInteractor")) {
            val type = m.optionalType("com.android.systemui.qs.tiles.impl.$suffix") ?: continue
            add(Source(type, runCatching {
                val original = m.optional(type.name, "tileData", flowName, userName, flowName)
                val selected = original ?: m.method(type.name, "tileData", flowName, userName, "kotlinx.coroutines.flow.ReadonlyStateFlow")
                val initial = m.field("com.android.systemui.qs.tiles.base.domain.model.DataUpdateTrigger\$InitialRequest", "INSTANCE").get(null)
                val mutable = m.optional("kotlinx.coroutines.flow.StateFlowKt", "MutableStateFlow", "kotlinx.coroutines.flow.MutableStateFlow", "java.lang.Object")
                    ?: m.method("kotlinx.coroutines.flow.StateFlowKt", "MutableStateFlow", "kotlinx.coroutines.flow.StateFlowImpl", "java.lang.Object")
                // The optimized sample narrows an otherwise unused trigger to ReadonlyStateFlow.
                val asState = if (original == null) m.optional("kotlinx.coroutines.flow.FlowKt", "asStateFlow", "kotlinx.coroutines.flow.StateFlow", "kotlinx.coroutines.flow.MutableStateFlow") else null
                val readonly = if (original == null && asState == null) m.type("kotlinx.coroutines.flow.ReadonlyStateFlow")
                    .getDeclaredConstructor(m.type("kotlinx.coroutines.flow.MutableStateFlow")).apply { isAccessible = true } else null
                val read: (Any, Any) -> Any? = { source, user ->
                    val trigger = requireNotNull(mutable.call(null, initial))
                    val updates = if (asState != null) asState.call(null, trigger)
                        else if (readonly != null) readonly.newInstance(trigger) else trigger
                    selected.call(source, user, updates)
                }
                read
            }, cold = true))
        }
        // These original repositories derive their model exclusively from a per-user
        // setting. Their WhileSubscribed replay can survive an old subscription, so read
        // the exact same setting now without starting another observer or shared producer.
        for ((suffix, repositoryName, repositoryField, modelSuffix, setting) in listOf(
            listOf("colorcorrection.domain.interactor.ColorCorrectionTileDataInteractor", "ColorCorrectionRepositoryImpl",
                "colorCorrectionRepository", "colorcorrection.domain.model.ColorCorrectionTileModel", "accessibility_display_daltonizer_enabled"),
            listOf("inversion.domain.interactor.ColorInversionTileDataInteractor", "ColorInversionRepositoryImpl",
                "colorInversionRepository", "inversion.domain.model.ColorInversionTileModel", "accessibility_display_inversion_enabled"),
            listOf("onehanded.domain.OneHandedModeTileDataInteractor", "OneHandedModeRepositoryImpl",
                "oneHandedModeRepository", "onehanded.domain.model.OneHandedModeTileModel", "one_handed_mode_enabled"),
        )) {
            val type = m.optionalType("com.android.systemui.qs.tiles.impl.$suffix") ?: continue
            add(Source(type, runCatching {
                val repository = m.field(type.name, repositoryField)
                val repositoryType = m.type("com.android.systemui.accessibility.data.repository.$repositoryName")
                val settings = m.field(repositoryType.name, "secureSettings")
                val proxy = "com.android.systemui.util.settings.UserSettingsProxy"
                val ordinary = m.optional(proxy, "getIntForUser", "int", "java.lang.String", "int", "int")
                val reordered = if (ordinary == null) m.method(proxy, "getIntForUser", "int", "int", "int", "java.lang.String") else null
                val identifier = m.method(userName, "getIdentifier", "int")
                val model = m.type("com.android.systemui.qs.tiles.impl.$modelSuffix")
                val constructor = try { model.getDeclaredConstructor(java.lang.Boolean.TYPE) } catch (_: NoSuchMethodException) { null }
                val empty = if (constructor == null) model.getDeclaredConstructor() else null
                val enabled = if (constructor == null) m.field(model.name, "isEnabled", "boolean") else null
                val read: (Any, Any) -> Any? = { source, user ->
                    val owner = repository.get(source)
                    if (!repositoryType.isInstance(owner)) throw CapabilityUnavailable("磁贴设置来源契约未匹配")
                    val userId = identifier.call(user) as Int
                    if (userId < 0) throw CapabilityUnavailable("磁贴设置用户身份未确定")
                    val target = settings.get(owner)
                    val raw = if (ordinary != null) ordinary.call(target, setting, 0, userId)
                        else reordered!!.call(target, 0, userId, setting)
                    val flag = raw == 1
                    if (constructor != null) constructor.newInstance(flag)
                    else empty!!.newInstance().also { enabled!!.setBoolean(it, flag) }
                }
                read
            }, cold = false))
        }
        val airplane = m.optionalType("com.android.systemui.qs.tiles.impl.airplane.domain.interactor.AirplaneModeTileDataInteractor")
        if (airplane != null) add(Source(airplane, runCatching {
            val repository = m.field(airplane.name, "airplaneModeRepository")
            val settingsFields = listOf("com.android.systemui.statusbar.pipeline.airplane.data.repository.AirplaneModeRepositoryImpl",
                "com.android.systemui.statusbar.pipeline.airplane.data.repository.impl.AirplaneModeRepositoryImpl")
                .mapNotNull { m.optionalType(it)?.let { type -> type to m.field(type.name, "globalSettings") } }
            check(settingsFields.isNotEmpty()) { "Missing original airplane repository" }
            val proxy = "com.android.systemui.util.settings.SettingsProxy"
            val ordinary = m.optional(proxy, "getInt", "int", "java.lang.String", "int")
            val reordered = if (ordinary == null) m.method(proxy, "getInt", "int", "int", "java.lang.String") else null
            val model = booleanModel(m, "com.android.systemui.qs.tiles.impl.airplane.domain.model.AirplaneModeTileModel")
            val read: (Any, Any) -> Any? = { source, _ ->
                val owner = repository.get(source)
                val settings = settingsFields.singleOrNull { it.first.isInstance(owner) }?.second?.get(owner)
                    ?: throw CapabilityUnavailable("飞行模式磁贴来源契约未匹配")
                val flag = if (ordinary != null) ordinary.call(settings, "airplane_mode_on", 0)
                    else reordered!!.call(settings, 0, "airplane_mode_on")
                model(flag == 1)
            }
            read
        }, cold = false))
        val location = m.optionalType("com.android.systemui.qs.tiles.impl.location.domain.interactor.LocationTileDataInteractor")
        if (location != null) add(Source(location, runCatching {
            val controller = m.field(location.name, "locationController")
            val controllerType = m.type("com.android.systemui.statusbar.policy.LocationControllerImpl")
            val context = m.field(controllerType.name, "mContext", "android.content.Context")
            val boot = m.field(controllerType.name, "mBootCompleteCache")
            val ready = m.optional(boot.type.name, "isBootComplete", "boolean")
            val readyField = if (ready == null) m.field("com.android.systemui.BootCompleteCacheImpl", "bootComplete", "java.util.concurrent.atomic.AtomicBoolean") else null
            val service = m.method("android.content.Context", "getSystemService", "java.lang.Object", "java.lang.String")
            val enabled = m.method("android.location.LocationManager", "isLocationEnabledForUser", "boolean", userName)
            val identifier = m.method(userName, "getIdentifier", "int")
            val model = booleanModel(m, "com.android.systemui.qs.tiles.impl.location.domain.model.LocationTileModel")
            val read: (Any, Any) -> Any? = { source, user ->
                val original = controller.get(source)
                if (!controllerType.isInstance(original)) throw CapabilityUnavailable("位置磁贴控制器契约未匹配")
                if ((identifier.call(user) as Int) < 0) throw CapabilityUnavailable("位置磁贴用户身份未确定")
                val cache = boot.get(original)
                val initialized = if (ready != null) ready.call(cache) as Boolean
                    else (readyField!!.get(cache) as java.util.concurrent.atomic.AtomicBoolean).get()
                if (!initialized) throw CapabilityUnavailable("位置服务尚未完成启动")
                val manager = service.call(context.get(original), "location")
                    ?: throw CapabilityUnavailable("位置服务不可用")
                // Same platform read as the original controller, with the captured explicit
                // user instead of its mutable foreground UserTracker at execution time.
                model(enabled.call(manager, user) as Boolean)
            }
            read
        }, cold = false))
        val qr = m.optionalType("com.android.systemui.qs.tiles.impl.qr.domain.interactor.QRCodeScannerTileDataInteractor")
        if (qr != null) add(Source(qr, runCatching {
            val controller = m.field(qr.name, "qrController")
            val controllerType = m.type("com.android.systemui.qrcodescanner.controller.QRCodeScannerController")
            val context = m.field(controllerType.name, "mContext", "android.content.Context")
            val configuration = m.method("android.provider.DeviceConfig", "getString", "java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String")
            val resources = m.method("android.content.Context", "getResources", "android.content.res.Resources")
            val resourceId = m.method("android.content.res.Resources", "getIdentifier", "int", "java.lang.String", "java.lang.String", "java.lang.String")
            val string = m.method("android.content.res.Resources", "getString", "java.lang.String", "int")
            val packages = m.method("android.content.Context", "getPackageManager", "android.content.pm.PackageManager")
            val query = m.method("android.content.pm.PackageManager", "queryIntentActivitiesAsUser", "java.util.List", "android.content.Intent", "int", "int")
            val parse = m.method("android.content.ComponentName", "unflattenFromString", "android.content.ComponentName", "java.lang.String")
            val intent = m.type("android.content.Intent").getDeclaredConstructor()
            val component = m.method("android.content.Intent", "setComponent", "android.content.Intent", "android.content.ComponentName")
            val flags = m.method("android.content.Intent", "addFlags", "android.content.Intent", "int")
            val identifier = m.method(userName, "getIdentifier", "int")
            val modelName = "com.android.systemui.qs.tiles.impl.qr.domain.model.QRCodeScannerTileModel"
            val unavailable = m.field("$modelName\$TemporarilyUnavailable", "INSTANCE").get(null)
            val model = m.type("$modelName\$Available")
            val constructor = try { model.getDeclaredConstructor(m.type("android.content.Intent")) } catch (_: NoSuchMethodException) { null }
            val empty = if (constructor == null) model.getDeclaredConstructor() else null
            val modelIntent = if (constructor == null) m.field(model.name, "intent", "android.content.Intent") else null
            val read: (Any, Any) -> Any? = { source, user ->
                val original = controller.get(source)
                if (!controllerType.isInstance(original)) throw CapabilityUnavailable("二维码磁贴控制器契约未匹配")
                val userId = identifier.call(user) as Int
                if (userId < 0) throw CapabilityUnavailable("二维码磁贴用户身份未确定")
                val originalContext = context.get(original)
                var configured = configuration.call(null, "systemui", "default_qr_code_scanner", "") as String?
                if (configured == "") {
                    val res = resources.call(originalContext)
                    val id = resourceId.call(res, "config_defaultQrCodeComponent", "string", "android") as Int
                    if (id == 0) throw CapabilityUnavailable("默认二维码组件资源契约未匹配")
                    configured = string.call(res, id) as String?
                }
                val target = configured?.let { parse.call(null, it) }
                if (target == null) unavailable else {
                    val request = intent.newInstance()
                    component.call(request, target); flags.call(request, 335544320)
                    val manager = packages.call(originalContext)
                    fun matches(mask: Int) = (query.call(manager, request, mask, userId) as? List<*>
                        ?: throw CapabilityUnavailable("二维码组件查询未返回有效结果")).isNotEmpty()
                    if (!matches(537698816) || !matches(819200)) unavailable
                    else if (constructor != null) constructor.newInstance(request)
                    else empty!!.newInstance().also { modelIntent!!.set(it, request) }
                }
            }
            read
        }, cold = false))
        val modes = m.optionalType("com.android.systemui.qs.tiles.impl.modes.domain.interactor.ModesTileDataInteractor")
        if (modes != null) add(Source(modes, runCatching {
            val binding = QuickSettingsModesTileSource(m, modes)
            val read: (Any, Any) -> Any = binding::flow
            read
        }, cold = true))
        val dnd = m.optionalType("com.android.systemui.qs.tiles.impl.modes.domain.interactor.ModesDndTileDataInteractor")
        if (dnd != null) add(Source(dnd, runCatching { QuickSettingsDndTileSource(m, dnd)::read }, cold = false))
        val screenRecord = m.optionalType("com.android.systemui.qs.tiles.impl.screenrecord.domain.interactor.ScreenRecordTileDataInteractor")
        if (screenRecord != null) add(Source(screenRecord, runCatching {
            val repository = m.field(screenRecord.name, "screenRecordRepository")
            val repositoryType = m.type("com.android.systemui.screenrecord.data.repository.ScreenRecordRepositoryImpl")
            val direct = m.optionalField(repositoryType.name, "recordingController")
            val ux = if (direct == null) m.field(repositoryType.name, "screenRecordUxController") else null
            val uxType = if (ux != null) m.type("com.android.systemui.screenrecord.ScreenRecordLegacyUxControllerImpl") else null
            val uxController = uxType?.let { m.field(it.name, "recordingController") }
            val controllerType = m.type("com.android.systemui.screenrecord.RecordingController")
            val recording = m.optional(controllerType.name, "isRecording", "boolean")
            val starting = m.optional(controllerType.name, "isStarting", "boolean")
            val recordingField = if (recording == null) m.field(controllerType.name, "mIsRecording", "boolean") else null
            val startingField = if (starting == null) m.field(controllerType.name, "mIsStarting", "boolean") else null
            val modelName = "com.android.systemui.screenrecord.data.model.ScreenRecordModel"
            val active = m.field("$modelName\$Recording", "INSTANCE").get(null)
            val inactive = m.field("$modelName\$DoingNothing", "INSTANCE").get(null)
            val pending = m.type("$modelName\$Starting").getDeclaredConstructor(java.lang.Long.TYPE)
            val read: (Any, Any) -> Any? = { source, _ ->
                val owner = repository.get(source)
                if (!repositoryType.isInstance(owner)) throw CapabilityUnavailable("录屏磁贴仓库契约未匹配")
                val original = if (direct != null) direct.get(owner) else {
                    val wrapped = ux!!.get(owner)
                    if (!uxType!!.isInstance(wrapped)) throw CapabilityUnavailable("录屏磁贴控制器适配契约未匹配")
                    uxController!!.get(wrapped)
                }
                if (!controllerType.isInstance(original)) throw CapabilityUnavailable("录屏磁贴控制器契约未匹配")
                synchronized(requireNotNull(original)) {
                    val isRecording = if (recording != null) recording.call(original) as Boolean else recordingField!!.getBoolean(original)
                    val isStarting = if (starting != null) starting.call(original) as Boolean else startingField!!.getBoolean(original)
                    when { isRecording -> active; isStarting -> pending.newInstance(0L); else -> inactive }
                }
            }
            read
        }, cold = false, dispatcher = runCatching { mainDispatcher(m) }))
        val battery = m.optionalType("com.android.systemui.qs.tiles.impl.battery.domain.interactor.BatterySaverTileDataInteractor")
        if (battery != null) add(Source(battery, runCatching {
            val directController = m.optionalField(battery.name, "batteryController")
            val repository = if (directController == null) m.field(battery.name, "batteryRepository") else null
            val repositoryType = if (repository != null) m.type("com.android.systemui.statusbar.pipeline.battery.data.repository.BatteryRepositoryImpl") else null
            val repositoryController = repositoryType?.let { m.field(it.name, "controller") }
            val controllerType = m.type("com.android.systemui.statusbar.policy.BatteryControllerImpl")
            val ready = m.field(controllerType.name, "mHasReceivedBattery", "boolean")
            val plugged = m.optional(controllerType.name, "isPluggedIn", "boolean")
            val saving = m.optional(controllerType.name, "isPowerSave", "boolean")
            val pluggedField = if (plugged == null) m.field(controllerType.name, "mPluggedIn", "boolean") else null
            val savingField = if (saving == null) m.field(controllerType.name, "mPowerSave", "boolean") else null
            val model = m.type("com.android.systemui.qs.tiles.impl.battery.domain.model.BatterySaverTileModel\$Standard")
            val constructor = try { model.getDeclaredConstructor(java.lang.Boolean.TYPE, java.lang.Boolean.TYPE) }
                catch (_: NoSuchMethodException) { null }
            val empty = if (constructor == null) model.getDeclaredConstructor() else null
            val modelPlugged = if (constructor == null) m.field(model.name, "isPluggedIn", "boolean") else null
            val modelSaving = if (constructor == null) m.field(model.name, "isPowerSaving", "boolean") else null
            val read: (Any, Any) -> Any? = { source, _ ->
                val original = if (directController != null) directController.get(source) else {
                    val owner = repository!!.get(source)
                    if (!repositoryType!!.isInstance(owner)) throw CapabilityUnavailable("省电磁贴仓库契约未匹配")
                    repositoryController!!.get(owner)
                }
                if (!controllerType.isInstance(original)) throw CapabilityUnavailable("省电磁贴控制器契约未匹配")
                if (!ready.getBoolean(original)) throw CapabilityUnavailable("电池状态尚未完成初始化")
                // Persistent battery broadcasts and demo updates run on SystemUI's main queue.
                val isPlugged = if (plugged != null) plugged.call(original) as Boolean else pluggedField!!.getBoolean(original)
                val isSaving = if (saving != null) saving.call(original) as Boolean else savingField!!.getBoolean(original)
                if (constructor != null) constructor.newInstance(isPlugged, isSaving)
                else empty!!.newInstance().also {
                    modelPlugged!!.setBoolean(it, isPlugged); modelSaving!!.setBoolean(it, isSaving)
                }
            }
            read
        }, cold = false, dispatcher = runCatching { mainDispatcher(m) }))
        val work = m.optionalType("com.android.systemui.qs.tiles.impl.work.domain.interactor.WorkModeTileDataInteractor")
        if (work != null) add(Source(work, runCatching {
            val controller = m.field(work.name, "profileController")
            val controllerType = m.type("com.android.systemui.statusbar.phone.ManagedProfileControllerImpl")
            val manager = m.field(controllerType.name, "mUserManager", "android.os.UserManager")
            val profiles = m.method("android.os.UserManager", "getEnabledProfiles", "java.util.List", "int")
            val infoType = m.type("android.content.pm.UserInfo")
            val managed = m.method(infoType.name, "isManagedProfile", "boolean")
            val quiet = m.method(infoType.name, "isQuietModeEnabled", "boolean")
            val identifier = m.method(userName, "getIdentifier", "int")
            val modelName = "com.android.systemui.qs.tiles.impl.work.domain.model.WorkModeTileModel"
            val missing = m.field("$modelName\$NoActiveProfile", "INSTANCE").get(null)
            val model = booleanModel(m, "$modelName\$HasActiveProfile")
            val read: (Any, Any) -> Any? = { source, user ->
                val original = controller.get(source)
                if (!controllerType.isInstance(original)) throw CapabilityUnavailable("工作资料磁贴控制器契约未匹配")
                val userId = identifier.call(user) as Int
                if (userId < 0) throw CapabilityUnavailable("工作资料磁贴用户身份未确定")
                val snapshot = profiles.call(manager.get(original), userId) as? List<*>
                    ?: throw CapabilityUnavailable("工作资料列表未返回有效快照")
                var hasProfile = false
                var enabled = true
                for (info in snapshot) {
                    if (!infoType.isInstance(info)) throw CapabilityUnavailable("工作资料列表包含未知条目")
                    if (managed.call(info) == true) {
                        hasProfile = true
                        if (quiet.call(info) == true) enabled = false
                    }
                }
                if (hasProfile) model(enabled) else missing
            }
            read
        }, cold = false))
        val alarm = m.optionalType("com.android.systemui.qs.tiles.impl.alarm.domain.interactor.AlarmTileDataInteractor")
        if (alarm != null) add(Source(alarm, runCatching {
            val controller = m.field(alarm.name, "alarmController")
            val controllerType = m.type("com.android.systemui.statusbar.policy.NextAlarmControllerImpl")
            val manager = m.field(controllerType.name, "mAlarmManager", "android.app.AlarmManager")
            val next = m.method("android.app.AlarmManager", "getNextAlarmClock", "android.app.AlarmManager\$AlarmClockInfo", "int")
            val formatUtil = m.field(alarm.name, "dateFormatUtil")
            val context = m.field("com.android.systemui.util.time.DateFormatUtil", "mContext", "android.content.Context")
            val format = m.method("android.text.format.DateFormat", "is24HourFormat", "boolean", "android.content.Context", "int")
            val identifier = m.method(userName, "getIdentifier", "int")
            val modelName = "com.android.systemui.qs.tiles.impl.alarm.domain.model.AlarmTileModel"
            val missing = m.field("$modelName\$NoAlarmSet", "INSTANCE").get(null)
            val model = m.type("$modelName\$NextAlarmSet")
            val constructor = try { model.getDeclaredConstructor(java.lang.Boolean.TYPE, m.type("android.app.AlarmManager\$AlarmClockInfo")) }
                catch (_: NoSuchMethodException) { null }
            val empty = if (constructor == null) model.getDeclaredConstructor() else null
            val formatField = if (constructor == null) m.field(model.name, "is24HourFormat", "boolean") else null
            val infoField = if (constructor == null) m.field(model.name, "alarmClockInfo", "android.app.AlarmManager\$AlarmClockInfo") else null
            val read: (Any, Any) -> Any? = { source, user ->
                val original = controller.get(source)
                if (!controllerType.isInstance(original)) throw CapabilityUnavailable("闹钟磁贴控制器契约未匹配")
                val userId = identifier.call(user) as Int
                if (userId < 0) throw CapabilityUnavailable("闹钟磁贴用户身份未确定")
                // The controller's callback replays mNextAlarm before its queued user update.
                // Read its original manager for the captured user instead of that old replay.
                val info = next.call(manager.get(original), userId)
                if (info == null) missing else {
                    val is24Hour = format.call(null, context.get(formatUtil.get(source)), userId) as Boolean
                    if (constructor != null) constructor.newInstance(is24Hour, info)
                    else empty!!.newInstance().also {
                        formatField!!.setBoolean(it, is24Hour); infoField!!.set(it, info)
                    }
                }
            }
            read
        }, cold = false))
        val saver = m.optionalType("com.android.systemui.qs.tiles.impl.saver.domain.interactor.DataSaverTileDataInteractor")
        if (saver != null) add(Source(saver, runCatching {
            val controller = m.field(saver.name, "dataSaverController")
            val direct = m.optional(controller.type.name, "isDataSaverEnabled", "boolean")
            val manager = if (direct == null) m.field(controller.type.name, "mPolicyManager", "android.net.NetworkPolicyManager") else null
            val restrict = if (direct == null) m.method("android.net.NetworkPolicyManager", "getRestrictBackground", "boolean") else null
            val data = m.type("com.android.systemui.qs.tiles.impl.saver.domain.model.DataSaverTileModel")
            val constructor = try { data.getDeclaredConstructor(java.lang.Boolean.TYPE) } catch (_: NoSuchMethodException) { null }
            val empty = if (constructor == null) data.getDeclaredConstructor() else null
            val enabled = if (constructor == null) m.field(data.name, "isEnabled", "boolean") else null
            val read: (Any, Any) -> Any? = { source, _ ->
                val value = controller.get(source)
                val flag = if (direct != null) direct.call(value) as Boolean else restrict!!.call(manager!!.get(value)) as Boolean
                if (constructor != null) constructor.newInstance(flag)
                else empty!!.newInstance().also { enabled!!.setBoolean(it, flag) }
            }
            read
        }, cold = false))
        val nightLight = m.optionalType("com.android.systemui.qs.tiles.impl.night.domain.interactor.NightDisplayTileDataInteractor")
        if (nightLight != null) add(Source(nightLight, runCatching {
            val repository = m.field(nightLight.name, "nightDisplayRepository", "com.android.systemui.accessibility.data.repository.NightDisplayRepository")
            val original = m.type(repository.type.name)
            val userId = m.method(userName, "getIdentifier", "int")
            val read: (Any, Any) -> Any? = { source, user ->
                val selected = repository.get(source)
                if (!original.isInstance(selected)) throw CapabilityUnavailable("护眼模式磁贴来源契约未匹配")
                val active = colorRead()(userId.call(user) as Int, false)
                if (repository.get(source) !== selected) throw CapabilityUnavailable("护眼模式磁贴来源在读取期间变化")
                // Exact original mapper activation projection; no fabricated mode/time/label fields.
                if (active) 2 else 1
            }
            read
        }, cold = false, activationMapper = runCatching {
            m.type("com.android.systemui.qs.tiles.impl.night.ui.mapper.NightDisplayTileMapper")
        }))
        val reduced = m.optionalType("com.android.systemui.qs.tiles.impl.reducebrightness.domain.interactor.ReduceBrightColorsTileDataInteractor")
        if (reduced != null) add(Source(reduced, runCatching {
            val controller = m.field(reduced.name, "reduceBrightColorsController")
            val original = m.type("com.android.systemui.qs.ReduceBrightColorsControllerImpl")
            val userId = m.method(userName, "getIdentifier", "int")
            val model = booleanModel(m, "com.android.systemui.qs.tiles.impl.reducebrightness.domain.model.ReduceBrightColorsTileModel")
            val read: (Any, Any) -> Any? = { source, user ->
                val selected = controller.get(source)
                if (!original.isInstance(selected)) throw CapabilityUnavailable("额外调暗磁贴来源契约未匹配")
                val active = colorRead()(userId.call(user) as Int, true)
                if (controller.get(source) !== selected) throw CapabilityUnavailable("额外调暗磁贴来源在读取期间变化")
                model(active)
            }
            read
        }, cold = false))
        val privacy = m.optionalType("com.android.systemui.qs.tiles.impl.sensorprivacy.domain.interactor.SensorPrivacyToggleTileDataInteractor")
        if (privacy != null) add(Source(privacy, runCatching {
            val sensorId = m.field(privacy.name, "sensorId", "int")
            val controller = m.field(privacy.name, "privacyController")
            val controllerType = m.type("com.android.systemui.statusbar.policy.IndividualSensorPrivacyControllerImpl")
            val userId = m.method(userName, "getIdentifier", "int")
            val model = booleanModel(m, "com.android.systemui.qs.tiles.impl.sensorprivacy.domain.model.SensorPrivacyToggleTileModel", "isBlocked")
            val read: (Any, Any) -> Any? = { source, user ->
                val id = sensorId.getInt(source)
                val original = controller.get(source)
                if (!controllerType.isInstance(original)) throw CapabilityUnavailable("磁贴传感器控制器契约未匹配")
                val blocked = sensorRead()(userId.call(user) as Int, id)
                if (sensorId.getInt(source) != id || controller.get(source) !== original)
                    throw CapabilityUnavailable("磁贴传感器目标在读取期间变化")
                model(blocked)
            }
            read
        }, cold = false))
        val wifi = m.optionalType("com.android.systemui.qs.tiles.impl.wifi.domain.interactor.WifiTileDataInteractor")
        if (wifi != null) add(Source(wifi, runCatching {
            val reader = QuickSettingsWifiTileSource(m, wifi, networkRead)
            val userId = m.method(userName, "getIdentifier", "int")
            val read: (Any, Any) -> Any? = { source, user -> reader.flow(source, userId.call(user) as Int) }
            read
        }, cold = true, activationMapper = runCatching {
            m.type("com.android.systemui.qs.tiles.impl.wifi.ui.mapper.WifiTileMapper")
        }))
        val networkTypes = listOf(
            "cell.domain.interactor.MobileDataTileDataInteractor" to "cell.ui.mapper.MobileDataTileMapper",
            "internet.domain.interactor.InternetTileDataInteractor" to "internet.ui.mapper.InternetTileMapper",
        ).mapNotNull { (source, mapper) -> m.optionalType("com.android.systemui.qs.tiles.impl.$source")?.let { it to mapper } }
        if (networkTypes.isNotEmpty()) {
            val prepared = runCatching {
                val main = mainDispatcher(m)
                val startup = runCatching { QuickSettingsWifiTrackerStartup(m, calls, main) }
                QuickSettingsNetworkTileSource(m, networkRead, mobileRead, subscriptionRead, roots,
                    { operation -> await(calls.submit(main) { operation() }) }, validateUser, retain,
                    trackerStartup = { startup.getOrElse { throw CapabilityUnavailable("Wi-Fi 初始化事件契约未匹配：${it.message}") } })
            }
            val identifier = m.method(userName, "getIdentifier", "int")
            for ((type, mapper) in networkTypes) add(Source(type, prepared.map { reader ->
                val read: (Any, Any) -> Any? = { source, user -> reader.flow(source, identifier.call(user) as Int) }
                read
            }, cold = true, activationMapper = runCatching { m.type("com.android.systemui.qs.tiles.impl.$mapper") }))
        }
        val issue = m.optionalType("com.android.systemui.qs.tiles.impl.irecording.domain.interactor.IssueRecordingDataInteractor")
        if (issue != null) add(Source(issue, runCatching {
            val stateType = m.type("com.android.systemui.recordissue.IssueRecordingState")
            val state = m.field(issue.name, "state", stateType.name)
            val recording = m.optional(stateType.name, "isRecording", "boolean")
            val recordingField = if (recording == null) m.field(stateType.name, "isRecording", "boolean") else null
            val model = booleanModel(m, "com.android.systemui.qs.tiles.impl.irecording.data.model.IssueRecordingModel", "isRecording")
            val read: (Any, Any) -> Any? = { source, _ ->
                val original = state.get(source)
                if (!stateType.isInstance(original)) throw CapabilityUnavailable("问题录制磁贴状态来源契约未匹配")
                // Match the original onStart scalar read. False at process initialization is
                // intentional; a persisted Global flag can belong to a crashed trace session.
                // This is the tile's process-local state, not a trace-service completion barrier.
                model(if (recording != null) recording.call(original) as Boolean else recordingField!!.getBoolean(original))
            }
            read
        }, cold = false))
        val rotation = m.optionalType("com.android.systemui.qs.tiles.impl.rotation.domain.interactor.RotationLockTileDataInteractor")
        if (rotation != null) add(Source(rotation, runCatching {
            val controller = m.field(rotation.name, "rotationLockController")
            val controllerType = m.type("com.android.systemui.statusbar.policy.RotationLockControllerImpl")
            val policy = m.field(controllerType.name, "mRotationPolicy")
            val contexts = listOf("com.android.systemui.util.wrapper.RotationPolicyWrapperImpl",
                "com.android.systemui.rotation.impl.RotationPolicyWrapperImpl").mapNotNull { name ->
                m.optionalType(name)?.let { it to m.field(name, "context", "android.content.Context") }
            }
            check(contexts.isNotEmpty()) { "Missing original rotation policy context" }
            val resolver = m.method("android.content.Context", "getContentResolver", "android.content.ContentResolver")
            val current = m.method("android.provider.Settings\$System", "getIntForUser", "int",
                "android.content.ContentResolver", "java.lang.String", "int", "int")
            val identifier = m.method(userName, "getIdentifier", "int")
            val read: (Any, Any) -> Any? = { source, user ->
                val userId = identifier.call(user) as Int
                if (userId < 0) throw CapabilityUnavailable("旋转磁贴用户身份未确定")
                val original = controller.get(source)
                if (!controllerType.isInstance(original)) throw CapabilityUnavailable("旋转磁贴控制器契约未匹配")
                val originalPolicy = policy.get(original)
                val context = contexts.singleOrNull { it.first.isInstance(originalPolicy) }?.second?.get(originalPolicy)
                    ?: throw CapabilityUnavailable("旋转磁贴策略来源契约未匹配")
                // RotationPolicy reads this exact setting/default. Bind USER_CURRENT to the
                // captured user; camera/posture state only changes the original mapper's labels.
                val locked = current.call(null, resolver.call(context), "accelerometer_rotation", 0, userId) == 0
                if (locked) 1 else 2
            }
            read
        }, cold = false, activationMapper = runCatching {
            m.type("com.android.systemui.qs.tiles.impl.rotation.ui.mapper.RotationLockTileMapper")
        }))
        val night = m.optionalType("com.android.systemui.qs.tiles.impl.uimodenight.domain.interactor.UiModeNightTileDataInteractor")
        if (night != null) add(Source(night, runCatching {
            val context = m.field(night.name, "context", "android.content.Context")
            val resources = m.method("android.content.Context", "getResources", "android.content.res.Resources")
            val config = m.method("android.content.res.Resources", "getConfiguration", "android.content.res.Configuration")
            val uiMode = m.field("android.content.res.Configuration", "uiMode", "int")
            val controller = m.field(night.name, "batteryController")
            val controllerType = m.type("com.android.systemui.statusbar.policy.BatteryControllerImpl")
            val ready = m.field(controllerType.name, "mHasReceivedBattery", "boolean")
            val saving = m.optional(controllerType.name, "isPowerSave", "boolean")
            val savingField = if (saving == null) m.field(controllerType.name, "mPowerSave", "boolean") else null
            val read: (Any, Any) -> Any? = { source, _ ->
                val original = controller.get(source)
                if (!controllerType.isInstance(original)) throw CapabilityUnavailable("夜间模式磁贴电池来源契约未匹配")
                if (!ready.getBoolean(original)) throw CapabilityUnavailable("电池状态尚未完成初始化")
                val currentConfig = config.call(resources.call(context.get(source)))
                    ?: throw CapabilityUnavailable("夜间模式磁贴未返回当前显示配置")
                val isNight = uiMode.getInt(currentConfig) and 0x30 == 0x20
                val isSaving = if (saving != null) saving.call(original) as Boolean else savingField!!.getBoolean(original)
                // The checked original mapper's activation branch uses only these two facts.
                // Keep its display-scoped applied configuration; do not invent unused model data.
                if (isSaving) 0 else if (isNight) 2 else 1
            }
            read
        }, cold = false, dispatcher = runCatching { mainDispatcher(m) }, activationMapper = runCatching {
            m.type("com.android.systemui.qs.tiles.impl.uimodenight.ui.mapper.UiModeNightTileMapper")
        }))
        val hearing = m.optionalType("com.android.systemui.qs.tiles.impl.hearingdevices.domain.interactor.HearingDevicesTileDataInteractor")
        if (hearing != null) add(Source(hearing, runCatching {
            val modelName = "com.android.systemui.qs.tiles.impl.hearingdevices.domain.model.HearingDevicesTileModel"
            val original = m.optional(hearing.name, "getModel", modelName)
            val read: (Any, Any) -> Any?
            if (original != null) {
                read = { source, _ -> original.call(source) }
            } else {
                // R8 inlines getModel into the callbacks. Preserve the same checker, context,
                // active/paired order and original mapper; tileData does not use its user arg.
                val checkerName = "com.android.systemui.accessibility.hearingaid.HearingDevicesChecker"
                val checker = m.field(hearing.name, "hearingDevicesChecker", checkerName)
                val checkerType = m.type(checkerName)
                val active = m.method(checkerName, "isAnyActiveHearingDevice", "boolean")
                val paired = m.method(checkerName, "isAnyPairedHearingDevice", "boolean")
                val model = m.type(modelName)
                val constructor = model.getDeclaredConstructor()
                val activeField = m.field(modelName, "isAnyActiveHearingDevice", "boolean")
                val pairedField = m.field(modelName, "isAnyPairedHearingDevice", "boolean")
                read = { source, _ ->
                    val owner = checker.get(source)
                    if (!checkerType.isInstance(owner)) throw CapabilityUnavailable("助听设备磁贴来源契约未匹配")
                    val isActive = active.call(owner) as Boolean
                    val isPaired = paired.call(owner) as Boolean
                    constructor.newInstance().also {
                        activeField.setBoolean(it, isActive); pairedField.setBoolean(it, isPaired)
                    }
                }
            }
            read
        }, cold = false))
        val flash = m.optionalType("com.android.systemui.qs.tiles.impl.flashlight.domain.interactor.FlashlightTileDataInteractor")
        if (flash != null) add(Source(flash, runCatching {
            val controller = m.field(flash.name, "flashlightController")
            val impl = "com.android.systemui.statusbar.policy.FlashlightControllerImpl"
            val controllerType = m.type(impl)
            val available = m.method(impl, "isAvailable", "boolean")
            val enabled = m.method(impl, "isEnabled", "boolean")
            val camera = m.field(impl, "mCameraId")
            val oldModel = m.optionalType("com.android.systemui.qs.tiles.impl.flashlight.domain.model.FlashlightTileModel\$FlashlightAvailable")
            val model = oldModel ?: m.type("com.android.systemui.flashlight.shared.model.FlashlightModel\$Available\$Binary")
            val constructor = model.getDeclaredConstructor(java.lang.Boolean.TYPE)
            val unavailableName = if (oldModel != null) "com.android.systemui.qs.tiles.impl.flashlight.domain.model.FlashlightTileModel\$FlashlightTemporarilyUnavailable"
                else "com.android.systemui.flashlight.shared.model.FlashlightModel\$Unavailable\$Temporarily\$CameraInUse"
            val unavailable = m.field(unavailableName, "INSTANCE").get(null)
            val read: (Any, Any) -> Any? = { source, _ ->
                val value = controller.get(source)
                if (!controllerType.isInstance(value)) throw CapabilityUnavailable("手电筒控制器契约未匹配")
                // The original controller guards its hardware snapshot with this monitor.
                synchronized(requireNotNull(value)) {
                    val id = camera.get(value).let { if (it is java.util.concurrent.atomic.AtomicReference<*>) it.get() else it }
                    if (id == null) throw CapabilityUnavailable("手电筒控制器尚未完成初始化")
                    if (available.call(value) == true) constructor.newInstance(enabled.call(value)) else unavailable
                }
            }
            read
        }, cold = false))
    }

    private fun mainDispatcher(m: SystemBarMembers): Any {
        val getter = m.optional("kotlinx.coroutines.Dispatchers", "getMain", "kotlinx.coroutines.MainCoroutineDispatcher")
        val dispatcher = if (getter != null) getter.call(null)
            else m.field("kotlinx.coroutines.internal.MainDispatcherLoader", "dispatcher").get(null)
        if (!m.type("kotlinx.coroutines.MainCoroutineDispatcher").isInstance(dispatcher))
            throw CapabilityUnavailable("磁贴主线程调度器契约未匹配")
        return requireNotNull(dispatcher)
    }

    private fun booleanModel(m: SystemBarMembers, name: String, field: String = "isEnabled"): (Boolean) -> Any {
        val model = m.type(name)
        val constructor = try { model.getDeclaredConstructor(java.lang.Boolean.TYPE) } catch (_: NoSuchMethodException) { null }
        if (constructor != null) return { value -> constructor.newInstance(value) }
        val empty = model.getDeclaredConstructor()
        val enabled = m.field(name, field, "boolean")
        return { value -> empty.newInstance().also { enabled.setBoolean(it, value) } }
    }

    fun capture(tile: Any, user: Int): Snapshot {
        val owner = ownerField.get(tile)
        if (!modelType.isInstance(owner)) throw CapabilityUnavailable("磁贴当前数据模型契约未匹配")
        val dataProvider = provider.get(owner)
        val stateProvider = mapperProvider.get(owner)
        val config = getConfig.invoke(owner)
        val sourceDispatcher = requireNotNull(background.get(owner))
        val mappingDispatcher = requireNotNull(uiDispatcher.get(tile))
        val userHandle = requireNotNull(userOf.invoke(null, user))
        fun validate() {
            if (ownerField.get(tile) !== owner || provider.get(owner) !== dataProvider ||
                mapperProvider.get(owner) !== stateProvider || getConfig.invoke(owner) !== config ||
                currentUser.invoke(owner) != user)
                throw CapabilityUnavailable("磁贴数据源或用户在读取期间已变化")
        }
        validate()
        return Snapshot(evaluate = {
            // Resolve the scoped provider once on its own dispatcher, never on the main thread.
            val prepared = await(calls.submit(sourceDispatcher) {
                validate()
                val source = value.call(dataProvider) ?: throw CapabilityUnavailable("磁贴数据源未返回实例")
                val selected = sources.singleOrNull { it.type === source.javaClass }
                    ?: throw CapabilityUnavailable("磁贴状态源的新鲜度契约尚未匹配：${source.javaClass.name}")
                selected to source
            }) as Pair<*, *>
            val selected = prepared.first as Source
            val source = requireNotNull(prepared.second)
            val binding = selected.binding.getOrElse {
                throw CapabilityUnavailable("磁贴数据方法契约未匹配：${source.javaClass.name} / ${it.message}")
            }
            val readDispatcher = selected.dispatcher?.getOrElse {
                throw CapabilityUnavailable("磁贴状态读取线程契约未匹配：${it.message}")
            } ?: sourceDispatcher
            val read = if (selected.cold) calls.first(readDispatcher) {
                validate(); requireNotNull(binding(source, userHandle))
            } else calls.submit(readDispatcher) { validate(); binding(source, userHandle) }
            val data = await(read) ?: throw CapabilityUnavailable("磁贴数据源未返回状态")
            validate()
            val mapping = calls.submit(mappingDispatcher) {
                validate()
                val selectedMapper = value.call(stateProvider)
                    ?: throw CapabilityUnavailable("磁贴状态映射未返回实例")
                val projectedMapper = selected.activationMapper?.getOrElse {
                    throw CapabilityUnavailable("磁贴激活状态映射契约未匹配：${it.message}")
                }
                val result = if (projectedMapper != null) {
                    if (selectedMapper.javaClass !== projectedMapper)
                        throw CapabilityUnavailable("磁贴激活状态使用了不同映射器")
                    data as Int
                } else {
                    val mapped = map.call(selectedMapper, config, data)
                        ?: throw CapabilityUnavailable("磁贴未返回映射状态")
                    val active = if (activation != null) activation.call(mapped) else activationField!!.get(mapped)
                    if (active == null) throw CapabilityUnavailable("磁贴未返回激活状态")
                    legacyState.call(active) as Int
                }
                if (result !in 0..2) throw CapabilityUnavailable("磁贴状态未知：$result")
                result
            }
            (await(mapping) as Int).also { validate() }
        }, validate = ::validate)
    }
    private fun await(call: QuickSettingsForeignCalls.Call): Any? = try {
        call.result.get(5, TimeUnit.SECONDS)
    } catch (error: ExecutionException) { throw (error.cause ?: error) }
    finally { call.cancel() }
    class Snapshot(val evaluate: () -> Int, val validate: () -> Unit)
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (error: InvocationTargetException) { throw error.targetException }
