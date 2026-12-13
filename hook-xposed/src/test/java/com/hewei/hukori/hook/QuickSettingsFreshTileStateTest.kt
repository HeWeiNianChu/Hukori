package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real coroutine dispatch with exact-member source/mapper fixtures, not real SystemUI evidence. */
class QuickSettingsFreshTileStateTest {
    private class World(val optimized: Boolean = false) : AutoCloseable {
        val loader = QuickSettingsFixtureLoader()
        private val base = "com.android.systemui.qs.tiles."
        private val modelName = base + "base.ui.viewmodel.QSTileViewModelImpl"
        private val stateName = base + "base.shared.model.QSTileState"
        private val configName = base + "base.shared.model.QSTileConfig"
        private val sourceName = base + "impl.notes.domain.interactor.NotesTileDataInteractor"
        private fun desc(name: String) = "L${name.replace('.', '/')};"
        private val dataThread = java.util.concurrent.atomic.AtomicReference<Thread>()
        private val mappingThread = java.util.concurrent.atomic.AtomicReference<Thread>()
        private val mainThread = java.util.concurrent.atomic.AtomicReference<Thread>()
        private val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "hukori-tile-main-test").also(mainThread::set) }
        private val mainDelegate = mainExecutor.asCoroutineDispatcher()
        val mainDispatches = AtomicInteger()
        private val mainDispatcher = object : kotlinx.coroutines.MainCoroutineDispatcher() {
            override val immediate: kotlinx.coroutines.MainCoroutineDispatcher get() = this
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                mainDispatches.incrementAndGet(); mainDelegate.dispatch(context, block)
            }
        }
        private val dataExecutor = Executors.newSingleThreadExecutor { Thread(it, "hukori-tile-data-test").also(dataThread::set) }
        private val uiExecutor = Executors.newSingleThreadExecutor { Thread(it, "hukori-tile-map-test").also(mappingThread::set) }
        private val dataDispatcher = dataExecutor.asCoroutineDispatcher()
        private val mappingDispatcher = uiExecutor.asCoroutineDispatcher()
        val leases = AtomicInteger()
        val calls = QuickSettingsForeignCalls(SystemBarMembers(loader), {
            leases.incrementAndGet(); AutoCloseable { leases.decrementAndGet() }
        })
        val owner: Any
        val tile: Any
        val source: Any
        val mapped: Any
        val activation: Any
        val mapper: Any
        val reader: QuickSettingsFreshTileState
        val wifi = QuickSettingsWifiFixture(loader)
        val wifiMapper: Any
        val internetSource: Any
        val internetMapper: Any
        val nightLightSource: Any
        val nightLightMapper: Any
        val reducedSource: Any
        var colorRead: (Int, Boolean) -> Boolean = { _, _ -> false }
        val privacySource: Any
        var privacyRead: (Int, Int) -> Boolean = { _, _ -> false }
        val saverSource: Any
        val saverController: Any
        val flashSource: Any
        val flashController: Any
        val airplaneSource: Any
        val locationSource: Any
        val locationBoot: Any
        val qrSource: Any
        var qrConfigured: String? = "scanner/.Activity"
        var qrDefault: String = "fallback/.Activity"
        var qrQuery: (Any, Int, Int) -> List<*>? = { _, _, _ -> listOf(Any()) }
        val screenRecordSource: Any
        val recordingController: Any
        val batterySource: Any
        val batteryController: Any
        val workSource: Any
        var readProfiles: (Int) -> List<*>? = { emptyList<Any>() }
        val issueSource: Any
        val issueState: Any
        var readIssue: () -> Boolean = { false }
        val rotationSource: Any
        val rotationController: Any
        val rotationPolicy: Any
        val rotationResolver: Any
        val rotationMapper: Any
        var readRotation: (Any, String, Int, Int) -> Int = { _, _, fallback, _ -> fallback }
        val nightSource: Any
        val nightConfiguration: Any
        val nightResources: Any
        val nightMapper: Any
        var readNightConfiguration: () -> Any? = { error("night configuration not initialized") }
        val hearingSource: Any
        val hearingChecker: Any
        var readHearing: (String) -> Boolean = { false }
        var originalHearingModel: Any? = null
        val alarmSource: Any
        val alarmInfo: Any
        val alarmContext: Any
        var readAlarm: (Int) -> Any? = { null }
        var readFormat: (Any, Int) -> Boolean = { _, _ -> false }
        var readGlobal: (String, Int) -> Int = { _, fallback -> fallback }
        var readLocation: (Any) -> Boolean = { false }
        val settings: Any
        val settingSources = linkedMapOf<String, Any>()
        var readSetting: (String, Int, Int) -> Int = { _, fallback, _ -> fallback }
        var mapping: (Any?, Any?) -> Any? = { _, _ -> error("mapper not initialized") }
        var sourceCalls = AtomicInteger()
        val sourceProvider: () -> Any
        init {
            if (optimized) {
                loader.define("kotlinx.coroutines.Dispatchers", emptyMap())
                val mainLoader = loader.define("kotlinx.coroutines.internal.MainDispatcherLoader",
                    mapOf("dispatcher" to "Lkotlinx/coroutines/MainCoroutineDispatcher;"), staticFields = setOf("dispatcher"))
                mainLoader.getField("dispatcher").set(null, mainDispatcher)
            } else {
                val dispatchers = loader.define("kotlinx.coroutines.Dispatchers", mapOf("main" to "Lkotlinx/coroutines/MainCoroutineDispatcher;"),
                    methods = mapOf("getMain()Lkotlinx/coroutines/MainCoroutineDispatcher;" to { name ->
                        visitFieldInsn(GETSTATIC, name, "main", "Lkotlinx/coroutines/MainCoroutineDispatcher;"); visitInsn(ARETURN)
                    }), staticFields = setOf("main"), staticMethods = setOf("getMain"))
                dispatchers.getField("main").set(null, mainDispatcher)
            }
            val user = loader.define("android.os.UserHandle", mapOf("identifier" to "I"), mapOf("getIdentifier()I" to "identifier"), methods = mapOf(
                "of(I)Landroid/os/UserHandle;" to { name ->
                    visitTypeInsn(NEW, name); visitInsn(DUP); visitMethodInsn(INVOKESPECIAL, name, "<init>", "()V", false)
                    visitInsn(DUP); visitVarInsn(ILOAD, 0); visitFieldInsn(PUTFIELD, name, "identifier", "I"); visitInsn(ARETURN)
                }))
            loader.define(configName, emptyMap())
            loader.define("$stateName\$ActivationState", mapOf("legacyState" to "I"), mapOf("getLegacyState()I" to "legacyState"))
            loader.define(stateName, mapOf("activationState" to desc("$stateName\$ActivationState")),
                if (optimized) emptyMap() else mapOf("getActivationState()${desc("$stateName\$ActivationState")}" to "activationState"))
            val triggerType = if (optimized) "kotlinx.coroutines.flow.ReadonlyStateFlow" else "kotlinx.coroutines.flow.Flow"
            loader.define(sourceName, mapOf("dataFlow" to "Lkotlinx/coroutines/flow/Flow;"),
                mapOf("tileData(${desc(user.name)}${desc(triggerType)})Lkotlinx/coroutines/flow/Flow;" to "dataFlow"))
            val settingsName = "com.android.systemui.util.settings.UserSettingsProxy"
            val getIntSignature = if (optimized) "getIntForUser(IILjava/lang/String;)I" else "getIntForUser(Ljava/lang/String;II)I"
            loader.define(settingsName, mapOf("read" to "Lkotlin/jvm/functions/Function3;"), methods = mapOf(getIntSignature to { name ->
                visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "read", "Lkotlin/jvm/functions/Function3;")
                visitVarInsn(ALOAD, if (optimized) 3 else 1)
                visitVarInsn(ILOAD, if (optimized) 1 else 2)
                visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                visitVarInsn(ILOAD, if (optimized) 2 else 3)
                visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function3", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                visitTypeInsn(CHECKCAST, "java/lang/Number"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Number", "intValue", "()I", false); visitInsn(IRETURN)
            }))
            settings = instance(settingsName)
            put(settings, "read", { key: String, fallback: Int, id: Int -> readSetting(key, fallback, id) })
            for ((suffix, repository, field, model, key) in listOf(
                listOf("colorcorrection.domain.interactor.ColorCorrectionTileDataInteractor", "ColorCorrectionRepositoryImpl", "colorCorrectionRepository", "colorcorrection.domain.model.ColorCorrectionTileModel", "accessibility_display_daltonizer_enabled"),
                listOf("inversion.domain.interactor.ColorInversionTileDataInteractor", "ColorInversionRepositoryImpl", "colorInversionRepository", "inversion.domain.model.ColorInversionTileModel", "accessibility_display_inversion_enabled"),
                listOf("onehanded.domain.OneHandedModeTileDataInteractor", "OneHandedModeRepositoryImpl", "oneHandedModeRepository", "onehanded.domain.model.OneHandedModeTileModel", "one_handed_mode_enabled"),
            )) {
                val repositoryName = "com.android.systemui.accessibility.data.repository.$repository"
                loader.define(repositoryName, mapOf("secureSettings" to desc(settingsName)))
                loader.define(base + "impl.$suffix", mapOf(field to desc(repositoryName)))
                loader.define(base + "impl.$model", mapOf("isEnabled" to "Z"), methods = if (optimized) emptyMap()
                    else mapOf("<init>(Z)V" to booleanConstructor("isEnabled")))
                val repositoryValue = instance(repositoryName); put(repositoryValue, "secureSettings", settings)
                val dataSource = instance(base + "impl.$suffix"); put(dataSource, field, repositoryValue)
                settingSources[key] = dataSource
            }
            val globalName = "com.android.systemui.util.settings.SettingsProxy"
            val globalSignature = if (optimized) "getInt(ILjava/lang/String;)I" else "getInt(Ljava/lang/String;I)I"
            loader.define(globalName, mapOf("read" to "Lkotlin/jvm/functions/Function2;"), methods = mapOf(globalSignature to { name ->
                visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "read", "Lkotlin/jvm/functions/Function2;")
                visitVarInsn(ALOAD, if (optimized) 2 else 1); visitVarInsn(ILOAD, if (optimized) 1 else 2)
                visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function2", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                visitTypeInsn(CHECKCAST, "java/lang/Number"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Number", "intValue", "()I", false); visitInsn(IRETURN)
            }))
            val global = instance(globalName); put(global, "read", { key: String, fallback: Int -> readGlobal(key, fallback) })
            val airplaneRepositoryName = "com.android.systemui.statusbar.pipeline.airplane.data.repository." +
                (if (optimized) "impl." else "") + "AirplaneModeRepositoryImpl"
            loader.define(airplaneRepositoryName, mapOf("globalSettings" to desc(globalName)))
            val airplaneRepository = instance(airplaneRepositoryName); put(airplaneRepository, "globalSettings", global)
            val airplaneName = base + "impl.airplane.domain.interactor.AirplaneModeTileDataInteractor"
            loader.define(airplaneName, mapOf("airplaneModeRepository" to desc(airplaneRepositoryName)))
            airplaneSource = instance(airplaneName); put(airplaneSource, "airplaneModeRepository", airplaneRepository)
            for (name in listOf("airplane", "location")) loader.define(base + "impl.$name.domain.model." +
                (if (name == "airplane") "AirplaneMode" else "Location") + "TileModel", mapOf("isEnabled" to "Z"),
                methods = if (optimized) emptyMap() else mapOf("<init>(Z)V" to booleanConstructor("isEnabled")))
            val managerName = "android.location.LocationManager"
            loader.define(managerName, mapOf("read" to "Lkotlin/jvm/functions/Function1;"), methods = mapOf(
                "isLocationEnabledForUser(Landroid/os/UserHandle;)Z" to { name ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "read", "Lkotlin/jvm/functions/Function1;")
                    visitVarInsn(ALOAD, 1)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/Boolean"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false); visitInsn(IRETURN)
                }))
            val manager = instance(managerName); put(manager, "read", { handle: Any -> readLocation(handle) })
            val componentName = "android.content.ComponentName"
            val componentType = loader.define(componentName, mapOf("flat" to "Ljava/lang/String;", "parse" to "Lkotlin/jvm/functions/Function1;"),
                methods = mapOf("unflattenFromString(Ljava/lang/String;)Landroid/content/ComponentName;" to { name ->
                    visitFieldInsn(GETSTATIC, name, "parse", "Lkotlin/jvm/functions/Function1;"); visitVarInsn(ALOAD, 0)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, name); visitInsn(ARETURN)
                }), staticFields = setOf("parse"), staticMethods = setOf("unflattenFromString"))
            componentType.getField("parse").set(null, { flat: String ->
                if ('/' in flat) instance(componentName).also { put(it, "flat", flat) } else null
            })
            loader.define("android.content.Intent", mapOf("component" to desc(componentName), "flags" to "I"), methods = mapOf(
                "setComponent(Landroid/content/ComponentName;)Landroid/content/Intent;" to { name ->
                    visitVarInsn(ALOAD, 0); visitVarInsn(ALOAD, 1); visitFieldInsn(PUTFIELD, name, "component", desc(componentName)); visitVarInsn(ALOAD, 0); visitInsn(ARETURN)
                }, "addFlags(I)Landroid/content/Intent;" to { name ->
                    visitVarInsn(ALOAD, 0); visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "flags", "I"); visitVarInsn(ILOAD, 1); visitInsn(IOR)
                    visitFieldInsn(PUTFIELD, name, "flags", "I"); visitVarInsn(ALOAD, 0); visitInsn(ARETURN)
                }))
            val configType = loader.define("android.provider.DeviceConfig", mapOf("read" to "Lkotlin/jvm/functions/Function3;"), methods = mapOf(
                "getString(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;" to { name ->
                    visitFieldInsn(GETSTATIC, name, "read", "Lkotlin/jvm/functions/Function3;"); visitVarInsn(ALOAD, 0); visitVarInsn(ALOAD, 1); visitVarInsn(ALOAD, 2)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function3", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/String"); visitInsn(ARETURN)
                }), staticFields = setOf("read"), staticMethods = setOf("getString"))
            configType.getField("read").set(null, { namespace: String, key: String, fallback: String ->
                assertDataThread(); assertEquals("systemui", namespace); assertEquals("default_qr_code_scanner", key); assertEquals("", fallback); qrConfigured
            })
            val configurationName = "android.content.res.Configuration"
            loader.define(configurationName, mapOf("uiMode" to "I"))
            val resName = "android.content.res.Resources"
            loader.define(resName, mapOf("read" to "Lkotlin/jvm/functions/Function0;", "configRead" to "Lkotlin/jvm/functions/Function0;"), methods = mapOf(
                "getConfiguration()${desc(configurationName)}" to { name ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "configRead", "Lkotlin/jvm/functions/Function0;")
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function0", "invoke", "()Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, configurationName.replace('.', '/')); visitInsn(ARETURN)
                },
                "getIdentifier(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)I" to { _ -> visitInsn(ICONST_1); visitInsn(IRETURN) },
                "getString(I)Ljava/lang/String;" to { name ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "read", "Lkotlin/jvm/functions/Function0;")
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function0", "invoke", "()Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/String"); visitInsn(ARETURN)
                }))
            val qrResources = instance(resName); put(qrResources, "read", { qrDefault })
            val packagesName = "android.content.pm.PackageManager"
            loader.define(packagesName, mapOf("query" to "Lkotlin/jvm/functions/Function3;"), methods = mapOf(
                "queryIntentActivitiesAsUser(Landroid/content/Intent;II)Ljava/util/List;" to { name ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "query", "Lkotlin/jvm/functions/Function3;"); visitVarInsn(ALOAD, 1)
                    visitVarInsn(ILOAD, 2); visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                    visitVarInsn(ILOAD, 3); visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function3", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/util/List"); visitInsn(ARETURN)
                }))
            val qrPackages = instance(packagesName); put(qrPackages, "query", { request: Any, flags: Int, id: Int -> qrQuery(request, flags, id) })
            // Define every Context field type before reflection resolves its field table.
            loader.define("android.content.ContentResolver", emptyMap())
            loader.define("android.content.Context", mapOf("manager" to "Ljava/lang/Object;", "resources" to "Landroid/content/res/Resources;", "packages" to "Landroid/content/pm/PackageManager;", "resolver" to "Landroid/content/ContentResolver;"),
                mapOf("getSystemService(Ljava/lang/String;)Ljava/lang/Object;" to "manager", "getResources()Landroid/content/res/Resources;" to "resources", "getPackageManager()Landroid/content/pm/PackageManager;" to "packages", "getContentResolver()Landroid/content/ContentResolver;" to "resolver"))
            val context = instance("android.content.Context"); put(context, "manager", manager)
            val bootName = "com.android.systemui.BootCompleteCacheImpl"
            loader.define(bootName, if (optimized) mapOf("bootComplete" to "Ljava/util/concurrent/atomic/AtomicBoolean;") else mapOf("ready" to "Z"),
                if (optimized) emptyMap() else mapOf("isBootComplete()Z" to "ready"))
            locationBoot = instance(bootName)
            if (optimized) put(locationBoot, "bootComplete", java.util.concurrent.atomic.AtomicBoolean(true)) else put(locationBoot, "ready", true)
            val locationControllerName = "com.android.systemui.statusbar.policy.LocationControllerImpl"
            loader.define(locationControllerName, mapOf("mContext" to "Landroid/content/Context;", "mBootCompleteCache" to desc(bootName)))
            val locationController = instance(locationControllerName); put(locationController, "mContext", context); put(locationController, "mBootCompleteCache", locationBoot)
            val locationName = base + "impl.location.domain.interactor.LocationTileDataInteractor"
            loader.define(locationName, mapOf("locationController" to desc(locationControllerName)))
            locationSource = instance(locationName); put(locationSource, "locationController", locationController)
            val qrContext = instance("android.content.Context"); put(qrContext, "resources", qrResources); put(qrContext, "packages", qrPackages)
            val qrControllerName = "com.android.systemui.qrcodescanner.controller.QRCodeScannerController"
            loader.define(qrControllerName, mapOf("mContext" to "Landroid/content/Context;"))
            val qrController = instance(qrControllerName); put(qrController, "mContext", qrContext)
            val qrSourceName = base + "impl.qr.domain.interactor.QRCodeScannerTileDataInteractor"
            loader.define(qrSourceName, mapOf("qrController" to desc(qrControllerName)))
            qrSource = instance(qrSourceName); put(qrSource, "qrController", qrController)
            val qrModel = base + "impl.qr.domain.model.QRCodeScannerTileModel"
            val qrUnavailable = loader.define("$qrModel\$TemporarilyUnavailable", mapOf("INSTANCE" to "Ljava/lang/Object;"))
            qrUnavailable.getField("INSTANCE").set(null, qrUnavailable.getConstructor().newInstance())
            loader.define("$qrModel\$Available", mapOf("intent" to "Landroid/content/Intent;"), methods = if (optimized) emptyMap() else
                mapOf("<init>(Landroid/content/Intent;)V" to { name ->
                    visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                    visitVarInsn(ALOAD, 0); visitVarInsn(ALOAD, 1); visitFieldInsn(PUTFIELD, name, "intent", "Landroid/content/Intent;"); visitInsn(RETURN)
                }))
            val recordingName = "com.android.systemui.screenrecord.RecordingController"
            loader.define(recordingName, mapOf("mIsRecording" to "Z", "mIsStarting" to "Z", "read" to "Lkotlin/jvm/functions/Function1;"),
                methods = if (optimized) emptyMap() else listOf("isRecording", "isStarting").associate { method ->
                    val body: MethodVisitor.(String) -> Unit = { name ->
                        visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "read", "Lkotlin/jvm/functions/Function1;"); visitLdcInsn(method)
                        visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                        visitTypeInsn(CHECKCAST, "java/lang/Boolean"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false); visitInsn(IRETURN)
                    }; "$method()Z" to body
                })
            recordingController = instance(recordingName)
            put(recordingController, "read", { method: String ->
                assertSame(mainThread.get(), Thread.currentThread()); assertTrue(Thread.holdsLock(recordingController))
                recordingController.javaClass.getField(if (method == "isRecording") "mIsRecording" else "mIsStarting").getBoolean(recordingController)
            })
            val recordRepositoryName = "com.android.systemui.screenrecord.data.repository.ScreenRecordRepositoryImpl"
            val recordRepository: Any
            if (optimized) {
                val uxName = "com.android.systemui.screenrecord.ScreenRecordLegacyUxControllerImpl"
                loader.define(uxName, mapOf("recordingController" to desc(recordingName)))
                val ux = instance(uxName); put(ux, "recordingController", recordingController)
                loader.define(recordRepositoryName, mapOf("screenRecordUxController" to desc(uxName)))
                recordRepository = instance(recordRepositoryName); put(recordRepository, "screenRecordUxController", ux)
            } else {
                loader.define(recordRepositoryName, mapOf("recordingController" to desc(recordingName)))
                recordRepository = instance(recordRepositoryName); put(recordRepository, "recordingController", recordingController)
            }
            val recordSourceName = base + "impl.screenrecord.domain.interactor.ScreenRecordTileDataInteractor"
            loader.define(recordSourceName, mapOf("screenRecordRepository" to desc(recordRepositoryName)))
            screenRecordSource = instance(recordSourceName); put(screenRecordSource, "screenRecordRepository", recordRepository)
            val recordModel = "com.android.systemui.screenrecord.data.model.ScreenRecordModel"
            for (suffix in listOf("Recording", "DoingNothing")) {
                val singleton = loader.define("$recordModel\$$suffix", mapOf("INSTANCE" to "Ljava/lang/Object;"))
                singleton.getField("INSTANCE").set(null, singleton.getConstructor().newInstance())
            }
            loader.define("$recordModel\$Starting", mapOf("millisUntilStarted" to "J"), methods = mapOf("<init>(J)V" to { name ->
                visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitVarInsn(ALOAD, 0); visitVarInsn(LLOAD, 1); visitFieldInsn(PUTFIELD, name, "millisUntilStarted", "J"); visitInsn(RETURN)
            }))
            val batteryControllerName = "com.android.systemui.statusbar.policy.BatteryControllerImpl"
            loader.define(batteryControllerName, mapOf("mHasReceivedBattery" to "Z", "mPluggedIn" to "Z", "mPowerSave" to "Z",
                "read" to "Lkotlin/jvm/functions/Function1;"), methods = if (optimized) emptyMap() else
                listOf("isPluggedIn", "isPowerSave").associate { method ->
                    val body: MethodVisitor.(String) -> Unit = { name ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "read", "Lkotlin/jvm/functions/Function1;")
                    visitLdcInsn(method)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/Boolean"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false); visitInsn(IRETURN)
                    }; "$method()Z" to body
                })
            batteryController = instance(batteryControllerName)
            put(batteryController, "mHasReceivedBattery", true)
            put(batteryController, "read", { method: String ->
                assertSame(mainThread.get(), Thread.currentThread())
                batteryController.javaClass.getField(if (method == "isPluggedIn") "mPluggedIn" else "mPowerSave").getBoolean(batteryController)
            })
            val batteryName = base + "impl.battery.domain.interactor.BatterySaverTileDataInteractor"
            if (optimized) {
                val repositoryName = "com.android.systemui.statusbar.pipeline.battery.data.repository.BatteryRepositoryImpl"
                loader.define(repositoryName, mapOf("controller" to desc(batteryControllerName)))
                val batteryRepository = instance(repositoryName); put(batteryRepository, "controller", batteryController)
                loader.define(batteryName, mapOf("batteryRepository" to desc(repositoryName)))
                batterySource = instance(batteryName); put(batterySource, "batteryRepository", batteryRepository)
            } else {
                loader.define(batteryName, mapOf("batteryController" to desc(batteryControllerName)))
                batterySource = instance(batteryName); put(batterySource, "batteryController", batteryController)
            }
            loader.define(base + "impl.battery.domain.model.BatterySaverTileModel\$Standard", mapOf("isPluggedIn" to "Z", "isPowerSaving" to "Z"),
                methods = if (optimized) emptyMap() else mapOf("<init>(ZZ)V" to { name ->
                    visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                    visitVarInsn(ALOAD, 0); visitVarInsn(ILOAD, 1); visitFieldInsn(PUTFIELD, name, "isPluggedIn", "Z")
                    visitVarInsn(ALOAD, 0); visitVarInsn(ILOAD, 2); visitFieldInsn(PUTFIELD, name, "isPowerSaving", "Z"); visitInsn(RETURN)
                }))
            val userInfoName = "android.content.pm.UserInfo"
            loader.define(userInfoName, mapOf("managed" to "Z", "quiet" to "Z"),
                mapOf("isManagedProfile()Z" to "managed", "isQuietModeEnabled()Z" to "quiet"))
            val userManagerName = "android.os.UserManager"
            loader.define(userManagerName, mapOf("read" to "Lkotlin/jvm/functions/Function1;"), methods = mapOf(
                "getEnabledProfiles(I)Ljava/util/List;" to { name ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "read", "Lkotlin/jvm/functions/Function1;")
                    visitVarInsn(ILOAD, 1); visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/util/List"); visitInsn(ARETURN)
                }))
            val userManager = instance(userManagerName); put(userManager, "read", { id: Int -> readProfiles(id) })
            val profileControllerName = "com.android.systemui.statusbar.phone.ManagedProfileControllerImpl"
            loader.define(profileControllerName, mapOf("mUserManager" to desc(userManagerName)))
            val profileController = instance(profileControllerName); put(profileController, "mUserManager", userManager)
            val workName = base + "impl.work.domain.interactor.WorkModeTileDataInteractor"
            loader.define(workName, mapOf("profileController" to desc(profileControllerName)))
            workSource = instance(workName); put(workSource, "profileController", profileController)
            val workModel = base + "impl.work.domain.model.WorkModeTileModel"
            val missingProfile = loader.define("$workModel\$NoActiveProfile", mapOf("INSTANCE" to "Ljava/lang/Object;"))
            missingProfile.getField("INSTANCE").set(null, missingProfile.getConstructor().newInstance())
            loader.define("$workModel\$HasActiveProfile", mapOf("isEnabled" to "Z"), methods = if (optimized) emptyMap()
                else mapOf("<init>(Z)V" to booleanConstructor("isEnabled")))
            val infoName = "android.app.AlarmManager\$AlarmClockInfo"
            loader.define(infoName, emptyMap()); alarmInfo = instance(infoName)
            val alarmManagerName = "android.app.AlarmManager"
            loader.define(alarmManagerName, mapOf("read" to "Lkotlin/jvm/functions/Function1;"), methods = mapOf(
                "getNextAlarmClock(I)${desc(infoName)}" to { name ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "read", "Lkotlin/jvm/functions/Function1;")
                    visitVarInsn(ILOAD, 1); visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, infoName.replace('.', '/')); visitInsn(ARETURN)
                }))
            val alarmManager = instance(alarmManagerName); put(alarmManager, "read", { id: Int -> readAlarm(id) })
            val alarmControllerName = "com.android.systemui.statusbar.policy.NextAlarmControllerImpl"
            loader.define(alarmControllerName, mapOf("mAlarmManager" to desc(alarmManagerName)))
            val alarmController = instance(alarmControllerName); put(alarmController, "mAlarmManager", alarmManager)
            val dateUtilName = "com.android.systemui.util.time.DateFormatUtil"
            loader.define(dateUtilName, mapOf("mContext" to "Landroid/content/Context;"))
            val dateUtil = instance(dateUtilName); alarmContext = instance("android.content.Context"); put(dateUtil, "mContext", alarmContext)
            val dateFormat = loader.define("android.text.format.DateFormat", mapOf("read" to "Lkotlin/jvm/functions/Function2;"), methods = mapOf(
                "is24HourFormat(Landroid/content/Context;I)Z" to { name ->
                    visitFieldInsn(GETSTATIC, name, "read", "Lkotlin/jvm/functions/Function2;"); visitVarInsn(ALOAD, 0)
                    visitVarInsn(ILOAD, 1); visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function2", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/Boolean"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false); visitInsn(IRETURN)
                }), staticFields = setOf("read"), staticMethods = setOf("is24HourFormat"))
            dateFormat.getField("read").set(null, { c: Any, id: Int -> readFormat(c, id) })
            val alarmName = base + "impl.alarm.domain.interactor.AlarmTileDataInteractor"
            loader.define(alarmName, mapOf("alarmController" to desc(alarmControllerName), "dateFormatUtil" to desc(dateUtilName)))
            alarmSource = instance(alarmName); put(alarmSource, "alarmController", alarmController); put(alarmSource, "dateFormatUtil", dateUtil)
            val alarmModel = base + "impl.alarm.domain.model.AlarmTileModel"
            val missingAlarm = loader.define("$alarmModel\$NoAlarmSet", mapOf("INSTANCE" to "Ljava/lang/Object;"))
            missingAlarm.getField("INSTANCE").set(null, missingAlarm.getConstructor().newInstance())
            loader.define("$alarmModel\$NextAlarmSet", mapOf("is24HourFormat" to "Z", "alarmClockInfo" to desc(infoName)),
                methods = if (optimized) emptyMap() else mapOf("<init>(Z${desc(infoName)})V" to { name ->
                    visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                    visitVarInsn(ALOAD, 0); visitVarInsn(ILOAD, 1); visitFieldInsn(PUTFIELD, name, "is24HourFormat", "Z")
                    visitVarInsn(ALOAD, 0); visitVarInsn(ALOAD, 2); visitFieldInsn(PUTFIELD, name, "alarmClockInfo", desc(infoName)); visitInsn(RETURN)
                }))
            val saverName = base + "impl.saver.domain.interactor.DataSaverTileDataInteractor"
            val saverControllerName = "com.android.systemui.statusbar.policy.DataSaverControllerImpl"
            val saverModel = base + "impl.saver.domain.model.DataSaverTileModel"
            loader.define(saverModel, mapOf("isEnabled" to "Z"), methods = if (optimized) emptyMap()
                else mapOf("<init>(Z)V" to booleanConstructor("isEnabled")))
            if (optimized) {
                loader.define("android.net.NetworkPolicyManager", mapOf("enabled" to "Z"), mapOf("getRestrictBackground()Z" to "enabled"))
                loader.define(saverControllerName, mapOf("mPolicyManager" to "Landroid/net/NetworkPolicyManager;"))
            } else loader.define(saverControllerName, mapOf("enabled" to "Z"), mapOf("isDataSaverEnabled()Z" to "enabled"))
            loader.define(saverName, mapOf("dataSaverController" to desc(saverControllerName)))
            val flashName = base + "impl.flashlight.domain.interactor.FlashlightTileDataInteractor"
            val flashControllerName = "com.android.systemui.statusbar.policy.FlashlightControllerImpl"
            loader.define(flashControllerName, mapOf("mCameraId" to "Ljava/lang/Object;", "available" to "Z", "enabled" to "Z"),
                mapOf("isAvailable()Z" to "available", "isEnabled()Z" to "enabled"))
            loader.define(flashName, mapOf("flashlightController" to desc(flashControllerName)))
            val flashModel = if (optimized) "com.android.systemui.flashlight.shared.model.FlashlightModel\$Available\$Binary"
                else base + "impl.flashlight.domain.model.FlashlightTileModel\$FlashlightAvailable"
            loader.define(flashModel, mapOf("enabled" to "Z"), methods = mapOf("<init>(Z)V" to booleanConstructor("enabled")))
            val unavailableName = if (optimized) "com.android.systemui.flashlight.shared.model.FlashlightModel\$Unavailable\$Temporarily\$CameraInUse"
                else base + "impl.flashlight.domain.model.FlashlightTileModel\$FlashlightTemporarilyUnavailable"
            val unavailable = loader.define(unavailableName, mapOf("INSTANCE" to "Ljava/lang/Object;"))
            unavailable.getField("INSTANCE").set(null, unavailable.getConstructor().newInstance())
            saverSource = instance(saverName); saverController = instance(saverControllerName)
            if (optimized) put(saverController, "mPolicyManager", instance("android.net.NetworkPolicyManager"))
            put(saverSource, "dataSaverController", saverController)
            flashSource = instance(flashName); flashController = instance(flashControllerName)
            put(flashSource, "flashlightController", flashController)
            put(flashController, "mCameraId", if (optimized) java.util.concurrent.atomic.AtomicReference("0") else "0")
            val issueStateName = "com.android.systemui.recordissue.IssueRecordingState"
            loader.define(issueStateName, mapOf("isRecording" to "Z", "read" to "Lkotlin/jvm/functions/Function0;"),
                methods = if (optimized) emptyMap() else mapOf("isRecording()Z" to { name ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "read", "Lkotlin/jvm/functions/Function0;")
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function0", "invoke", "()Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/Boolean"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false)
                    visitInsn(IRETURN)
                }))
            issueState = instance(issueStateName)
            put(issueState, "read", { assertDataThread(); readIssue() })
            readIssue = { issueState.javaClass.getField("isRecording").getBoolean(issueState) }
            val issueModel = base + "impl.irecording.data.model.IssueRecordingModel"
            loader.define(issueModel, mapOf("isRecording" to "Z"), methods = if (optimized) emptyMap()
                else mapOf("<init>(Z)V" to booleanConstructor("isRecording")))
            val issueName = base + "impl.irecording.domain.interactor.IssueRecordingDataInteractor"
            loader.define(issueName, mapOf("state" to desc(issueStateName)))
            issueSource = instance(issueName); put(issueSource, "state", issueState)
            val systemSettings = loader.define("android.provider.Settings\$System", mapOf("read" to "Lkotlin/jvm/functions/Function4;"), methods = mapOf(
                "getIntForUser(Landroid/content/ContentResolver;Ljava/lang/String;II)I" to { name ->
                    visitFieldInsn(GETSTATIC, name, "read", "Lkotlin/jvm/functions/Function4;"); visitVarInsn(ALOAD, 0); visitVarInsn(ALOAD, 1)
                    visitVarInsn(ILOAD, 2); visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                    visitVarInsn(ILOAD, 3); visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function4", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/Integer"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false); visitInsn(IRETURN)
                }), staticFields = setOf("read"), staticMethods = setOf("getIntForUser"))
            systemSettings.getField("read").set(null, { resolver: Any, key: String, fallback: Int, id: Int ->
                assertDataThread(); readRotation(resolver, key, fallback, id)
            })
            val policyName = if (optimized) "com.android.systemui.rotation.impl.RotationPolicyWrapperImpl"
                else "com.android.systemui.util.wrapper.RotationPolicyWrapperImpl"
            loader.define(policyName, mapOf("context" to "Landroid/content/Context;"))
            rotationPolicy = instance(policyName); rotationResolver = instance("android.content.ContentResolver")
            val rotationContext = instance("android.content.Context"); put(rotationContext, "resolver", rotationResolver)
            put(rotationPolicy, "context", rotationContext)
            val rotationControllerName = "com.android.systemui.statusbar.policy.RotationLockControllerImpl"
            loader.define(rotationControllerName, mapOf("mRotationPolicy" to "Ljava/lang/Object;"))
            rotationController = instance(rotationControllerName); put(rotationController, "mRotationPolicy", rotationPolicy)
            val rotationName = base + "impl.rotation.domain.interactor.RotationLockTileDataInteractor"
            loader.define(rotationName, mapOf("rotationLockController" to "Ljava/lang/Object;"))
            rotationSource = instance(rotationName); put(rotationSource, "rotationLockController", rotationController)
            val nightName = base + "impl.uimodenight.domain.interactor.UiModeNightTileDataInteractor"
            loader.define(nightName, mapOf("context" to "Landroid/content/Context;", "batteryController" to "Ljava/lang/Object;"))
            nightSource = instance(nightName); put(nightSource, "batteryController", batteryController)
            nightConfiguration = instance(configurationName)
            readNightConfiguration = { nightConfiguration }
            nightResources = instance(resName)
            put(nightResources, "configRead", { assertMainThread(); readNightConfiguration() })
            val nightContext = instance("android.content.Context"); put(nightContext, "resources", nightResources)
            put(nightSource, "context", nightContext)
            val hearingCheckerName = "com.android.systemui.accessibility.hearingaid.HearingDevicesChecker"
            loader.define(hearingCheckerName, mapOf("read" to "Lkotlin/jvm/functions/Function1;"), methods =
                listOf("isAnyActiveHearingDevice", "isAnyPairedHearingDevice").associate { method ->
                    val body: MethodVisitor.(String) -> Unit = { name ->
                        visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "read", "Lkotlin/jvm/functions/Function1;")
                        visitLdcInsn(method)
                        visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                        visitTypeInsn(CHECKCAST, "java/lang/Boolean"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false)
                        visitInsn(IRETURN)
                    }; "$method()Z" to body
                })
            hearingChecker = instance(hearingCheckerName)
            put(hearingChecker, "read", { method: String -> assertDataThread(); readHearing(method) })
            val hearingModel = base + "impl.hearingdevices.domain.model.HearingDevicesTileModel"
            val hearingType = loader.define(hearingModel, mapOf("isAnyActiveHearingDevice" to "Z", "isAnyPairedHearingDevice" to "Z"),
                methods = if (optimized) emptyMap() else mapOf("<init>(ZZ)V" to { name ->
                    visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                    visitVarInsn(ALOAD, 0); visitVarInsn(ILOAD, 1); visitFieldInsn(PUTFIELD, name, "isAnyActiveHearingDevice", "Z")
                    visitVarInsn(ALOAD, 0); visitVarInsn(ILOAD, 2); visitFieldInsn(PUTFIELD, name, "isAnyPairedHearingDevice", "Z"); visitInsn(RETURN)
                }))
            val hearingName = base + "impl.hearingdevices.domain.interactor.HearingDevicesTileDataInteractor"
            loader.define(hearingName, mapOf("hearingDevicesChecker" to desc(hearingCheckerName), "model" to "Lkotlin/jvm/functions/Function0;"),
                methods = if (optimized) emptyMap() else mapOf("getModel()${desc(hearingModel)}" to { name ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "model", "Lkotlin/jvm/functions/Function0;")
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function0", "invoke", "()Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, hearingModel.replace('.', '/')); visitInsn(ARETURN)
                }))
            hearingSource = instance(hearingName); put(hearingSource, "hearingDevicesChecker", hearingChecker)
            put(hearingSource, "model", {
                assertDataThread()
                hearingType.getConstructor(java.lang.Boolean.TYPE, java.lang.Boolean.TYPE)
                    .newInstance(readHearing("isAnyActiveHearingDevice"), readHearing("isAnyPairedHearingDevice"))
                    .also { originalHearingModel = it }
            })
            val mapperName = base + "base.ui.model.QSTileDataToStateMapper"
            loader.define(mapperName, mapOf("mapping" to "Lkotlin/jvm/functions/Function2;"), methods = mapOf(
                "map(${desc(configName)}Ljava/lang/Object;)${desc(stateName)}" to { name ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, name, "mapping", "Lkotlin/jvm/functions/Function2;")
                    visitVarInsn(ALOAD, 1); visitVarInsn(ALOAD, 2)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function2", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, stateName.replace('.', '/')); visitInsn(ARETURN)
                }))
            val nightLightRepository = "com.android.systemui.accessibility.data.repository.NightDisplayRepository"
            val nightLightName = base + "impl.night.domain.interactor.NightDisplayTileDataInteractor"
            loader.define(nightLightRepository, emptyMap())
            loader.define(nightLightName, mapOf("nightDisplayRepository" to desc(nightLightRepository)))
            nightLightSource = instance(nightLightName); put(nightLightSource, "nightDisplayRepository", instance(nightLightRepository))
            val nightLightMapperName = base + "impl.night.ui.mapper.NightDisplayTileMapper"
            loader.define(nightLightMapperName, emptyMap(), superName = mapperName.replace('.', '/'))
            nightLightMapper = instance(nightLightMapperName)
            put(nightLightMapper, "mapping", { _: Any?, _: Any? -> error("night-light activation must not fabricate mode or time fields") })
            val reducedName = base + "impl.reducebrightness.domain.interactor.ReduceBrightColorsTileDataInteractor"
            val reducedController = "com.android.systemui.qs.ReduceBrightColorsControllerImpl"
            val reducedModel = base + "impl.reducebrightness.domain.model.ReduceBrightColorsTileModel"
            loader.define(reducedController, emptyMap())
            loader.define(reducedName, mapOf("reduceBrightColorsController" to desc(reducedController)))
            loader.define(reducedModel, mapOf("isEnabled" to "Z"), methods = if (optimized) emptyMap() else
                mapOf("<init>(Z)V" to booleanConstructor("isEnabled")))
            reducedSource = instance(reducedName); put(reducedSource, "reduceBrightColorsController", instance(reducedController))
            val privacyName = base + "impl.sensorprivacy.domain.interactor.SensorPrivacyToggleTileDataInteractor"
            val privacyModel = base + "impl.sensorprivacy.domain.model.SensorPrivacyToggleTileModel"
            loader.define("com.android.systemui.statusbar.policy.IndividualSensorPrivacyControllerImpl", emptyMap())
            loader.define(privacyName, mapOf("sensorId" to "I", "privacyController" to "Ljava/lang/Object;"))
            loader.define(privacyModel, mapOf("isBlocked" to "Z"), methods = if (optimized) emptyMap() else
                mapOf("<init>(Z)V" to booleanConstructor("isBlocked")))
            privacySource = instance(privacyName); put(privacySource, "sensorId", 2)
            put(privacySource, "privacyController", instance("com.android.systemui.statusbar.policy.IndividualSensorPrivacyControllerImpl"))
            val rotationMapperName = base + "impl.rotation.ui.mapper.RotationLockTileMapper"
            loader.define(rotationMapperName, emptyMap(), superName = mapperName.replace('.', '/'))
            rotationMapper = instance(rotationMapperName)
            put(rotationMapper, "mapping", { _: Any?, _: Any? -> error("rotation activation must not invent unused camera model data") })
            val nightMapperName = base + "impl.uimodenight.ui.mapper.UiModeNightTileMapper"
            loader.define(nightMapperName, emptyMap(), superName = mapperName.replace('.', '/'))
            nightMapper = instance(nightMapperName)
            put(nightMapper, "mapping", { _: Any?, _: Any? -> error("activation read must not invent a full night-mode model") })
            loader.define(wifi.mapperName, emptyMap(), superName = mapperName.replace('.', '/'))
            wifiMapper = instance(wifi.mapperName)
            put(wifiMapper, "mapping", { _: Any?, _: Any? -> error("Wi-Fi activation must not invent icons or labels") })
            val internetName = base + "impl.internet.domain.interactor.InternetTileDataInteractor"
            val internetMapperName = base + "impl.internet.ui.mapper.InternetTileMapper"
            loader.define(internetName, mapOf("connectivityRepository" to desc(wifi.repositoryName)))
            loader.define(internetMapperName, emptyMap(), superName = mapperName.replace('.', '/'))
            internetSource = instance(internetName); put(internetSource, "connectivityRepository", wifi.repository)
            internetMapper = instance(internetMapperName)
            put(internetMapper, "mapping", { _: Any?, _: Any? -> error("Internet activation must not invent icons or labels") })
            loader.define(modelName, mapOf("tileDataInteractor" to "Lkotlin/jvm/functions/Function0;", "mapper" to "Lkotlin/jvm/functions/Function0;",
                "backgroundDispatcher" to "Lkotlinx/coroutines/CoroutineDispatcher;", "user" to "I", "config" to desc(configName)),
                mapOf("getCurrentTileUser()I" to "user", "getConfig()${desc(configName)}" to "config"))
            val adapter = loader.define(base + "base.ui.viewmodel.QSTileViewModelAdapter", mapOf(
                "qsTileViewModel" to desc(modelName), "uiBgDispatcher" to "Lkotlinx/coroutines/CoroutineDispatcher;"))
            val trigger = loader.define(base + "base.domain.model.DataUpdateTrigger\$InitialRequest", mapOf("INSTANCE" to "Ljava/lang/Object;"))
            trigger.getField("INSTANCE").set(null, trigger.getConstructor().newInstance())
            source = instance(sourceName); put(source, "dataFlow", flowOf(2))
            sourceProvider = { sourceCalls.incrementAndGet(); source }
            activation = instance("$stateName\$ActivationState"); put(activation, "legacyState", 2)
            mapped = instance(stateName); put(mapped, "activationState", activation)
            mapping = { _, _ -> mapped }
            mapper = instance(mapperName); put(mapper, "mapping", { c: Any?, d: Any? -> mapping(c, d) })
            owner = instance(modelName); put(owner, "tileDataInteractor", sourceProvider)
            put(owner, "mapper", { mapper }); put(owner, "backgroundDispatcher", dataDispatcher)
            put(owner, "config", instance(configName)); put(owner, "user", 10)
            tile = adapter.getConstructor().newInstance(); put(tile, "qsTileViewModel", owner); put(tile, "uiBgDispatcher", mappingDispatcher)
            reader = QuickSettingsFreshTileState(SystemBarMembers(loader), calls, wifi::bind, { privacyRead }, { colorRead })
        }
        private fun booleanConstructor(field: String): MethodVisitor.(String) -> Unit = { name ->
            visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitVarInsn(ALOAD, 0); visitVarInsn(ILOAD, 1); visitFieldInsn(PUTFIELD, name, field, "Z"); visitInsn(RETURN)
        }
        private fun instance(name: String) = loader.loadClass(name).getConstructor().newInstance()
        fun put(value: Any, name: String, content: Any?) { value.javaClass.getField(name).set(value, content) }
        fun workProfile(managed: Boolean, quiet: Boolean) = instance("android.content.pm.UserInfo").also {
            put(it, "managed", managed); put(it, "quiet", quiet)
        }
        fun data(flow: Flow<*>) = put(source, "dataFlow", flow)
        fun assertMainThread() = assertSame(mainThread.get(), Thread.currentThread())
        fun assertDataThread() = assertSame(dataThread.get(), Thread.currentThread())
        fun assertMappingThread() = assertSame(mappingThread.get(), Thread.currentThread())
        override fun close() {
            calls.close(); assertTrue(calls.awaitClosed(2000)); assertTrue(calls.idle); assertEquals(0, leases.get())
            assertFalse(mainExecutor.isShutdown) // the reader only borrows SystemUI's dispatcher
            dataDispatcher.close(); mappingDispatcher.close(); mainDelegate.close()
            assertTrue(mainExecutor.awaitTermination(2, TimeUnit.SECONDS))
            assertTrue(dataExecutor.awaitTermination(2, TimeUnit.SECONDS)); assertTrue(uiExecutor.awaitTermination(2, TimeUnit.SECONDS))
        }
    }
    @Test fun colorDisplayUsesCapturedUserAndOriginalActivationOrModelContract() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            for (reduced in listOf(false, true)) for (enabled in listOf(false, true)) {
                w.put(w.owner, "tileDataInteractor", { if (reduced) w.reducedSource else w.nightLightSource })
                w.put(w.owner, "mapper", { w.assertMappingThread(); if (reduced) w.mapper else w.nightLightMapper })
                var calls = 0
                w.colorRead = { user, mode -> w.assertDataThread(); assertEquals(10, user); assertEquals(reduced, mode); calls++; enabled }
                w.mapping = { _, model ->
                    w.assertMappingThread(); assertTrue(reduced)
                    assertEquals(enabled, model!!.javaClass.getField("isEnabled").getBoolean(model))
                    w.put(w.activation, "legacyState", if (enabled) 2 else 1); w.mapped
                }
                assertEquals(if (enabled) 2 else 1, w.reader.capture(w.tile, 10).evaluate()); assertEquals(1, calls)
            }
        }
    }
    @Test fun colorSourceFailureChangedRepositoryAndWrongMapperNeverBecomeInactive(): Unit = World().use { w ->
        w.put(w.owner, "tileDataInteractor", { w.nightLightSource }); w.put(w.owner, "mapper", { w.nightLightMapper })
        val failure = IllegalStateException("display user setup pending")
        w.colorRead = { _, _ -> throw failure }
        assertSame(failure, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
        w.colorRead = { _, _ -> w.put(w.nightLightSource, "nightDisplayRepository", null); false }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
        w.put(w.owner, "tileDataInteractor", { w.reducedSource })
        w.colorRead = { _, _ -> w.put(w.reducedSource, "reduceBrightColorsController", null); false }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
    }
    @Test fun nightDisplayProjectionRequiresTheExactOriginalMapper(): Unit = World().use { w ->
        w.put(w.owner, "tileDataInteractor", { w.nightLightSource })
        w.colorRead = { _, _ -> true }; w.put(w.owner, "mapper", { w.mapper })
        assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
    }
    @Test fun cancelledColorReadRetainsForeignOwnerUntilRuntimeActuallyReturns(): Unit = World().use { w ->
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        w.put(w.owner, "tileDataInteractor", { w.nightLightSource }); w.put(w.owner, "mapper", { w.nightLightMapper })
        w.colorRead = { _, _ -> entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); false }
        try {
            val snapshot = w.reader.capture(w.tile, 10); val result = executor.submit<Int> { snapshot.evaluate() }
            assertTrue(entered.await(5, TimeUnit.SECONDS)); w.calls.close()
            assertFalse(w.calls.awaitClosed(1)); assertEquals(1, w.leases.get())
            release.countDown(); assertThrows(java.util.concurrent.ExecutionException::class.java) { result.get(5, TimeUnit.SECONDS) }
            assertTrue(w.calls.awaitClosed(2000)); assertEquals(0, w.leases.get())
        } finally { release.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)) }
    }

    @Test fun privacySnapshotKeepsExplicitUserAndSensorAndUsesOriginalBooleanModel(): Unit {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.privacySource })
            for (blocked in listOf(false, true)) {
                w.privacyRead = { user, sensor -> assertEquals(10, user); assertEquals(2, sensor); w.assertDataThread(); blocked }
                w.mapping = { _, data ->
                    w.assertMappingThread(); assertEquals(blocked, requireNotNull(data).javaClass.getField("isBlocked").getBoolean(data))
                    w.put(w.activation, "legacyState", if (blocked) 1 else 2); w.mapped
                }
                assertEquals(if (blocked) 1 else 2, w.reader.capture(w.tile, 10).evaluate())
            }
        }
    }

    @Test fun privacyOriginalFailureAndChangingUserOrSensorRemainUnavailable(): Unit = World().use { w ->
        w.put(w.owner, "tileDataInteractor", { w.privacySource })
        val failure = IllegalStateException("privacy snapshot failed")
        w.privacyRead = { _, _ -> throw failure }
        assertSame(failure, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
        w.privacyRead = { _, _ -> w.put(w.privacySource, "sensorId", 1); false }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
        w.privacyRead = { _, _ -> w.put(w.owner, "user", 11); false }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
    }

    @Test fun cancelledPrivacySnapshotKeepsForeignOwnerUntilRuntimeReadReallyReturns(): Unit = World().use { w ->
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        w.put(w.owner, "tileDataInteractor", { w.privacySource })
        w.privacyRead = { _, _ -> entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); false }
        try {
            val snapshot = w.reader.capture(w.tile, 10)
            val result = executor.submit<Int> { snapshot.evaluate() }
            assertTrue(entered.await(5, TimeUnit.SECONDS)); w.calls.close()
            assertFalse(w.calls.awaitClosed(1)); assertEquals(1, w.leases.get())
            release.countDown(); assertThrows(java.util.concurrent.ExecutionException::class.java) { result.get(5, TimeUnit.SECONDS) }
            assertTrue(w.calls.awaitClosed(2000)); assertEquals(0, w.leases.get())
        } finally { release.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)) }
    }

    @Test fun wifiUsesFreshNetworkAndOriginalMappingOnTheBorrowedDispatcher(): Unit = World().use { w ->
        w.put(w.owner, "tileDataInteractor", { w.wifi.source }); w.put(w.owner, "mapper", { w.wifiMapper })
        w.wifi.readNetwork = { user -> assertEquals(10, user); w.assertDataThread(); w.wifi.network }
        w.wifi.readCaps = { network -> w.assertDataThread(); assertSame(w.wifi.network, network); w.wifi.caps }
        w.wifi.transform = { caps -> w.assertDataThread(); assertSame(w.wifi.caps, caps); w.wifi.model }
        w.wifi.defaults(false, true)
        val snapshot = w.reader.capture(w.tile, 10); assertEquals(0, w.wifi.networkReads)
        assertEquals(2, snapshot.evaluate()); snapshot.validate()
        w.wifi.defaults(false, false); assertEquals(1, w.reader.capture(w.tile, 10).evaluate())
        assertEquals(4, w.wifi.networkReads); assertEquals(2, w.wifi.maps); assertEquals(0, w.leases.get())
    }

    @Test fun wifiRequiresTheOriginalMapperAndRejectsUserChangeBeforePublication(): Unit = World().use { w ->
        w.put(w.owner, "tileDataInteractor", { w.wifi.source })
        assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
        w.put(w.owner, "mapper", { w.wifiMapper })
        w.wifi.transform = { w.put(w.owner, "user", 11); w.wifi.model }
        assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
        assertEquals(0, w.leases.get())
    }

    @Test fun readsSourceOnBackgroundThenRunsOriginalMapperOnUiDispatcher(): Unit = World().use { w ->
        var observed: Any? = null
        w.data(flow { w.assertDataThread(); emit(7) })
        w.mapping = { _, data -> w.assertMappingThread(); observed = data; w.mapped }
        val snapshot = w.reader.capture(w.tile, 10); assertEquals(0, w.sourceCalls.get())
        assertEquals(2, snapshot.evaluate()); snapshot.validate()
        assertEquals(7, observed); assertEquals(1, w.sourceCalls.get())
    }
    @Test fun rejectsUserChangeBeforeMappingWithoutConsumingAnInputPipeline(): Unit = World().use { w ->
        var mapped = false; w.mapping = { _, _ -> mapped = true; w.mapped }
        w.data(flow { w.put(w.owner, "user", 11); emit(1) })
        val snapshot = w.reader.capture(w.tile, 10)
        assertThrows(CapabilityUnavailable::class.java) { snapshot.evaluate() }; assertFalse(mapped)
    }
    @Test fun rejectsChangedOwnerAfterMappingAndBeforeFinalPublication(): Unit = World().use { w ->
        val snapshot = w.reader.capture(w.tile, 10)
        assertEquals(2, snapshot.evaluate())
        w.put(w.tile, "qsTileViewModel", null)
        assertThrows(CapabilityUnavailable::class.java) { snapshot.validate() }
    }
    @Test fun sourceAndMapperFailuresKeepTheirOriginalCause(): Unit = World().use { w ->
        val error = IllegalStateException("original source failed")
        w.data(flow<Int> { throw error })
        assertSame(error, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
        w.data(flowOf(1)); w.mapping = { _, _ -> throw error }
        assertSame(error, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
    }
    @Test fun nullAndUnknownStatesAreUnavailableInsteadOfDefaultActive(): Unit = World().use { w ->
        w.data(flowOf<Any?>(null))
        assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
        w.data(flowOf(1)); w.put(w.activation, "legacyState", 9)
        assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
        w.put(w.activation, "legacyState", 0)
        assertEquals(0, w.reader.capture(w.tile, 10).evaluate())
    }
    @Test fun controllerSnapshotsUseOriginalModelsAcrossBothCheckedLayouts() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            var data: Any? = null
            w.mapping = { _, value -> data = value; w.mapped }
            // Verify narrowed ReadonlyStateFlow and getter-free activation together.
            assertEquals(2, w.reader.capture(w.tile, 10).evaluate())
            assertEquals(2, data)
            w.put(w.owner, "tileDataInteractor", { w.saverSource })
            val stateOwner = if (optimized) w.saverController.javaClass.getField("mPolicyManager").get(w.saverController) else w.saverController
            w.put(stateOwner, "enabled", true)
            assertEquals(2, w.reader.capture(w.tile, 10).evaluate())
            assertTrue(requireNotNull(data).javaClass.getField("isEnabled").getBoolean(data))
            w.put(stateOwner, "enabled", false)
            w.reader.capture(w.tile, 10).evaluate()
            assertFalse(requireNotNull(data).javaClass.getField("isEnabled").getBoolean(data))
            w.put(w.owner, "tileDataInteractor", { w.flashSource })
            w.put(w.flashController, "available", true); w.put(w.flashController, "enabled", true)
            w.reader.capture(w.tile, 10).evaluate()
            assertTrue(requireNotNull(data).javaClass.getField("enabled").getBoolean(data))
            w.put(w.flashController, "available", false); w.reader.capture(w.tile, 10).evaluate()
            assertTrue(requireNotNull(data).javaClass.name.contains("Unavailable"))
            w.put(w.flashController, "mCameraId", null)
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
        }
    }
    @Test fun settingsSourcesUseRequestedUserCurrentValueAndOriginalModelAcrossBothLayouts() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            var output: Any? = null
            w.mapping = { _, value -> output = value; w.mapped }
            for ((key, source) in w.settingSources) {
                w.put(w.owner, "tileDataInteractor", { source })
                var calls = 0; var raw = 1
                w.readSetting = { actualKey, fallback, id ->
                    w.assertDataThread()
                    assertEquals(key, actualKey); assertEquals(0, fallback); assertEquals(10, id)
                    calls++; raw
                }
                assertEquals(2, w.reader.capture(w.tile, 10).evaluate())
                assertTrue(requireNotNull(output).javaClass.getField("isEnabled").getBoolean(output))
                for (value in listOf(0, 2, -1, 1)) {
                    raw = value; w.reader.capture(w.tile, 10).evaluate()
                    assertEquals(value == 1, requireNotNull(output).javaClass.getField("isEnabled").getBoolean(output))
                }
                assertEquals(5, calls)
            }
        }
    }
    @Test fun settingsReadFailureOrUserSwitchNeverPublishesAStaleMappedValue() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            var mappings = 0
            w.mapping = { _, _ -> mappings++; w.mapped }
            w.put(w.owner, "tileDataInteractor", { w.settingSources.values.first() })
            val failure = IllegalStateException("original settings read failed")
            w.readSetting = { _, _, _ -> throw failure }
            assertSame(failure, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
            assertEquals(0, mappings)
            w.readSetting = { _, _, _ -> w.put(w.owner, "user", 11); 1 }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            assertEquals(0, mappings)
            w.put(w.owner, "user", -2)
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, -2).evaluate() }
            assertEquals(0, mappings)
        }
    }
    @Test fun airplaneAndLocationReadCurrentOriginalSourcesAcrossRepositoryLayouts() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            var output: Any? = null; var reads = 0; var current = true
            w.mapping = { _, value -> output = value; w.mapped }
            w.put(w.owner, "tileDataInteractor", { w.airplaneSource })
            w.readGlobal = { key, default ->
                assertEquals("airplane_mode_on", key); assertEquals(0, default)
                w.assertDataThread(); reads++; if (current) 1 else 0
            }
            w.reader.capture(w.tile, 10).evaluate()
            assertTrue(requireNotNull(output).javaClass.getField("isEnabled").getBoolean(output))
            current = false; w.reader.capture(w.tile, 10).evaluate()
            assertFalse(requireNotNull(output).javaClass.getField("isEnabled").getBoolean(output)); assertEquals(2, reads)
            w.put(w.owner, "tileDataInteractor", { w.locationSource })
            w.readLocation = { handle ->
                assertEquals(10, handle.javaClass.getField("identifier").getInt(handle))
                w.assertDataThread(); reads++; current
            }
            w.reader.capture(w.tile, 10).evaluate()
            assertFalse(requireNotNull(output).javaClass.getField("isEnabled").getBoolean(output))
            current = true; w.reader.capture(w.tile, 10).evaluate()
            assertTrue(requireNotNull(output).javaClass.getField("isEnabled").getBoolean(output)); assertEquals(4, reads)
            if (optimized) (w.locationBoot.javaClass.getField("bootComplete").get(w.locationBoot) as java.util.concurrent.atomic.AtomicBoolean).set(false)
            else w.put(w.locationBoot, "ready", false)
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            assertEquals(4, reads)
        }
    }
    @Test fun qrResolvesCurrentComponentAndDefaultWithOriginalFlagsForCapturedUser() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            var output: Any? = null; val queries = mutableListOf<Int>(); var expected = "scanner/.Activity"
            w.put(w.owner, "tileDataInteractor", { w.qrSource })
            w.mapping = { _, data -> w.assertMappingThread(); output = data; w.mapped }
            w.qrQuery = { request, flags, id ->
                w.assertDataThread(); assertEquals(10, id); assertEquals(335544320, request.javaClass.getField("flags").getInt(request))
                val component = request.javaClass.getField("component").get(request)
                assertEquals(expected, component.javaClass.getField("flat").get(component)); queries.add(flags); listOf(Any())
            }
            w.reader.capture(w.tile, 10).evaluate()
            assertEquals(listOf(537698816, 819200), queries); queries.clear()
            assertTrue(requireNotNull(output).javaClass.name.endsWith("QRCodeScannerTileModel\$Available"))
            w.qrConfigured = ""; expected = "fallback/.Activity"; w.reader.capture(w.tile, 10).evaluate()
            assertEquals(listOf(537698816, 819200), queries); queries.clear()
            w.qrConfigured = "invalid"; w.reader.capture(w.tile, 10).evaluate()
            assertTrue(requireNotNull(output).javaClass.name.endsWith("QRCodeScannerTileModel\$TemporarilyUnavailable")); assertTrue(queries.isEmpty())
            w.qrConfigured = "next/.Activity"; expected = "next/.Activity"
            w.qrQuery = { _, flags, _ -> queries.add(flags); if (flags == 819200) emptyList<Any>() else listOf(Any()) }
            w.reader.capture(w.tile, 10).evaluate()
            assertTrue(requireNotNull(output).javaClass.name.endsWith("QRCodeScannerTileModel\$TemporarilyUnavailable"))
            assertEquals(listOf(537698816, 819200), queries); queries.clear()
            w.qrQuery = { _, flags, _ -> queries.add(flags); emptyList<Any>() }
            w.reader.capture(w.tile, 10).evaluate(); assertEquals(listOf(537698816), queries)
        }
    }
    @Test fun qrPlatformFailuresAndUserSwitchDoNotPublishTemporaryUnavailable() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.qrSource })
            w.mapping = { _, _ -> fail("invalid QR result must not be mapped"); w.mapped }
            val failure = IllegalStateException("package query failed")
            w.qrQuery = { _, _, _ -> throw failure }
            assertSame(failure, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
            w.qrQuery = { _, _, _ -> null }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            w.qrQuery = { _, _, _ -> w.put(w.owner, "user", 11); emptyList<Any>() }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
        }
    }
    @Test fun screenRecordReadsOriginalGlobalControllerOnMainWithoutRegisteringCallbacks() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            var output: Any? = null
            w.put(w.owner, "tileDataInteractor", { w.screenRecordSource })
            w.mapping = { _, data -> w.assertMappingThread(); output = data; w.mapped }
            for ((recording, starting, suffix) in listOf(
                Triple(false, false, "DoingNothing"), Triple(false, true, "Starting"),
                Triple(true, false, "Recording"), Triple(true, true, "Recording"), Triple(false, false, "DoingNothing"),
            )) {
                w.put(w.recordingController, "mIsRecording", recording); w.put(w.recordingController, "mIsStarting", starting)
                w.reader.capture(w.tile, 10).evaluate()
                val model = requireNotNull(output)
                assertTrue(model.javaClass.name.endsWith("ScreenRecordModel\$$suffix"))
                if (suffix == "Starting") assertEquals(0L, model.javaClass.getField("millisUntilStarted").getLong(model))
            }
            assertEquals(5, w.mainDispatches.get())
            w.mapping = { _, _ -> w.put(w.owner, "user", 11); w.mapped }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
        }
    }
    @Test fun batteryReadsInitializedControllerOnOriginalMainDispatcherAcrossBothLayouts() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            var output: Any? = null
            w.put(w.owner, "tileDataInteractor", { w.batterySource })
            w.mapping = { _, data -> w.assertMappingThread(); output = data; w.mapped }
            for ((plugged, saving) in listOf(false to true, true to false, false to false, true to true)) {
                w.put(w.batteryController, "mPluggedIn", plugged); w.put(w.batteryController, "mPowerSave", saving)
                w.reader.capture(w.tile, 10).evaluate()
                val model = requireNotNull(output)
                assertEquals(plugged, model.javaClass.getField("isPluggedIn").getBoolean(model))
                assertEquals(saving, model.javaClass.getField("isPowerSaving").getBoolean(model))
            }
            assertEquals(4, w.mainDispatches.get())
        }
    }
    @Test fun batteryUninitializedControllerNeverPublishesDefaultFalseModel() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.batterySource })
            w.put(w.batteryController, "mHasReceivedBattery", false)
            w.mapping = { _, _ -> fail("uninitialized battery must not be mapped"); w.mapped }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            assertEquals(1, w.mainDispatches.get())
            w.put(w.batteryController, "mHasReceivedBattery", true)
            w.mapping = { _, _ -> w.mapped }
            w.reader.capture(w.tile, 10).evaluate()
            assertEquals(2, w.mainDispatches.get())
        }
    }
    @Test fun workModeReadsOneExplicitUserSnapshotAndIgnoresUnmanagedProfiles() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            var output: Any? = null; var reads = 0
            var profiles: List<*> = emptyList<Any>()
            w.put(w.owner, "tileDataInteractor", { w.workSource })
            w.readProfiles = { id -> assertEquals(10, id); w.assertDataThread(); reads++; profiles }
            w.mapping = { _, data -> w.assertMappingThread(); output = data; w.mapped }
            fun evaluate() = w.reader.capture(w.tile, 10).evaluate()
            fun missing() = assertTrue(requireNotNull(output).javaClass.name.endsWith("WorkModeTileModel\$NoActiveProfile"))
            evaluate(); missing()
            val unmanaged = w.workProfile(false, true)
            profiles = listOf(unmanaged); evaluate(); missing()
            val first = w.workProfile(true, false); val second = w.workProfile(true, false)
            profiles = listOf(unmanaged, first, second); evaluate()
            assertTrue(requireNotNull(output).javaClass.getField("isEnabled").getBoolean(output))
            w.put(second, "quiet", true); evaluate()
            assertFalse(requireNotNull(output).javaClass.getField("isEnabled").getBoolean(output))
            w.put(second, "quiet", false); evaluate()
            assertTrue(requireNotNull(output).javaClass.getField("isEnabled").getBoolean(output))
            assertEquals(5, reads)
        }
    }
    @Test fun workModeFailureInvalidProfilesAndUserSwitchCannotBecomeNoActiveProfile() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.workSource })
            w.mapping = { _, _ -> fail("invalid profile state must not be mapped"); w.mapped }
            val failure = IllegalStateException("original profile query failed")
            w.readProfiles = { throw failure }
            assertSame(failure, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
            for (invalid in listOf(null, listOf(null), listOf(Any()))) {
                w.readProfiles = { invalid }
                assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            }
            w.readProfiles = { w.put(w.owner, "user", 11); emptyList<Any>() }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            w.put(w.owner, "user", -2); w.readProfiles = { fail("unresolved user must not reach platform"); emptyList<Any>() }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, -2).evaluate() }
        }
    }
    @Test fun alarmReadsCurrentUserAndFormatWithoutReplayingControllerCache() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            var output: Any? = null; var reads = 0; var formats = 0; var present = true; var is24 = true
            w.put(w.owner, "tileDataInteractor", { w.alarmSource })
            w.mapping = { _, data -> w.assertMappingThread(); output = data; w.mapped }
            w.readAlarm = { id -> assertEquals(10, id); w.assertDataThread(); reads++; if (present) w.alarmInfo else null }
            w.readFormat = { context, id ->
                assertSame(w.alarmContext, context); assertEquals(10, id); w.assertDataThread(); formats++; is24
            }
            w.reader.capture(w.tile, 10).evaluate()
            val first = requireNotNull(output)
            assertSame(w.alarmInfo, first.javaClass.getField("alarmClockInfo").get(first))
            assertTrue(first.javaClass.getField("is24HourFormat").getBoolean(first))
            is24 = false; w.reader.capture(w.tile, 10).evaluate()
            assertFalse(requireNotNull(output).javaClass.getField("is24HourFormat").getBoolean(output))
            present = false; w.reader.capture(w.tile, 10).evaluate()
            assertTrue(requireNotNull(output).javaClass.name.endsWith("AlarmTileModel\$NoAlarmSet"))
            assertEquals(3, reads); assertEquals(2, formats)
        }
    }
    @Test fun alarmFailuresAndUserSwitchNeverMapOrPublishInventedInactiveState() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.alarmSource })
            w.mapping = { _, _ -> fail("invalid alarm state must not be mapped"); w.mapped }
            val failure = IllegalStateException("original alarm read failed")
            w.readAlarm = { throw failure }
            assertSame(failure, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
            w.readAlarm = { w.alarmInfo }; w.readFormat = { _, _ -> throw failure }
            assertSame(failure, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
            w.readAlarm = { w.put(w.owner, "user", 11); null }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            w.put(w.owner, "user", -2); w.readAlarm = { fail("unresolved user must not reach platform"); null }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, -2).evaluate() }
        }
    }
    @Test fun issueRecordingReadsOriginalProcessStateAndMapsEachCurrentValue() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.assertDataThread(); w.issueSource })
            w.readGlobal = { _, _ -> fail("persisted recording flag is not the original process state"); 1 }
            var mappings = 0
            val models = mutableListOf<Any>()
            w.mapping = { _, data ->
                w.assertMappingThread(); mappings++
                val model = requireNotNull(data)
                assertEquals("com.android.systemui.qs.tiles.impl.irecording.data.model.IssueRecordingModel", model.javaClass.name)
                models += model
                w.put(w.activation, "legacyState", if (model.javaClass.getField("isRecording").getBoolean(model)) 2 else 1)
                w.mapped
            }
            // Deliberate process initialization false is valid without reading old settings.
            assertEquals(1, w.reader.capture(w.tile, 10).evaluate())
            w.put(w.issueState, "isRecording", true)
            assertEquals(2, w.reader.capture(w.tile, 10).evaluate())
            w.put(w.issueState, "isRecording", false)
            assertEquals(1, w.reader.capture(w.tile, 10).evaluate())
            assertEquals(3, mappings); assertNotSame(models[0], models[1]); assertNotSame(models[1], models[2])
        }
    }
    @Test fun issueRecordingInvalidStateErrorsAndChangedOwnerCannotPublish() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.issueSource })
            var mappings = 0
            w.mapping = { _, _ -> mappings++; w.mapped }
            w.put(w.issueSource, "state", null)
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            w.put(w.issueSource, "state", w.issueState)
            if (!optimized) {
                val failure = IllegalStateException("original recording getter failed")
                w.readIssue = { throw failure }
                assertSame(failure, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
                w.readIssue = { w.put(w.owner, "user", 11); false }
                assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
                w.put(w.owner, "user", 10); w.readIssue = { false }
            }
            w.put(w.owner, "tileDataInteractor", { w.put(w.owner, "user", 11); w.issueSource })
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            assertEquals(0, mappings)
            w.put(w.owner, "user", 10); w.put(w.owner, "tileDataInteractor", { w.issueSource })
            val snapshot = w.reader.capture(w.tile, 10)
            assertEquals(2, snapshot.evaluate()); w.put(w.owner, "user", 11)
            assertThrows(CapabilityUnavailable::class.java) { snapshot.validate() }
        }
    }
    @Test fun cancellingIssueRecordingReadRetainsOwnerUntilGetterReallyReturns(): Unit = World().use { w ->
        w.put(w.owner, "tileDataInteractor", { w.issueSource })
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val exited = java.util.concurrent.CountDownLatch(1)
        w.readIssue = {
            entered.countDown()
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); false }
            finally { exited.countDown() }
        }
        w.mapping = { _, _ -> fail("cancelled recording getter must not map"); w.mapped }
        val result = java.util.concurrent.FutureTask { w.reader.capture(w.tile, 10).evaluate() }
        val caller = Thread(result, "hukori-issue-recording-read-test"); caller.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS)); w.calls.close()
            assertFalse(result.isDone); assertFalse(w.calls.idle); assertEquals(1, w.leases.get())
            assertEquals(1L, exited.count); release.countDown()
            val failure = assertThrows(java.util.concurrent.ExecutionException::class.java) { result.get(5, TimeUnit.SECONDS) }
            assertTrue(failure.cause is java.util.concurrent.CancellationException)
            assertTrue(exited.await(5, TimeUnit.SECONDS)); assertTrue(w.calls.awaitClosed(2000)); assertEquals(0, w.leases.get())
        } finally { release.countDown(); caller.join(5000); assertFalse(caller.isAlive) }
    }
    @Test fun rotationActivationUsesOriginalSettingWithCapturedUserAndZeroSemantics() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.rotationSource })
            var mappings = 0; var reads = 0; var actual = 0
            w.put(w.owner, "mapper", { w.assertMappingThread(); mappings++; w.rotationMapper })
            w.readRotation = { resolver, key, fallback, id ->
                assertSame(w.rotationResolver, resolver); assertEquals("accelerometer_rotation", key)
                assertEquals(0, fallback); assertEquals(10, id); reads++; actual
            }
            for (value in listOf(0, 1, -1, 2, 0)) {
                actual = value
                assertEquals(if (value == 0) 1 else 2, w.reader.capture(w.tile, 10).evaluate())
            }
            assertEquals(5, reads); assertEquals(5, mappings)
        }
    }
    @Test fun rotationUnknownObjectsAndMapperAreRejectedWithoutFakeCameraValues() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.rotationSource })
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            w.put(w.owner, "mapper", { w.rotationMapper })
            w.readRotation = { _, _, _, _ -> fail("invalid owner must not read settings"); 0 }
            w.put(w.rotationSource, "rotationLockController", Any())
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            w.put(w.rotationSource, "rotationLockController", w.rotationController); w.put(w.rotationController, "mRotationPolicy", Any())
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            w.put(w.rotationController, "mRotationPolicy", w.rotationPolicy); w.put(w.owner, "user", -2)
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, -2).evaluate() }
        }
    }
    @Test fun rotationPlatformErrorAndUserChangeRemainFailures() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.rotationSource })
            var mappings = 0
            w.put(w.owner, "mapper", { mappings++; w.rotationMapper })
            val failure = SecurityException("original settings denied")
            w.readRotation = { _, _, _, _ -> throw failure }
            assertSame(failure, assertThrows(SecurityException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
            w.readRotation = { _, _, _, _ -> w.put(w.owner, "user", 11); 1 }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            assertEquals(0, mappings)
            w.put(w.owner, "user", 10); w.readRotation = { _, _, _, _ -> 1 }
            val read = w.reader.capture(w.tile, 10)
            assertEquals(2, read.evaluate()); w.put(w.owner, "user", 11)
            assertThrows(CapabilityUnavailable::class.java) { read.validate() }
        }
    }
    @Test fun nightActivationUsesAppliedDisplayConfigurationAndPowerSaveOnMain() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.nightSource })
            var mappings = 0; var configs = 0
            w.put(w.owner, "mapper", { w.assertMappingThread(); mappings++; w.nightMapper })
            w.readNightConfiguration = { configs++; w.nightConfiguration }
            // UiModeManager's configured schedule/mode and label fields are deliberately absent.
            for (saving in listOf(false, true)) for ((mask, expected) in listOf(0x00 to 1, 0x10 to 1, 0x20 to 2, 0x30 to 1)) {
                w.put(w.batteryController, "mPowerSave", saving)
                w.put(w.nightConfiguration, "uiMode", mask or 0x07)
                assertEquals(if (saving) 0 else expected, w.reader.capture(w.tile, 10).evaluate())
            }
            assertEquals(8, configs); assertEquals(8, mappings)
        }
    }
    @Test fun nightProjectionRejectsDifferentMapperUnreadyControllerAndMissingConfiguration() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.nightSource })
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            w.put(w.owner, "mapper", { w.nightMapper })
            w.put(w.batteryController, "mHasReceivedBattery", false)
            w.readNightConfiguration = { fail("uninitialized battery must fail before configuration read"); null }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            w.put(w.nightSource, "batteryController", Any())
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            w.put(w.nightSource, "batteryController", w.batteryController); w.put(w.batteryController, "mHasReceivedBattery", true)
            w.readNightConfiguration = { null }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            w.readNightConfiguration = { w.nightConfiguration }
            assertEquals(1, w.reader.capture(w.tile, 10).evaluate())
        }
    }
    @Test fun nightConfigurationFailureAndUserChangeNeverPublishAnActivation() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.nightSource })
            var mappings = 0
            w.put(w.owner, "mapper", { mappings++; w.nightMapper })
            val failure = IllegalStateException("original display configuration unavailable")
            w.readNightConfiguration = { throw failure }
            assertSame(failure, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
            assertEquals(0, mappings)
            w.readNightConfiguration = { w.put(w.owner, "user", 11); w.nightConfiguration }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            assertEquals(0, mappings)
            w.put(w.owner, "user", 10); w.readNightConfiguration = { w.nightConfiguration }
            val read = w.reader.capture(w.tile, 10)
            assertEquals(1, read.evaluate())
            w.put(w.tile, "qsTileViewModel", null)
            assertThrows(CapabilityUnavailable::class.java) { read.validate() }
        }
    }
    @Test fun hearingReadsOriginalCheckerAndMapperWithoutCreatingASecondCallbackFlow() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.hearingSource })
            val order = mutableListOf<String>()
            var active = false; var paired = false; var output: Any? = null
            w.readHearing = { method -> order += method; if (method == "isAnyActiveHearingDevice") active else paired }
            w.mapping = { _, data -> w.assertMappingThread(); output = data; w.mapped }
            for ((nextActive, nextPaired) in listOf(false to false, false to true, true to true, true to false)) {
                active = nextActive; paired = nextPaired
                val before = output
                assertEquals(2, w.reader.capture(w.tile, 10).evaluate())
                val result = requireNotNull(output)
                assertNotSame(before, result)
                assertEquals(active, result.javaClass.getField("isAnyActiveHearingDevice").getBoolean(result))
                assertEquals(paired, result.javaClass.getField("isAnyPairedHearingDevice").getBoolean(result))
                if (!optimized) assertSame(w.originalHearingModel, result)
            }
            assertEquals(List(4) { listOf("isAnyActiveHearingDevice", "isAnyPairedHearingDevice") }.flatten(), order)
        }
    }
    @Test fun hearingGetterAndMapperErrorsPreserveCauseAndChangedUserCannotPublish() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.hearingSource })
            var mappings = 0
            w.mapping = { _, _ -> mappings++; w.mapped }
            val failure = IllegalStateException("original hearing-device checker failure")
            for (failedMethod in listOf("isAnyActiveHearingDevice", "isAnyPairedHearingDevice")) {
                w.readHearing = { method -> if (method == failedMethod) throw failure else true }
                assertSame(failure, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
                assertEquals(0, mappings)
            }
            w.readHearing = { w.put(w.owner, "user", 11); true }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            assertEquals(0, mappings)
            w.put(w.owner, "user", 10); w.readHearing = { false }; w.mapping = { _, _ -> throw failure }
            assertSame(failure, assertThrows(IllegalStateException::class.java) { w.reader.capture(w.tile, 10).evaluate() })
            if (optimized) {
                w.put(w.hearingSource, "hearingDevicesChecker", null)
                assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            } else {
                w.put(w.hearingSource, "model", { null })
                assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            }
        }
    }
    @Test fun cancellingHearingReadRetainsOwnerUntilOriginalBlockingCheckerReturns() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.hearingSource })
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val exited = java.util.concurrent.CountDownLatch(1)
            w.readHearing = { method ->
                if (method == "isAnyActiveHearingDevice") {
                    entered.countDown()
                    try { check(release.await(5, TimeUnit.SECONDS)) } finally { exited.countDown() }
                }
                false
            }
            w.mapping = { _, _ -> fail("cancelled checker must not map"); w.mapped }
            val snapshot = w.reader.capture(w.tile, 10)
            val result = java.util.concurrent.FutureTask { snapshot.evaluate() }
            val caller = Thread(result, "hukori-hearing-read-test")
            caller.start()
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                w.calls.close()
                assertFalse(result.isDone); assertFalse(w.calls.idle); assertEquals(1, w.leases.get())
                assertEquals(1L, exited.count)
                release.countDown()
                val error = assertThrows(java.util.concurrent.ExecutionException::class.java) { result.get(5, TimeUnit.SECONDS) }
                assertTrue(error.cause is java.util.concurrent.CancellationException)
                assertTrue(exited.await(5, TimeUnit.SECONDS))
                assertTrue(w.calls.awaitClosed(2000)); assertEquals(0, w.leases.get())
            } finally {
                release.countDown(); caller.join(5000); assertFalse(caller.isAlive)
            }
        }
    }
    @Test fun rejectsUnreviewedSourceBeforeStartingItsFlow(): Unit = World().use { w ->
        w.put(w.owner, "tileDataInteractor", { Any() })
        assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
    }
    @Test fun internetActivationRunsThroughProductionSourceAndExactOriginalMapper() {
        for (optimized in listOf(false, true)) World(optimized).use { w ->
            w.put(w.owner, "tileDataInteractor", { w.assertDataThread(); w.internetSource })
            w.put(w.owner, "mapper", { w.assertMappingThread(); w.internetMapper })
            w.wifi.readNetwork = { user -> w.assertDataThread(); assertEquals(10, user); w.wifi.network }
            w.wifi.defaults(true, true)
            assertEquals(2, w.reader.capture(w.tile, 10).evaluate())
            w.wifi.defaults(false, false)
            assertEquals(1, w.reader.capture(w.tile, 10).evaluate())
            assertTrue(w.mainDispatches.get() >= 2)
        }
    }
    @Test fun internetProjectionRejectsDifferentMapperAndReplacedConnectivity() {
        World().use { w ->
            w.put(w.owner, "tileDataInteractor", { w.internetSource }); w.wifi.defaults(true, false)
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
            w.put(w.owner, "mapper", { w.internetMapper })
            w.wifi.transform = { w.put(w.internetSource, "connectivityRepository", null); w.wifi.model }
            assertThrows(CapabilityUnavailable::class.java) { w.reader.capture(w.tile, 10).evaluate() }
        }
    }

}
