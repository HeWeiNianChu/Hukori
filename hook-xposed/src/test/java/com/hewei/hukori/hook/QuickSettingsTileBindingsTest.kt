package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type

/** Executable exact-member fixtures. These are not claims of actual SystemUI behavior. */
class QuickSettingsTileBindingsTest {
    private val base = "com.android.systemui."
    private class Loader(parent: ClassLoader) : ClassLoader(parent) {
        fun defineBytes(name:String,bytes:ByteArray):Class<*> = defineClass(name,bytes,0,bytes.size)
        fun define(name: String, fields: List<Pair<String, String>>, methods: Map<String,String> = emptyMap(), parentName:String="java/lang/Object", before:Map<String,String> = emptyMap(),
            bodies:Map<String,org.objectweb.asm.MethodVisitor.(String)->Unit> = emptyMap()): Class<*> {
            val owner = name.replace('.', '/')
            val w = ClassWriter(ClassWriter.COMPUTE_MAXS)
            w.visit(V17, ACC_PUBLIC, owner, null, parentName, null)
            fields.forEach { (field, type) -> w.visitField(ACC_PUBLIC or (if(field=="sDependency") ACC_STATIC else 0),field,type,null,null).visitEnd() }
            w.visitMethod(ACC_PUBLIC,"<init>","()V",null,null).apply {
                visitCode(); visitVarInsn(ALOAD,0); visitMethodInsn(INVOKESPECIAL,parentName,"<init>","()V",false)
                visitInsn(RETURN); visitMaxs(0,0); visitEnd()
            }
            methods.forEach { (signature, field) ->
                val name = signature.substringBefore('('); val desc = signature.substring(name.length)
                w.visitMethod(ACC_PUBLIC,name,desc,null,null).apply {
                    visitCode()
                    before[signature]?.let { callback ->
                        visitVarInsn(ALOAD,0); visitFieldInsn(GETFIELD,owner,callback,"Ljava/lang/Runnable;")
                        visitMethodInsn(INVOKEINTERFACE,"java/lang/Runnable","run","()V",true)
                    }
                    visitVarInsn(ALOAD,0)
                    if (field.isEmpty()) {
                        visitInsn(DUP); visitFieldInsn(GETFIELD,owner,"calls","I"); visitInsn(ICONST_1); visitInsn(IADD)
                        visitFieldInsn(PUTFIELD,owner,"calls","I"); visitInsn(RETURN)
                    } else {
                        visitFieldInsn(GETFIELD,owner,field,fields.single { it.first==field }.second)
                        visitInsn(Type.getReturnType(desc).getOpcode(IRETURN))
                    }
                    visitMaxs(0,0); visitEnd()
                }
            }
            bodies.forEach { (signature, body) ->
                val name = signature.substringBefore('('); val desc = signature.substring(name.length)
                w.visitMethod(ACC_PUBLIC, name, desc, null, null).apply {
                    visitCode(); body(owner); visitMaxs(0, 0); visitEnd()
                }
            }
            w.visitEnd(); val data=w.toByteArray(); return defineClass(name,data,0,data.size)
        }
    }
    private fun Loader.actionEnum(): Class<*> {
        val owner = "com/android/systemui/qs/tiles/base/shared/model/QSTileState$" + "UserAction"
        val w=ClassWriter(ClassWriter.COMPUTE_MAXS)
        w.visit(V17, ACC_PUBLIC or ACC_FINAL or ACC_ENUM,owner,null,"java/lang/Enum",null)
        w.visitField(ACC_PUBLIC or ACC_STATIC or ACC_FINAL or ACC_ENUM,"CLICK","L$owner;",null,null).visitEnd()
        w.visitMethod(ACC_PRIVATE,"<init>","(Ljava/lang/String;I)V",null,null).apply {
            visitCode();visitVarInsn(ALOAD,0);visitVarInsn(ALOAD,1);visitVarInsn(ILOAD,2)
            visitMethodInsn(INVOKESPECIAL,"java/lang/Enum","<init>","(Ljava/lang/String;I)V",false);visitInsn(RETURN);visitMaxs(0,0);visitEnd()
        }
        w.visitMethod(ACC_STATIC,"<clinit>","()V",null,null).apply {
            visitCode();visitTypeInsn(NEW,owner);visitInsn(DUP);visitLdcInsn("CLICK");visitInsn(ICONST_0)
            visitMethodInsn(INVOKESPECIAL,owner,"<init>","(Ljava/lang/String;I)V",false)
            visitFieldInsn(PUTSTATIC,owner,"CLICK","L$owner;");visitInsn(RETURN);visitMaxs(0,0);visitEnd()
        }
        w.visitMethod(ACC_PUBLIC or ACC_STATIC,"values","()[L$owner;",null,null).apply {
            visitCode();visitInsn(ICONST_1);visitTypeInsn(ANEWARRAY,owner);visitInsn(DUP);visitInsn(ICONST_0)
            visitFieldInsn(GETSTATIC,owner,"CLICK","L$owner;");visitInsn(AASTORE);visitInsn(ARETURN);visitMaxs(0,0);visitEnd()
        }
        w.visitEnd();val bytes=w.toByteArray();return defineBytes(owner.replace('/','.'),bytes)
    }
    private fun Loader.customModelTypes() {
        define("android.os.UserHandle",listOf("identifier" to "I"),mapOf("getIdentifier()I" to "identifier"))
        define("android.content.ComponentName",listOf("packageName" to "Ljava/lang/String;", "className" to "Ljava/lang/String;"),
            mapOf("getPackageName()Ljava/lang/String;" to "packageName", "getClassName()Ljava/lang/String;" to "className"))
        val config = base+"qs.tiles.base.shared.model.QSTileConfig"
        val state = base+"qs.tiles.base.shared.model.QSTileState"
        val activation = state+"$"+"ActivationState"
        val data = base+"qs.tiles.impl.custom.domain.model.CustomTileDataModel"
        val mapper = base+"qs.tiles.impl.custom.ui.mapper.CustomTileMapper"
        val source = base+"qs.tiles.impl.custom.domain.interactor.CustomTileDataInteractor"
        val interactor = base+"qs.tiles.impl.custom.domain.interactor.CustomTileInteractor"
        val tileName = "android.service.quicksettings.Tile"
        fun desc(name:String) = "L${name.replace('.', '/')};"
        define(config,emptyList())
        define(tileName,emptyList())
        define(interactor,listOf("tile" to desc(tileName), "currentUser" to "Landroid/os/UserHandle;", "toggleable" to "Ljava/lang/Boolean;", "onToggle" to "Ljava/lang/Runnable;"),
            mapOf("getTile(Landroid/os/UserHandle;)${desc(tileName)}" to "tile", "isTileToggleable(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;" to "toggleable"),
            before = mapOf("isTileToggleable(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;" to "onToggle"))
        val service = base + "qs.tiles.impl.custom.domain.interactor.CustomTileServiceInteractor"
        val defaults = base + "qs.tiles.impl.custom.data.repository.CustomTileDefaultsRepositoryImpl"
        val defaultData = base + "qs.tiles.impl.custom.data.model.CustomTileDefaults"
        val manager = base + "qs.external.TileServiceManager"
        val services = base + "qs.external.TileServices"
        define("android.content.pm.ApplicationInfo", listOf("uid" to "I", "sourceDir" to "Ljava/lang/String;", "splitSourceDirs" to "[Ljava/lang/String;"))
        define("android.content.pm.PackageInfo", listOf("packageName" to "Ljava/lang/String;", "version" to "J", "firstInstallTime" to "J",
            "lastUpdateTime" to "J", "applicationInfo" to "Landroid/content/pm/ApplicationInfo;"), mapOf("getLongVersionCode()J" to "version"))
        define("android.content.pm.PackageManager", listOf("info" to "Landroid/content/pm/PackageInfo;"),
            mapOf("getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;" to "info"))
        define("android.content.Context", listOf("user" to "I", "packages" to "Landroid/content/pm/PackageManager;", "userContext" to "Landroid/content/Context;"),
            mapOf("getUserId()I" to "user", "getPackageManager()Landroid/content/pm/PackageManager;" to "packages",
                "createContextAsUser(Landroid/os/UserHandle;I)Landroid/content/Context;" to "userContext"))
        define("android.graphics.drawable.Icon", listOf("type" to "I", "resPackage" to "Ljava/lang/String;", "resId" to "I"),
            mapOf("getType()I" to "type", "getResPackage()Ljava/lang/String;" to "resPackage", "getResId()I" to "resId"))
        define(manager, listOf("pending" to "Z", "started" to "Z", "onPending" to "Ljava/lang/Runnable;"),
            mapOf("hasPendingBind()Z" to "pending", "isLifecycleStarted()Z" to "started"), before = mapOf("hasPendingBind()Z" to "onPending"))
        define(services, listOf("mServices" to "Ljava/util/Map;"))
        define(service, listOf("currentUser" to "Landroid/os/UserHandle;", "tileServiceManager" to desc(manager),
            "tileServices" to desc(services), "tileReceivingInterface" to "Ljava/lang/Object;", "ids" to "Lkotlinx/coroutines/flow/Flow;"),
            mapOf("getCallingAppIds()Lkotlinx/coroutines/flow/Flow;" to "ids"))
        define(defaultData, emptyList())
        define(defaultData + "$" + "Result", listOf("icon" to "Landroid/graphics/drawable/Icon;", "label" to "Ljava/lang/CharSequence;"),
            parentName = defaultData.replace('.', '/'))
        define(defaults + "$" + "DefaultsResult", listOf("user" to "Landroid/os/UserHandle;", "data" to desc(defaultData)))
        define(defaults + "$" + "DefaultsRequest", listOf("user" to "Landroid/os/UserHandle;", "componentName" to "Landroid/content/ComponentName;"))
        define(defaults, listOf("defaults" to "Lkotlinx/coroutines/flow/SharedFlow;", "defaultsRequests" to "Lkotlinx/coroutines/flow/MutableSharedFlow;",
            "context" to "Landroid/content/Context;", "backgroundDispatcher" to "Lkotlinx/coroutines/CoroutineDispatcher;", "fresh" to desc(defaultData), "onLoad" to "Ljava/lang/Runnable;"),
            mapOf("loadDefaults(Landroid/os/UserHandle;Landroid/content/ComponentName;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;" to "fresh"),
            before = mapOf("loadDefaults(Landroid/os/UserHandle;Landroid/content/ComponentName;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;" to "onLoad"))
        define(source,listOf("customTileInteractor" to desc(interactor), "serviceInteractor" to desc(service), "defaultsRepository" to desc(defaults),
            "mutableUserFlow" to "Lkotlinx/coroutines/flow/MutableStateFlow;", "bindingFlow" to "Lkotlinx/coroutines/flow/SharedFlow;"))
        define(activation,listOf("legacyState" to "I"),mapOf("getLegacyState()I" to "legacyState"))
        define(state,listOf("activationState" to desc(activation)),mapOf("getActivationState()${desc(activation)}" to "activationState"))
        define(data,listOf("user" to "Landroid/os/UserHandle;", "componentName" to "Landroid/content/ComponentName;", "tile" to desc(tileName),
            "isToggleable" to "Z", "callingAppUid" to "I", "hasPendingBind" to "Z", "defaultTileIcon" to "Landroid/graphics/drawable/Icon;", "defaultTileLabel" to "Ljava/lang/CharSequence;"),
            mapOf("getUser()Landroid/os/UserHandle;" to "user", "getComponentName()Landroid/content/ComponentName;" to "componentName",
                "getTile()${desc(tileName)}" to "tile"), bodies = mapOf(
                "copy(Landroid/os/UserHandle;Landroid/content/ComponentName;${desc(tileName)}ZIZLjava/lang/CharSequence;Landroid/graphics/drawable/Icon;)${desc(data)}" to { owner ->
                    visitTypeInsn(NEW, owner); visitInsn(DUP); visitMethodInsn(INVOKESPECIAL, owner, "<init>", "()V", false)
                    val copied = listOf("user" to "Landroid/os/UserHandle;", "componentName" to "Landroid/content/ComponentName;",
                        "tile" to desc(tileName), "isToggleable" to "Z", "callingAppUid" to "I", "hasPendingBind" to "Z",
                        "defaultTileLabel" to "Ljava/lang/CharSequence;", "defaultTileIcon" to "Landroid/graphics/drawable/Icon;")
                    copied.forEachIndexed { i, (name, descriptor) ->
                        visitInsn(DUP); visitVarInsn(Type.getType(descriptor).getOpcode(ILOAD), i + 1); visitFieldInsn(PUTFIELD, owner, name, descriptor)
                    }
                    visitInsn(ARETURN)
                },
                "<init>(Landroid/os/UserHandle;Landroid/content/ComponentName;${desc(tileName)}ZIZLjava/lang/CharSequence;Landroid/graphics/drawable/Icon;)V" to { owner ->
                    visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                    val copied = listOf("user" to "Landroid/os/UserHandle;", "componentName" to "Landroid/content/ComponentName;",
                        "tile" to desc(tileName), "isToggleable" to "Z", "callingAppUid" to "I", "hasPendingBind" to "Z",
                        "defaultTileLabel" to "Ljava/lang/CharSequence;", "defaultTileIcon" to "Landroid/graphics/drawable/Icon;")
                    copied.forEachIndexed { i, (name, descriptor) ->
                        visitVarInsn(ALOAD, 0); visitVarInsn(Type.getType(descriptor).getOpcode(ILOAD), i + 1); visitFieldInsn(PUTFIELD, owner, name, descriptor)
                    }
                    visitInsn(RETURN)
                }))
        val mapping = "map(${desc(config)}${desc(data)})${desc(state)}"
        define(mapper,listOf("mappedState" to desc(state), "onMap" to "Ljava/lang/Runnable;", "seenData" to desc(data)),
            bodies = mapOf(mapping to { owner ->
                visitVarInsn(ALOAD, 0); visitVarInsn(ALOAD, 2); visitFieldInsn(PUTFIELD, owner, "seenData", desc(data))
                visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "onMap", "Ljava/lang/Runnable;")
                visitMethodInsn(INVOKEINTERFACE, "java/lang/Runnable", "run", "()V", true)
                visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "mappedState", desc(state)); visitInsn(ARETURN)
            }))
        define(base+"qs.tiles.base.ui.viewmodel.QSTileViewModelImpl",listOf(
            "tileData" to "Lkotlinx/coroutines/flow/SharedFlow;", "mapper" to "Lkotlin/jvm/functions/Function0;",
            "tileDataInteractor" to "Lkotlin/jvm/functions/Function0;", "config" to desc(config)),
            mapOf("getConfig()${desc(config)}" to "config"))
    }
    private data class CustomWorld(val world:World,val tile:Any,val data:Any,val flow:MutableStateFlow<Any?>,
        val mapper:Any,val mapped:Any,val host:Any,val config:Any,val owner:Any,val source:Any,val interactor:Any,val sources:CustomSources)
    private data class CustomSources(val service: Any, val manager: Any, val registered: MutableMap<Any,Any>, val receiver: Any,
        val uid: MutableStateFlow<Int>, val defaults: MutableStateFlow<Any?>, val requests: MutableStateFlow<Any?>,
        val defaultData: Any, val result: Any, val request: Any, val icon: Any)
    private fun customWorld():CustomWorld {
        val w=world(modern=true,custom=true)
        val user=w.loader.loadClass("android.os.UserHandle").getConstructor().newInstance().also { put(it,"identifier",0) }
        val component=w.loader.loadClass("android.content.ComponentName").getConstructor().newInstance().also {
            put(it,"packageName","com.example"); put(it,"className","com.example.Tile")
        }
        val committed=w.loader.loadClass("android.service.quicksettings.Tile").getConstructor().newInstance()
        val interactor=w.loader.instance("qs.tiles.impl.custom.domain.interactor.CustomTileInteractor","tile" to committed, "currentUser" to user, "toggleable" to false, "onToggle" to Runnable {})
        val ids = MutableStateFlow(10042)
        val receiver = Any()
        val manager = w.loader.instance("qs.external.TileServiceManager", "pending" to false, "started" to true, "onPending" to Runnable {})
        val registered = mutableMapOf(receiver to manager)
        val services = w.loader.instance("qs.external.TileServices", "mServices" to registered)
        val service = w.loader.instance("qs.tiles.impl.custom.domain.interactor.CustomTileServiceInteractor", "currentUser" to user,
            "tileServiceManager" to manager, "tileServices" to services, "tileReceivingInterface" to receiver, "ids" to ids)
        val icon = w.loader.loadClass("android.graphics.drawable.Icon").getConstructor().newInstance()
        put(icon, "type", 2); put(icon, "resPackage", "com.example"); put(icon, "resId", 1)
        val defaultData = w.loader.instance("qs.tiles.impl.custom.data.model.CustomTileDefaults$" + "Result", "icon" to icon, "label" to "Example")
        val result = w.loader.instance("qs.tiles.impl.custom.data.repository.CustomTileDefaultsRepositoryImpl$" + "DefaultsResult", "user" to user, "data" to defaultData)
        val request = w.loader.instance("qs.tiles.impl.custom.data.repository.CustomTileDefaultsRepositoryImpl$" + "DefaultsRequest", "user" to user, "componentName" to component)
        val defaults = MutableStateFlow<Any?>(result)
        val requests = MutableStateFlow<Any?>(request)
        fun android(name: String) = w.loader.loadClass(name).getConstructor().newInstance()
        val app = android("android.content.pm.ApplicationInfo")
        put(app, "uid", 10042); put(app, "sourceDir", "/data/app/example/base.apk")
        val info = android("android.content.pm.PackageInfo")
        put(info, "packageName", "com.example"); put(info, "version", 1L); put(info, "applicationInfo", app)
        put(info, "firstInstallTime", 10L); put(info, "lastUpdateTime", 20L)
        val packages = android("android.content.pm.PackageManager"); put(packages, "info", info)
        val context = android("android.content.Context"); put(context, "packages", packages); put(context, "userContext", context)
        val defaultRepository = w.loader.instance("qs.tiles.impl.custom.data.repository.CustomTileDefaultsRepositoryImpl", "defaults" to defaults, "defaultsRequests" to requests,
            "context" to context, "backgroundDispatcher" to Dispatchers.Unconfined, "fresh" to defaultData, "onLoad" to Runnable {})
        val source=w.loader.instance("qs.tiles.impl.custom.domain.interactor.CustomTileDataInteractor","customTileInteractor" to interactor,
            "serviceInteractor" to service, "defaultsRepository" to defaultRepository)
        val sources = CustomSources(service, manager, registered, receiver, ids, defaults, requests, defaultData, result, request, icon)
        val dataProvider:()->Any = { source }
        val data=w.loader.instance("qs.tiles.impl.custom.domain.model.CustomTileDataModel","user" to user,"componentName" to component,"tile" to committed,
            "callingAppUid" to 10042, "hasPendingBind" to false, "defaultTileIcon" to icon, "defaultTileLabel" to "Example")
        val flow=MutableStateFlow<Any?>(data)
        val activation=w.loader.instance("qs.tiles.base.shared.model.QSTileState$"+"ActivationState","legacyState" to 1)
        val mapped=w.loader.instance("qs.tiles.base.shared.model.QSTileState","activationState" to activation)
        val mapper=w.loader.instance("qs.tiles.impl.custom.ui.mapper.CustomTileMapper","mappedState" to mapped,"onMap" to Runnable {})
        val config=w.loader.instance("qs.tiles.base.shared.model.QSTileConfig")
        val provider:()->Any = { mapper }
        val owner=w.loader.instance("qs.tiles.base.ui.viewmodel.QSTileViewModelImpl","tileData" to flow,"mapper" to provider,"tileDataInteractor" to dataProvider,"config" to config)
        val tile=w.loader.instance("qs.tiles.base.ui.viewmodel.QSTileViewModelAdapter","tileSpec" to "custom(com.example/.Tile)",
            "state" to w.loader.instance("plugins.qs.QSTile$"+"State","state" to 2),"currentTileUser" to 0,"qsTileViewModel" to owner)
        val host=w.loader.instance("qs.QSTileHost","tiles" to listOf(tile),"mCurrentUser" to 0)
        w.roots["host"]=host
        return CustomWorld(w,tile,data,flow,mapper,mapped,host,config,owner,source,interactor,sources)
    }
    private fun put(value:Any,name:String,data:Any?)=value.javaClass.getField(name).set(value,data)
    private fun Loader.instance(name:String,vararg fields:Pair<String,Any?>):Any = loadClass(base+name).getConstructor().newInstance().also { obj -> fields.forEach { put(obj,it.first,it.second) } }
    private data class World(val loader:Loader,val roots:MutableMap<String,Any>,val binding:QuickSettingsTileBindings,val application:Array<Any?>)
    private fun world(click:String="()V", modern:Boolean=false, custom:Boolean=false):World {
        val loader=Loader(javaClass.classLoader!!)
        val dep=loader.define(base+"Dependency",listOf("sDependency" to "Lcom/android/systemui/Dependency;","mDependencies" to "Ljava/util/Map;"))
        loader.define(base+"plugins.qs.QSTile\$State",listOf("state" to "I"))
        val identityFields = if (modern) listOf("currentTileUser" to "I", "destroyed" to "Z", "defaultReady" to "Z") else emptyList()
        val identityMethods = if (modern) mapOf("getCurrentTileUser()I" to "currentTileUser", "isDestroyed()Z" to "destroyed", "isTileReady()Z" to "defaultReady") else emptyMap()
        loader.define(base+"plugins.qs.QSTile",listOf("tileSpec" to "Ljava/lang/String;","state" to "Lcom/android/systemui/plugins/qs/QSTile\$State;","calls" to "I") + identityFields,mapOf(
            "getTileSpec()Ljava/lang/String;" to "tileSpec","getState()Lcom/android/systemui/plugins/qs/QSTile\$State;" to "state","click$click" to "") + identityMethods)
        if (modern) {
            loader.actionEnum()
            loader.define(base+"qs.tiles.base.ui.viewmodel.QSTileViewModelAdapter", listOf("ready" to "Z", "clickSupported" to "Z", "qsTileViewModel" to "Ljava/lang/Object;"),
                mapOf("isTileReady()Z" to "ready", "isActionSupported(Lcom/android/systemui/qs/tiles/base/shared/model/QSTileState\$UserAction;)Z" to "clickSupported"),
                "com/android/systemui/plugins/qs/QSTile")
        }
        if (custom) loader.customModelTypes()
        loader.define(base+"qs.external.CustomTile",listOf("user" to "I"),mapOf("getUser()I" to "user"),"com/android/systemui/plugins/qs/QSTile")
        loader.define(base+"qs.QSTileHost",listOf("tiles" to "Ljava/util/Collection;","mCurrentUser" to "I"),mapOf("getTiles()Ljava/util/Collection;" to "tiles"))
        loader.define(base+"qs.pipeline.domain.model.TileModel",listOf("tile" to "Lcom/android/systemui/plugins/qs/QSTile;"))
        loader.define(base+"qs.pipeline.domain.interactor.CurrentTilesInteractorImpl",listOf("currentTiles" to "Lkotlinx/coroutines/flow/StateFlow;","userId" to "Lkotlinx/coroutines/flow/StateFlow;"))
        loader.define(base+"qs.QSHostAdapter",listOf("interactor" to "Lcom/android/systemui/qs/pipeline/domain/interactor/CurrentTilesInteractorImpl;","useNewHost" to "Z","qsTileHost" to "Lcom/android/systemui/qs/QSTileHost;"))
        loader.define(base+"application.impl.SystemUIApplicationImpl",listOf("mServices" to "Ljava/util/concurrent/atomic/AtomicReference;"))
        loader.define(base+"qs.pipeline.domain.startable.QSPipelineCoreStartable",listOf("currentTilesInteractor" to "Lcom/android/systemui/qs/pipeline/domain/interactor/CurrentTilesInteractorImpl;"))
        val roots=linkedMapOf<String,Any>()
        val application=arrayOfNulls<Any>(1)
        dep.getField("sDependency").set(null,loader.instance("Dependency","mDependencies" to roots))
        return World(loader,roots,QuickSettingsTileBindings(SystemBarMembers(loader)) { application[0] },application)
    }
    private fun World.tile(spec:String,state:Int)=loader.instance("plugins.qs.QSTile","tileSpec" to spec,"state" to loader.instance("plugins.qs.QSTile\$State","state" to state))
    @Test fun legacyExactSpecUserAndEveryKnownStateAreReadFromTheLiveHost() {
        val w=world(); val tile=w.tile("wifi",2)
        val host=w.loader.instance("qs.QSTileHost","tiles" to listOf(tile),"mCurrentUser" to 0);w.roots["host"]=host
        for (state in 0..2) { put(tile,"state",w.loader.instance("plugins.qs.QSTile\$State","state" to state)); assertEquals(state,w.binding.read(0,"wifi")) }
        w.binding.click(0,"wifi");assertEquals(1,tile.javaClass.getField("calls").getInt(tile))
        assertThrows(CapabilityUnavailable::class.java) { w.binding.read(0,"WiFi") }
        put(host,"mCurrentUser",10)
        assertThrows(IllegalStateException::class.java) { w.binding.click(0,"wifi") }
        assertEquals(1,tile.javaClass.getField("calls").getInt(tile))
    }
    @Test fun pipelineReReadsTheStateFlowAndRejectsDuplicatesAndUnknownValues() {
        val w=world("(Landroid/view/View;)V");val first=w.tile("wifi",1);val second=w.tile("wifi",2)
        val rows=MutableStateFlow(listOf(w.loader.instance("qs.pipeline.domain.model.TileModel","tile" to first)))
        val users=MutableStateFlow(0)
        w.roots["current"]=w.loader.instance("qs.pipeline.domain.interactor.CurrentTilesInteractorImpl","currentTiles" to rows,"userId" to users)
        assertEquals(1,w.binding.read(0,"wifi"))
        rows.value=listOf(w.loader.instance("qs.pipeline.domain.model.TileModel","tile" to second));assertEquals(2,w.binding.read(0,"wifi"))
        w.binding.click(0,"wifi");assertEquals(1,second.javaClass.getField("calls").getInt(second))
        rows.value=rows.value+rows.value
        assertThrows(CapabilityUnavailable::class.java) { w.binding.click(0,"wifi") }
        rows.value=rows.value.take(1);put(second,"state",w.loader.instance("plugins.qs.QSTile\$State","state" to 7))
        assertThrows(CapabilityUnavailable::class.java) { w.binding.read(0,"wifi") }
        users.value=10;assertThrows(IllegalStateException::class.java) { w.binding.read(0,"wifi") }
        w.roots.clear();assertThrows(CapabilityUnavailable::class.java) { w.binding.read(0,"wifi") }
    }
    @Test fun adapterFlagKeepsTheSelectedLegacyDelegateEvenWhenAnotherPipelineExists() {
        val w=world();val legacy=w.loader.instance("qs.QSTileHost","tiles" to listOf(w.tile("wifi",1)),"mCurrentUser" to 0)
        val pipeline=w.loader.instance("qs.pipeline.domain.interactor.CurrentTilesInteractorImpl","currentTiles" to MutableStateFlow(listOf(w.loader.instance("qs.pipeline.domain.model.TileModel","tile" to w.tile("wifi",2)))),"userId" to MutableStateFlow(0))
        val adapter=w.loader.instance("qs.QSHostAdapter","interactor" to pipeline,"useNewHost" to false,"qsTileHost" to legacy)
        w.roots["adapter"]=adapter;w.roots["pipeline"]=pipeline
        assertEquals(1,w.binding.read(0,"wifi"))
        put(adapter,"useNewHost",true);assertEquals(2,w.binding.read(0,"wifi"))
    }
    @Test fun relocatedApplicationRegistryReachesTheActualPipelineStartable() {
        val w=world();val tile=w.tile("wifi",2)
        val current=w.loader.instance("qs.pipeline.domain.interactor.CurrentTilesInteractorImpl",
            "currentTiles" to MutableStateFlow(listOf(w.loader.instance("qs.pipeline.domain.model.TileModel","tile" to tile))),"userId" to MutableStateFlow(0))
        val startable=w.loader.instance("qs.pipeline.domain.startable.QSPipelineCoreStartable","currentTilesInteractor" to current)
        val registry=java.util.concurrent.atomic.AtomicReference(arrayOf(startable))
        w.application[0]=w.loader.instance("application.impl.SystemUIApplicationImpl","mServices" to registry)
        assertEquals(2,w.binding.read(0,"wifi"));w.binding.click(0,"wifi")
        assertEquals(1,tile.javaClass.getField("calls").getInt(tile))
        registry.set(emptyArray());assertThrows(CapabilityUnavailable::class.java) { w.binding.read(0,"wifi") }
    }

    @Test fun aNewHostUserCannotAuthorizeACustomTileFromThePreviousUser() {
        val w=world();val spec="custom(com.example/.Tile)"
        val tile=w.loader.instance("qs.external.CustomTile","tileSpec" to spec,"user" to 0,
            "state" to w.loader.instance("plugins.qs.QSTile\$State","state" to 2))
        w.roots["current"]=w.loader.instance("qs.pipeline.domain.interactor.CurrentTilesInteractorImpl",
            "currentTiles" to MutableStateFlow(listOf(w.loader.instance("qs.pipeline.domain.model.TileModel","tile" to tile))),
            "userId" to MutableStateFlow(10))
        assertThrows(IllegalStateException::class.java) { w.binding.click(10,spec) }
        assertThrows(IllegalStateException::class.java) { w.binding.read(10,spec) }
        assertEquals(0,tile.javaClass.getField("calls").getInt(tile))
        put(tile,"user",10);w.binding.click(10,spec)
        assertEquals(1,tile.javaClass.getField("calls").getInt(tile))
    }

    @Test fun modernTileIdentityRejectsPreviousUserAndDestroyedObjects() {
        val w=world(modern=true); val tile=w.tile("wifi",2)
        w.roots["host"]=w.loader.instance("qs.QSTileHost","tiles" to listOf(tile),"mCurrentUser" to 10)
        assertThrows(CapabilityUnavailable::class.java) { w.binding.read(10,"wifi") }
        assertThrows(CapabilityUnavailable::class.java) { w.binding.click(10,"wifi") }
        assertEquals(0,tile.javaClass.getField("calls").getInt(tile))
        put(tile,"currentTileUser",10)
        // The generic interface's default readiness false is not the adapter null-state contract.
        assertEquals(2,w.binding.read(10,"wifi")); w.binding.click(10,"wifi")
        put(tile,"destroyed",true)
        assertThrows(CapabilityUnavailable::class.java) { w.binding.read(10,"wifi") }
        assertThrows(CapabilityUnavailable::class.java) { w.binding.click(10,"wifi") }
        assertEquals(1,tile.javaClass.getField("calls").getInt(tile))
    }

    @Test fun modernAdapterInitialDefaultActiveIsNotARealStateOrClickSubmission() {
        val w=world(modern=true)
        val tile=w.loader.instance("qs.tiles.base.ui.viewmodel.QSTileViewModelAdapter","tileSpec" to "wifi",
            "state" to w.loader.instance("plugins.qs.QSTile\$State","state" to 2),"currentTileUser" to 0)
        w.roots["host"]=w.loader.instance("qs.QSTileHost","tiles" to listOf(tile),"mCurrentUser" to 0)
        assertThrows(CapabilityUnavailable::class.java) { w.binding.read(0,"wifi") }
        assertThrows(CapabilityUnavailable::class.java) { w.binding.click(0,"wifi") }
        assertEquals(0,tile.javaClass.getField("calls").getInt(tile))
        put(tile,"ready",true)
        // A non-null adapter cache still does not establish a running/current data source.
        assertThrows(CapabilityUnavailable::class.java) { w.binding.read(0,"wifi") }
        assertThrows(CapabilityUnavailable::class.java) { w.binding.click(0,"wifi") }
        assertEquals(0,tile.javaClass.getField("calls").getInt(tile))
        put(tile,"clickSupported",true)
        // A ready adapter is insufficient: this fixture has no verified original pipeline.
        w.binding.prepareClickBindings()
        assertThrows(CapabilityUnavailable::class.java) { w.binding.click(0,"wifi") }
        assertEquals(0,tile.javaClass.getField("calls").getInt(tile))
        put(tile,"state",null)
        assertThrows(CapabilityUnavailable::class.java) { w.binding.read(0,"wifi") }
    }

    @Test fun modernCustomReadsUserTaggedMappedDataWithoutLegacyUserMethodOrReadyState() {
        val c=customWorld()
        var mappings=0
        put(c.mapper,"onMap",Runnable { mappings++ })
        val request=c.world.binding.prepareRead(0,"custom(com.example/.Tile)")
        assertEquals(0,mappings) // Preparation on main must not invoke the worker-only mapper.
        assertEquals(1,request.evaluate()) // The adapter's stale/default state was ACTIVE (2).
        request.validate!!.invoke()
        assertEquals(1,mappings)
        assertEquals(0,c.tile.javaClass.getField("calls").getInt(c.tile))
        assertEquals(0,c.flow.subscriptionCount.value) // No second binding or user-input consumer.
    }

    private fun CustomWorld.defaultRepository(): Any = source.javaClass.getField("defaultsRepository").get(source)
    private fun CustomWorld.newDefaults(resource: Int, text: String = "Current label"): Any {
        val icon = world.loader.loadClass("android.graphics.drawable.Icon").getConstructor().newInstance()
        put(icon, "type", 2); put(icon, "resPackage", "com.example"); put(icon, "resId", resource)
        return world.loader.instance("qs.tiles.impl.custom.data.model.CustomTileDefaults$" + "Result", "icon" to icon, "label" to text)
    }
    @Test fun modernCustomRefreshesPackageDefaultsWithoutChangingSharedTileOrFlows() {
        val c = customWorld(); val current = c.newDefaults(99)
        val repository = c.defaultRepository(); put(repository, "fresh", current)
        var reads = 0; put(repository, "onLoad", Runnable { reads++ })
        put(c.mapper, "onMap", Runnable {
            val projected = c.mapper.javaClass.getField("seenData").get(c.mapper)
            assertNotSame(c.data, projected)
            for (field in listOf("user", "componentName", "tile", "isToggleable", "callingAppUid", "hasPendingBind")) {
                assertEquals(field, c.data.javaClass.getField(field).get(c.data), projected.javaClass.getField(field).get(projected))
            }
            assertSame(current.javaClass.getField("icon").get(current), projected.javaClass.getField("defaultTileIcon").get(projected))
            assertEquals("Current label", projected.javaClass.getField("defaultTileLabel").get(projected))
        })
        assertEquals(1, c.world.binding.read(0, "custom(com.example/.Tile)")); assertEquals(2, reads)
        assertSame(c.data, c.flow.value); assertSame(c.sources.icon, c.data.javaClass.getField("defaultTileIcon").get(c.data))
        assertEquals(0, c.flow.subscriptionCount.value); assertEquals(0, c.sources.defaults.subscriptionCount.value)
        assertEquals(0, c.sources.requests.subscriptionCount.value); assertTrue(c.world.binding.idle)
    }
    @Test fun modernCustomRejectsPackageChangesDuringMapperEvenWithUnchangedSharedReplay() {
        val c = customWorld(); val repository = c.defaultRepository()
        put(repository, "fresh", c.newDefaults(1))
        put(c.mapper, "onMap", Runnable { put(repository, "fresh", c.newDefaults(2)) })
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
        assertSame(c.data, c.flow.value); assertTrue(c.world.binding.idle)
    }
    @Test fun modernCustomRejectsPackageReplacedDuringMappingWithSameIconAndLabel() {
        val c = customWorld(); val repository = c.defaultRepository()
        val context = repository.javaClass.getField("context").get(repository)
        val packages = context.javaClass.getField("packages").get(context)
        val info = packages.javaClass.getField("info").get(packages)
        put(c.mapper, "onMap", Runnable { put(info, "lastUpdateTime", 21L) })
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
        assertTrue(c.world.binding.idle); assertSame(c.data, c.flow.value)
    }
    @Test fun modernCustomPackageIdentityRejectsForeignUserUnknownPackageAndOversizedSplits() {
        for (change in 0..2) {
            val c = customWorld(); val repository = c.defaultRepository()
            val context = repository.javaClass.getField("context").get(repository)
            val packages = context.javaClass.getField("packages").get(context)
            val info = packages.javaClass.getField("info").get(packages)
            val app = info.javaClass.getField("applicationInfo").get(info)
            when (change) {
                0 -> put(context, "user", 10)
                1 -> put(info, "packageName", "another.app")
                2 -> put(app, "splitSourceDirs", Array(129) { "/data/app/split$it.apk" })
            }
            assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
            assertTrue(c.world.binding.idle)
        }
    }
    @Test fun modernCustomFreshDefaultsPreserveErrorsAndOriginalExceptions() {
        val c = customWorld(); val repository = c.defaultRepository()
        put(repository, "fresh", c.world.loader.instance("qs.tiles.impl.custom.data.model.CustomTileDefaults"))
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
        val error = SecurityException("package denied")
        put(repository, "onLoad", Runnable { throw error })
        assertSame(error, assertThrows(SecurityException::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") })
        assertTrue(c.world.binding.idle); assertEquals(0, c.flow.subscriptionCount.value)
    }
    @Test fun modernCustomFreshDefaultsCheckRepositoryDispatcherAndResultIdentity() {
        for (change in 0..4) {
            val c = customWorld(); val repository = c.defaultRepository(); val fresh = c.newDefaults(1)
            put(repository, "fresh", fresh)
            val icon = fresh.javaClass.getField("icon").get(fresh)
            when (change) {
                0 -> put(repository, "onLoad", Runnable { put(c.source, "defaultsRepository", null) })
                1 -> put(repository, "onLoad", Runnable { put(repository, "backgroundDispatcher", Dispatchers.Default) })
                2 -> put(icon, "type", 1)
                3 -> put(icon, "resId", 0)
                4 -> put(fresh, "label", null)
            }
            assertThrows("change=$change", CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
            assertTrue(c.world.binding.idle)
        }
    }
    @Test fun modernCustomDefaultReadTimeoutKeepsGenerationUntilOriginalOperationExits() {
        val c = customWorld(); val repository = c.defaultRepository()
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val leases = java.util.concurrent.atomic.AtomicInteger()
        val calls = QuickSettingsForeignCalls(SystemBarMembers(c.world.loader), { leases.incrementAndGet(); AutoCloseable { leases.decrementAndGet() } })
        put(repository, "backgroundDispatcher", Dispatchers.Default)
        put(repository, "onLoad", Runnable { entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) })
        try {
            val reader = QuickSettingsCustomDefaults(SystemBarMembers(c.world.loader), calls)
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<Any> { reader.capture(c.source, c.data, 1000) }
                assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(assertThrows(java.util.concurrent.ExecutionException::class.java) { result.get(3, java.util.concurrent.TimeUnit.SECONDS) }.cause is java.util.concurrent.TimeoutException)
                calls.close(); assertFalse(calls.idle); assertEquals(1, leases.get()); assertFalse(calls.awaitClosed(1))
                release.countDown(); assertTrue(calls.awaitClosed(2000)); assertEquals(0, leases.get())
            } finally { release.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)) }
        } finally { release.countDown(); calls.close(); assertTrue(calls.awaitClosed(2000)) }
    }

    @Test fun modernCustomFirstReadUsesWarmedCanonicalSourcesWithoutViewModelReplay() {
        for (empty in listOf(false, true)) {
            val c = customWorld(); c.flow.value = null
            if (empty) put(c.owner, "tileData", kotlinx.coroutines.flow.MutableSharedFlow<Any>())
            put(c.interactor, "toggleable", true)
            var reads = 0; put(c.interactor, "onToggle", Runnable { reads++ })
            assertEquals(1, c.world.binding.read(0, "custom(com.example/.Tile)"))
            val projected = c.mapper.javaClass.getField("seenData").get(c.mapper)
            assertTrue(projected.javaClass.getField("isToggleable").getBoolean(projected))
            assertSame(c.data.javaClass.getField("tile").get(c.data), projected.javaClass.getField("tile").get(projected))
            assertNull(c.flow.value); assertEquals(1, reads); assertEquals(0, c.flow.subscriptionCount.value)
            assertEquals(0, c.sources.defaults.subscriptionCount.value); assertTrue(c.world.binding.idle)
        }
    }
    @Test fun modernCustomInitialReadKeepsUnfinishedOrChangedSourcesUnavailable() {
        for (change in 0..5) {
            val c = customWorld(); c.flow.value = null
            when (change) {
                0 -> put(c.interactor, "currentUser", null)
                1 -> put(c.sources.service, "currentUser", null)
                2 -> c.sources.registered.clear()
                3 -> c.sources.defaults.value = null
                4 -> put(c.interactor, "onToggle", Runnable { c.sources.uid.value++ })
                5 -> put(c.interactor, "onToggle", Runnable { put(c.interactor, "tile", c.world.loader.loadClass("android.service.quicksettings.Tile").getConstructor().newInstance()) })
            }
            val error = assertThrows(Exception::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
            assertTrue("change=$change $error", error is CapabilityUnavailable)
            assertNull(c.flow.value); assertTrue(c.world.binding.idle)
        }
    }
    @Test fun modernCustomInitialReadRejectsNewReplayAndPreservesToggleFailure() {
        val c = customWorld(); c.flow.value = null
        put(c.mapper, "onMap", Runnable { c.flow.value = c.data })
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
        c.flow.value = null; put(c.mapper, "onMap", Runnable {})
        val failure = SecurityException("toggle metadata denied")
        put(c.interactor, "onToggle", Runnable { throw failure })
        assertSame(failure, assertThrows(SecurityException::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") })
        assertTrue(c.world.binding.idle)
    }

    @Test fun modernCustomUsesCommittedRepositoryTileWhenStoppedReplayIsOld() {
        val c = customWorld()
        val replacement = c.world.loader.loadClass("android.service.quicksettings.Tile").getConstructor().newInstance()
        put(c.interactor, "tile", replacement)
        var mappings = 0
        put(c.mapper, "onMap", Runnable {
            mappings++
            val current = c.mapper.javaClass.getField("seenData").get(c.mapper)
            assertSame(replacement, current.javaClass.getField("tile").get(current))
        })
        assertEquals(1, c.world.binding.read(0, "custom(com.example/.Tile)"))
        assertSame(c.data, c.flow.value); assertEquals(1, mappings)
        assertEquals(0, c.flow.subscriptionCount.value); assertTrue(c.world.binding.idle)
    }

    @Test fun modernCustomRejectsRepositoryUpdateDuringMapperWithoutRefreshingOrReplaying() {
        val c=customWorld()
        var mappings=0
        val replacement=c.world.loader.loadClass("android.service.quicksettings.Tile").getConstructor().newInstance()
        put(c.mapper,"onMap",Runnable { mappings++; put(c.interactor,"tile",replacement) })
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0,"custom(com.example/.Tile)") }
        assertEquals(1,mappings)
        assertSame(c.data,c.flow.value)
        assertEquals(0,c.flow.subscriptionCount.value)
        assertEquals(0,c.tile.javaClass.getField("calls").getInt(c.tile))
    }

    @Test fun modernCustomResolvesOnlyWarmedProviderOnWorkerAndRejectsChangedSource() {
        val c=customWorld()
        var providers=0
        val provider:()->Any = { providers++; c.source }
        put(c.owner,"tileDataInteractor",provider)
        val request=c.world.binding.prepareRead(0,"custom(com.example/.Tile)")
        assertEquals(0,providers)
        assertEquals(1,request.evaluate())
        assertEquals(1,providers)
        val otherProvider:()->Any = { error("A replacement provider must not be initialized by validation") }
        put(c.owner,"tileDataInteractor",otherProvider)
        assertThrows(CapabilityUnavailable::class.java) { request.validate!!.invoke() }
        assertEquals(1,providers)
        assertEquals(0,c.flow.subscriptionCount.value)
    }

    @Test fun modernCustomRejectsUnexpectedProviderBeforeMapper() {
        val c=customWorld()
        val provider:()->Any = { Any() }
        put(c.owner,"tileDataInteractor",provider)
        put(c.mapper,"onMap",Runnable { error("Unexpected source must not reach the mapper") })
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0,"custom(com.example/.Tile)") }
        assertEquals(0,c.flow.subscriptionCount.value)
    }

    @Test fun modernCustomRejectsWrongUserComponentAndUninitializedDataBeforeMapping() {
        val c=customWorld()
        put(c.mapper,"onMap",Runnable { error("invalid data reached the mapper") })
        val user=c.data.javaClass.getField("user").get(c.data)
        put(user,"identifier",10)
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0,"custom(com.example/.Tile)") }
        put(user,"identifier",0)
        val component=c.data.javaClass.getField("componentName").get(c.data)
        put(component,"className","com.example.Other")
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0,"custom(com.example/.Tile)") }
        put(component,"className","com.example.Tile")
        c.flow.value=null
        put(c.interactor, "currentUser", null)
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0,"custom(com.example/.Tile)") }
        assertEquals(0,c.flow.subscriptionCount.value)
    }

    @Test fun modernCustomDoesNotPublishDataChangedDuringOriginalMapping() {
        val c=customWorld()
        val replacement=c.world.loader.instance("qs.tiles.impl.custom.domain.model.CustomTileDataModel",
            "user" to c.data.javaClass.getField("user").get(c.data),
            "componentName" to c.data.javaClass.getField("componentName").get(c.data))
        put(c.mapper,"onMap",Runnable { c.flow.value=replacement })
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0,"custom(com.example/.Tile)") }
        assertEquals(0,c.flow.subscriptionCount.value)
    }

    @Test fun modernCustomRevalidatesTargetAndUserAfterSlowMapping() {
        val c=customWorld()
        put(c.mapper,"onMap",Runnable { put(c.host,"mCurrentUser",10) })
        assertThrows(IllegalStateException::class.java) { c.world.binding.read(0,"custom(com.example/.Tile)") }
        put(c.host,"mCurrentUser",0)
        put(c.mapper,"onMap",Runnable { put(c.host,"tiles",emptyList<Any>()) })
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0,"custom(com.example/.Tile)") }
    }

    @Test fun modernCustomKeepsMapperUnavailableAndErrorSemantics() {
        val c=customWorld()
        val activation=c.mapped.javaClass.getField("activationState").get(c.mapped)
        put(activation,"legacyState",0)
        assertEquals(0,c.world.binding.read(0,"custom(com.example/.Tile)"))
        put(activation,"legacyState",9)
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0,"custom(com.example/.Tile)") }
        val failure=IllegalStateException("mapper failure")
        put(c.mapper,"onMap",Runnable { throw failure })
        val thrown=assertThrows(java.lang.reflect.InvocationTargetException::class.java) { c.world.binding.read(0,"custom(com.example/.Tile)") }
        assertSame(failure,thrown.cause)
        assertEquals(0,c.flow.subscriptionCount.value)
    }


    @Test fun modernCustomRequiresRegisteredInitializedBindingForTheSameUser() {
        val changes: List<(CustomWorld) -> Unit> = listOf(
            { put(it.sources.service, "currentUser", null) },
            { put(it.interactor, "currentUser", null) },
            { put(it.sources.service, "tileServiceManager", null) },
            { put(it.sources.manager, "started", false) },
            { it.sources.registered.clear() },
            { it.sources.registered[it.sources.receiver] = Any() },
        )
        changes.forEach { change ->
            val c = customWorld(); change(c)
            put(c.mapper, "onMap", Runnable { error("invalid binding reached mapper") })
            assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
            assertEquals(0, c.flow.subscriptionCount.value)
        }
    }

    @Test fun modernCustomPendingBindUsesActualManagerWhenReplayIsOld() {
        val c = customWorld(); put(c.sources.manager, "pending", true)
        put(c.mapped.javaClass.getField("activationState").get(c.mapped), "legacyState", 0)
        put(c.mapper, "onMap", Runnable {
            val current = c.mapper.javaClass.getField("seenData").get(c.mapper)
            assertTrue(current.javaClass.getField("hasPendingBind").getBoolean(current))
        })
        assertEquals(0, c.world.binding.read(0, "custom(com.example/.Tile)"))
        assertFalse(c.data.javaClass.getField("hasPendingBind").getBoolean(c.data))
        put(c.mapper, "onMap", Runnable { put(c.sources.manager, "pending", false) })
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
        assertEquals(0, c.flow.subscriptionCount.value)
    }

    @Test fun modernCustomCallingUidUsesCurrentSourceIncludingInitialInvalidUid() {
        for (id in listOf(10043, -1)) {
            val c = customWorld(); c.sources.uid.value = id
            put(c.mapper, "onMap", Runnable {
                val current = c.mapper.javaClass.getField("seenData").get(c.mapper)
                assertEquals(id, current.javaClass.getField("callingAppUid").getInt(current))
            })
            assertEquals(1, c.world.binding.read(0, "custom(com.example/.Tile)"))
            assertEquals(10042, c.data.javaClass.getField("callingAppUid").getInt(c.data))
            put(c.mapper, "onMap", Runnable { c.sources.uid.value = 10042 })
            assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
            assertEquals(0, c.sources.uid.subscriptionCount.value)
        }
    }

    @Test fun modernCustomDefaultsUseCommittedResultWhenReplayFieldsAreOld() {
        val c = customWorld(); put(c.data, "defaultTileIcon", null); put(c.data, "defaultTileLabel", "old label")
        put(c.mapper, "onMap", Runnable {
            val current = c.mapper.javaClass.getField("seenData").get(c.mapper)
            assertSame(c.sources.icon, current.javaClass.getField("defaultTileIcon").get(current))
            assertEquals("Example", current.javaClass.getField("defaultTileLabel").get(current))
        })
        assertEquals(1, c.world.binding.read(0, "custom(com.example/.Tile)"))
        assertEquals("old label", c.data.javaClass.getField("defaultTileLabel").get(c.data))
        assertNull(c.data.javaClass.getField("defaultTileIcon").get(c.data))
        assertEquals(0, c.sources.defaults.subscriptionCount.value)
    }

    @Test fun modernCustomDefaultsStillRequireCurrentSuccessfulSameUserSource() {
        val changes: List<(CustomWorld) -> Unit> = listOf(
            { it.sources.defaults.value = null },
            { put(it.sources.result, "data", it.world.loader.instance("qs.tiles.impl.custom.data.model.CustomTileDefaults")) },
            { put(it.sources.result, "user", null) },
            { put(it.sources.request, "user", null) },
            { put(it.sources.request, "componentName", null) },
            { it.sources.requests.value = null },
        )
        changes.forEach { change ->
            val c = customWorld(); change(c)
            put(c.mapper, "onMap", Runnable { error("invalid defaults reached mapper") })
            assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
            assertEquals(0, c.sources.defaults.subscriptionCount.value)
            assertEquals(0, c.sources.requests.subscriptionCount.value)
        }
    }

    @Test fun modernCustomCanonicalReadRejectsEqualValuedSourceReplacementDuringSuspend() {
        for (change in 0..4) {
            val c = customWorld()
            put(c.interactor, "onToggle", Runnable {
                when (change) {
                    0 -> put(c.sources.service, "ids", MutableStateFlow(10042))
                    1 -> put(c.defaultRepository(), "defaults", MutableStateFlow(c.sources.result))
                    2 -> put(c.defaultRepository(), "defaultsRequests", MutableStateFlow(c.sources.request))
                    3 -> {
                        val replacement = c.world.loader.instance("qs.external.TileServiceManager", "pending" to false,
                            "started" to true, "onPending" to Runnable {})
                        put(c.sources.service, "tileServiceManager", replacement)
                        c.sources.registered[c.sources.receiver] = replacement
                    }
                    4 -> {
                        val replacement = c.world.loader.instance("qs.tiles.impl.custom.domain.interactor.CustomTileServiceInteractor",
                            "currentUser" to c.sources.service.javaClass.getField("currentUser").get(c.sources.service),
                            "tileServiceManager" to c.sources.manager,
                            "tileServices" to c.sources.service.javaClass.getField("tileServices").get(c.sources.service),
                            "tileReceivingInterface" to c.sources.receiver, "ids" to c.sources.uid)
                        put(c.source, "serviceInteractor", replacement)
                    }
                }
            })
            put(c.mapper, "onMap", Runnable { error("replaced canonical source reached mapper") })
            assertThrows("change=$change", CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
            assertSame(c.data, c.flow.value); assertTrue(c.world.binding.idle)
        }
    }

    private fun CustomWorld.initializationSource(): Pair<MutableStateFlow<Any>, MutableSharedFlow<Any>> {
        val user = requireNotNull(interactor.javaClass.getField("currentUser").get(interactor))
        val users = MutableStateFlow(user); val flow = MutableSharedFlow<Any>(extraBufferCapacity = 1)
        put(source, "mutableUserFlow", users); put(source, "bindingFlow", flow)
        return users to flow
    }
    private fun awaitSubscribers(flow: MutableSharedFlow<Any>, count: Int) = runBlocking {
        withTimeout(3000) { flow.subscriptionCount.first { it == count } }
    }

    @Test fun modernCustomReadySourceDoesNotSubscribeToInitialization() {
        val c = customWorld(); val (users, flow) = c.initializationSource()
        assertEquals(1, c.world.binding.read(0, "custom(com.example/.Tile)"))
        assertEquals(0, flow.subscriptionCount.value); assertEquals(0, users.subscriptionCount.value)
        assertSame(c.data, c.flow.value); assertTrue(c.world.binding.idle)
    }

    @Test fun modernCustomWaitsForOneOriginalSharedInitializationEvent() {
        val c = customWorld(); val (users, flow) = c.initializationSource(); val user = users.value
        put(c.interactor, "currentUser", null); put(c.sources.service, "tileServiceManager", null)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Int> { c.world.binding.read(0, "custom(com.example/.Tile)") }
            awaitSubscribers(flow, 1); assertFalse(result.isDone)
            put(c.interactor, "currentUser", user); put(c.sources.service, "tileServiceManager", c.sources.manager)
            runBlocking { flow.emit(Unit) }
            assertEquals(1, result.get(3, java.util.concurrent.TimeUnit.SECONDS).toInt())
            awaitSubscribers(flow, 0)
            assertSame(user, users.value); assertSame(flow, c.source.javaClass.getField("bindingFlow").get(c.source))
            assertSame(c.data, c.flow.value); assertEquals(0, c.flow.subscriptionCount.value)
        } finally {
            executor.shutdown(); assertTrue(executor.awaitTermination(4, java.util.concurrent.TimeUnit.SECONDS)); c.world.binding.close(); assertTrue(c.world.binding.awaitClosed(3000))
        }
    }

    @Test fun modernCustomInitializationRejectsWrongDesiredUserWithoutChangingIt() {
        val c = customWorld(); val (users, flow) = c.initializationSource()
        put(c.interactor, "currentUser", null)
        val other = c.world.loader.loadClass("android.os.UserHandle").getConstructor().newInstance()
        put(other, "identifier", 10); users.value = other
        assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
        assertSame(other, users.value); assertEquals(0, flow.subscriptionCount.value); assertTrue(c.world.binding.idle)
    }

    @Test fun modernCustomInitializationChangesAndUnfinishedEventNeverReachMapper() {
        for (change in 0..3) {
            val c = customWorld(); val (users, flow) = c.initializationSource(); val user = users.value
            put(c.interactor, "currentUser", null)
            put(c.mapper, "onMap", Runnable { error("invalid initialization reached mapper") })
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val result = executor.submit<Int> { c.world.binding.read(0, "custom(com.example/.Tile)") }
                awaitSubscribers(flow, 1)
                if (change != 2) put(c.interactor, "currentUser", user)
                when (change) {
                    0 -> {
                        val other = c.world.loader.loadClass("android.os.UserHandle").getConstructor().newInstance()
                        put(other, "identifier", 10); users.value = other
                    }
                    1 -> put(c.source, "bindingFlow", MutableSharedFlow<Any>())
                }
                runBlocking { flow.emit(if (change == 3) "invalid ready event" else Unit) }
                val failure = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                    result.get(3, java.util.concurrent.TimeUnit.SECONDS)
                }
                assertTrue("change=$change $failure", failure.cause is CapabilityUnavailable)
                awaitSubscribers(flow, 0); assertSame(c.data, c.flow.value)
            } finally {
                executor.shutdown(); assertTrue(executor.awaitTermination(4, java.util.concurrent.TimeUnit.SECONDS)); c.world.binding.close(); assertTrue(c.world.binding.awaitClosed(3000))
            }
        }
    }

    @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
    @Test fun modernCustomInitializationOriginalCollectionFailureIsPreserved() {
        val c = customWorld(); c.initializationSource(); put(c.interactor, "currentUser", null)
        val failure = SecurityException("original binding collection failed")
        val flow = object : kotlinx.coroutines.flow.SharedFlow<Any> {
            override val replayCache: List<Any> = emptyList()
            override suspend fun collect(collector: kotlinx.coroutines.flow.FlowCollector<Any>): Nothing = throw failure
        }
        put(c.source, "bindingFlow", flow)
        assertSame(failure, assertThrows(SecurityException::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") })
        assertSame(flow, c.source.javaClass.getField("bindingFlow").get(c.source)); assertSame(c.data, c.flow.value)
        c.world.binding.close(); assertTrue(c.world.binding.awaitClosed(3000))
    }

    @Test fun modernCustomInitializationTimeoutCancelsOnlyOwnedSubscription() {
        val c = customWorld(); val (users, flow) = c.initializationSource(); val user = users.value
        put(c.interactor, "currentUser", null)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Int> { c.world.binding.read(0, "custom(com.example/.Tile)") }
            awaitSubscribers(flow, 1)
            val failure = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                result.get(4, java.util.concurrent.TimeUnit.SECONDS)
            }
            assertTrue(failure.cause is java.util.concurrent.TimeoutException)
            awaitSubscribers(flow, 0)
            assertSame(user, users.value); assertSame(flow, c.source.javaClass.getField("bindingFlow").get(c.source))
            assertNull(c.interactor.javaClass.getField("currentUser").get(c.interactor)); assertSame(c.data, c.flow.value)
        } finally {
            executor.shutdown(); assertTrue(executor.awaitTermination(4, java.util.concurrent.TimeUnit.SECONDS))
            c.world.binding.close(); assertTrue(c.world.binding.awaitClosed(3000))
        }
    }

    @Test fun modernCustomCanonicalMetadataTimeoutKeepsOwnerUntilOriginalCallExits() {
        val c = customWorld()
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val leases = java.util.concurrent.atomic.AtomicInteger()
        val calls = QuickSettingsForeignCalls(SystemBarMembers(c.world.loader),
            { leases.incrementAndGet(); AutoCloseable { leases.decrementAndGet() } })
        put(c.defaultRepository(), "backgroundDispatcher", Dispatchers.Default)
        put(c.interactor, "onToggle", Runnable { entered.countDown(); check(release.await(8, java.util.concurrent.TimeUnit.SECONDS)) })
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val reader = QuickSettingsCustomTileConsistency(SystemBarMembers(c.world.loader))
            val result = executor.submit<Any> { reader.currentData(c.source, c.interactor, 0, calls) }
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val failure = assertThrows(java.util.concurrent.ExecutionException::class.java) { result.get(4, java.util.concurrent.TimeUnit.SECONDS) }
            assertTrue(failure.cause is java.util.concurrent.TimeoutException)
            calls.close(); assertFalse(calls.idle); assertEquals(1, leases.get()); assertFalse(calls.awaitClosed(1))
            assertSame(c.data, c.flow.value); assertEquals(0, c.flow.subscriptionCount.value)
            release.countDown(); assertTrue(calls.awaitClosed(3000)); assertEquals(0, leases.get())
        } finally {
            release.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(4, java.util.concurrent.TimeUnit.SECONDS))
            calls.close(); assertTrue(calls.awaitClosed(3000))
        }
    }

    @Test fun modernCustomOldUserReplayDoesNotBlockReadyCurrentUserSources() {
        val c = customWorld()
        val old = c.world.loader.loadClass("android.os.UserHandle").getConstructor().newInstance()
        put(old, "identifier", 10); put(c.data, "user", old)
        val oldComponent = c.world.loader.loadClass("android.content.ComponentName").getConstructor().newInstance()
        put(oldComponent, "packageName", "old.app"); put(oldComponent, "className", "old.app.Tile")
        put(c.data, "componentName", oldComponent)
        put(c.mapper, "onMap", Runnable {
            val current = c.mapper.javaClass.getField("seenData").get(c.mapper)
            val currentUser = current.javaClass.getField("user").get(current)
            assertEquals(0, currentUser.javaClass.getField("identifier").getInt(currentUser))
            assertNotSame(oldComponent, current.javaClass.getField("componentName").get(current))
        })
        assertEquals(1, c.world.binding.read(0, "custom(com.example/.Tile)"))
        assertSame(old, c.data.javaClass.getField("user").get(c.data)); assertSame(c.data, c.flow.value)
        assertEquals(0, c.flow.subscriptionCount.value)
    }

    @Test fun modernCustomChangesInRegisteredOwnerAndDefaultsDuringMapperInvalidateTheRead() {
        val changes: List<(CustomWorld) -> Unit> = listOf(
            { it.sources.registered.clear() },
            { put(it.sources.service, "ids", MutableStateFlow(10042)) },
            { put(it.sources.service, "tileReceivingInterface", Any()) },
            { put(it.sources.defaultData, "label", "changed") },
            { put(it.sources.defaultData, "icon", null) },
            { it.sources.defaults.value = null },
            { it.sources.requests.value = null },
        )
        changes.forEach { change ->
            val c = customWorld(); var mappings = 0
            put(c.mapper, "onMap", Runnable { mappings++; change(c) })
            assertThrows(CapabilityUnavailable::class.java) { c.world.binding.read(0, "custom(com.example/.Tile)") }
            assertEquals(1, mappings)
            assertSame(c.data, c.flow.value)
            assertEquals(0, c.flow.subscriptionCount.value)
        }
    }

    @Test fun modernCustomOriginalBindingFailureIsPreservedAndNotMappedToInactive() {
        val c = customWorld(); val failure = IllegalArgumentException("original pending-bind getter")
        put(c.sources.manager, "onPending", Runnable { throw failure })
        put(c.mapper, "onMap", Runnable { error("failed source reached mapper") })
        val error = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
            c.world.binding.read(0, "custom(com.example/.Tile)")
        }
        assertSame(failure, error.cause)
        assertEquals(1, c.sources.registered.size)
        assertEquals(0, c.sources.uid.subscriptionCount.value)
    }
}
