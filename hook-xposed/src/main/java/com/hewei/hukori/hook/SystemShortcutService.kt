package com.hewei.hukori.hook

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Rect
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Borrow platform services for this module generation; never replace the default launcher. */
internal class SystemShortcutService(private val context:Context,private val loader:ClassLoader,
    private val profiles:SystemDirectoryProfiles, private val activeUser:()->Int):ShortcutPort {
    private data class Reader(val service:Any,val modern:Method?,val legacy:List<Method>,val list:Method)
    private data class Launcher(val service:Any,val reference:Method?,val publisher:Method?)
    private val reader by lazy {
        check(Process.myUid()==Process.SYSTEM_UID){"快捷方式查询需要系统执行环境"}
        val service=service("shortcut","android.content.pm.IShortcutService")
        val slice=Class.forName("android.content.pm.ParceledListSlice",false,loader)
        val modern=find(service.javaClass,"getShortcuts",slice,String::class.java,Int::class.javaPrimitiveType!!,Int::class.javaPrimitiveType!!)
        val legacy=if(modern!=null)emptyList()else listOf("getDynamicShortcuts","getManifestShortcuts","getPinnedShortcuts").map { name ->
            requireNotNull(find(service.javaClass,name,slice,String::class.java,Int::class.javaPrimitiveType!!)){"系统没有已核对的快捷方式查询接口：$name"}
        }
        Reader(service,modern,legacy,slice.getMethod("getList"))
    }
    private val launcher by lazy {
        val service=service("launcherapps","android.content.pm.ILauncherApps")
        val int=Int::class.javaPrimitiveType!!;val bool=Boolean::class.javaPrimitiveType!!;val string=String::class.java
        // ACCESS_SHORTCUTS is static system authority, not an invitation to impersonate HOME.
        val permitted=context.checkPermission("android.permission.ACCESS_SHORTCUTS",Process.myPid(),Process.myUid())==PackageManager.PERMISSION_GRANTED
        val reference=if(permitted)find(service.javaClass,"startShortcut",bool,string,string,string,string,Rect::class.java,Bundle::class.java,int)
            ?: find(service.javaClass,"startShortcut",bool,string,string,string,Rect::class.java,Bundle::class.java,int)else null
        val publisher=find(service.javaClass,"startShortcutIntentsAsPublisher",bool,Array<Intent>::class.java,string,string,Bundle::class.java,int)
            ?: find(service.javaClass,"startShortcutIntentsAsPublisher",bool,Array<Intent>::class.java,string,Bundle::class.java,int)
        require(reference!=null || publisher!=null){"系统没有已核对的快捷方式启动接口"}
        Launcher(service,reference,publisher)
    }
    private val startingTheme=try { ShortcutInfo::class.java.getMethod("getStartingThemeResName") }catch(_:NoSuchMethodException){null}
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    private val themeKey by lazy {
        @android.annotation.SuppressLint("BlockedPrivateApi")
        val resolved = ActivityOptions::class.java.getDeclaredField("KEY_SPLASH_SCREEN_THEME").apply{isAccessible=true}.get(null) as String
        resolved
    }
    private fun service(name:String,type:String):Any {
        val binder=Class.forName("android.os.ServiceManager",false,loader).getMethod("getService",String::class.java).invoke(null,name) as? IBinder ?: error("$name 服务尚未就绪")
        return requireNotNull(Class.forName("$type\$Stub",false,loader).getMethod("asInterface",IBinder::class.java).invoke(null,binder))
    }
    private fun find(type:Class<*>,name:String,result:Class<*>,vararg args:Class<*>):Method? {
        var owner:Class<*>?=type
        while(owner!=null) {
            val candidate=try { owner.getDeclaredMethod(name,*args) }catch(_:NoSuchMethodException){null}
            if(candidate!=null) {require(candidate.returnType==result && !java.lang.reflect.Modifier.isStatic(candidate.modifiers)){"快捷方式方法契约不匹配：$name"};candidate.isAccessible=true;return candidate}
            owner=owner.superclass
        }
        return null
    }
    private fun call(method:Method,receiver:Any,vararg args:Any?):Any? = try { method.invoke(receiver,*args) }
        catch(error:InvocationTargetException){throw error.targetException}
    private inline fun <T> asSystem(block:()->T):T {val identity=Binder.clearCallingIdentity();try{return block()}finally{Binder.restoreCallingIdentity(identity)}}
    private fun user(requested:Int):Int {
        val current=activeUser();require(requested==-1 || requested==current){"快捷方式所属用户不是当前执行用户"};return current
    }
    private fun targetUser(owner: Int, requested: Int, key: ApplicationProfileKey?): Int {
        if (key == null) return user(requested)
        val target = profiles.resolve(owner, key).userId
        require((requested == -1 || requested == target) && profiles.canExecute(owner, target, ShortcutCapabilities.APP)) { "目标资料未授权快捷方式访问" }
        return target
    }
    fun captureRequest(request: CapabilityCaptureRequest, owner: Int): CapabilityCaptureRequest = asSystem {
        check(activeUser() == owner) { "采集所属用户已切换" }
        if (request.kind == "NFC") {
            require(request.profile.isEmpty() && (request.userId == -1 || request.userId == owner)) { "NFC 采集用户无效" }
            return@asSystem request.copy(userId = owner)
        }
        require(request.kind == "PIN") { "采集类型无效" }
        val key = request.profile.takeIf { it.isNotEmpty() }?.let { requireNotNull(ApplicationProfileKey.parse(it)) }
        val target = targetUser(owner, request.userId, key)
        check(activeUser() == owner) { "采集所属用户已切换" }
        request.copy(userId = target)
    }
    private fun infos(pkg:String,user:Int):List<ShortcutInfo> {
        require(pkg.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) && pkg.length<=256){"应用包名无效"}
        val r=reader
        fun read(method:Method,vararg args:Any?):List<ShortcutInfo> {
            val slice=requireNotNull(call(method,r.service,*args));val list=call(r.list,slice) as? List<*> ?: error("快捷方式查询返回类型无效")
            require(list.size<=2048){"此应用的快捷方式数量超过查询预算"}
            return list.map{(it as? ShortcutInfo)?.takeIf{info->info.`package`==pkg} ?: error("快捷方式发布者身份不匹配")}
        }
        return if(r.modern!=null)read(r.modern,pkg,
            ShortcutManager.FLAG_MATCH_DYNAMIC or ShortcutManager.FLAG_MATCH_MANIFEST or ShortcutManager.FLAG_MATCH_PINNED or ShortcutManager.FLAG_MATCH_CACHED,user)
        else r.legacy.flatMap{read(it,pkg,user)}.distinctBy{it.id}
    }
    fun query(pkg:String,requestedUser:Int,pinnedOnly:Boolean):ShortcutList=asSystem {
        val owner = activeUser()
        val ref = requireNotNull(ApplicationReference.application(pkg)) { "快捷方式应用标识无效" }
        val user = targetUser(owner, requestedUser, ref.profile)
        val values=infos(ref.name,user).filter{if(pinnedOnly)it.isPinned else it.isDynamic||it.isDeclaredInManifest}
        check(activeUser()==owner && targetUser(owner, requestedUser, ref.profile)==user){"查询所属用户已改变"}
        val choices=ArrayList<ShortcutChoice>();var bytes=512
        for(info in values) {
            val target=reference(info,user).copy(profile=ref.profile?.encoded.orEmpty());ShortcutCapabilities.validate(target)
            val choice=ShortcutChoice(target,info.isDynamic,info.isDeclaredInManifest,info.isPinned,info.isEnabled,info.disabledMessage?.toString()?.take(1024).orEmpty())
            val cost=Wire.json.encodeToString(choice).toByteArray().size+1
            if(choices.size==200 || bytes+cost>Wire.MAX_BYTES)break
            choices.add(choice);bytes+=cost
        }
        ShortcutList(choices,truncated=choices.size<values.size)
    }
    fun reference(info:ShortcutInfo,user:Int)=ShortcutTarget(packageName=info.`package`,userId=user,id=info.id,
        label=(info.shortLabel?.toString() ?: info.id).take(1024),startingTheme=startingTheme?.let{call(it,info) as? String})
    fun capture(info:ShortcutInfo,user:Int):ShortcutTarget {
        val target=reference(info,user)
        require(target.id.length<=1024 && target.packageName.length<=256 && (target.startingTheme?.length ?: 0)<=1024) { "快捷方式身份超过预算" }
        val intents=info.intents
        // ID-only pin requests are legitimate for already-published items; execution reads them fresh.
        return target.copy(intents=if(intents.isNullOrEmpty())emptyList()else ShortcutIntentCodec.snapshot(intents))
    }
    override fun launch(target:ShortcutTarget,token:RunToken):Boolean=asSystem {
        val owner = activeUser()
        val key = if (target.profile.isEmpty()) null else requireNotNull(ApplicationProfileKey.parse(target.profile))
        val user = targetUser(owner, target.userId, key)
        token.check()
        val selected=infos(target.packageName,user).singleOrNull{it.id==target.id}
        if(selected!=null)check(selected.isEnabled){selected.disabledMessage?.toString() ?: "此快捷方式已被应用停用"}
        val bound=launcher
        token.check();check(activeUser()==owner && (token.executionScope<0 || token.executionScope.toInt()==owner) && targetUser(owner, target.userId, key)==user){"快捷方式执行用户已改变"}
        if(selected!=null && bound.reference!=null) {
            // No catch/retry: false, an exception, cancellation or an unknown submitted outcome is final.
            val method=bound.reference
            val args=if(method.parameterCount==7)arrayOf<Any?>("android",target.packageName,null,target.id,null,null,user)
                else arrayOf<Any?>("android",target.packageName,target.id,null,null,user)
            call(method,bound.service,*args) as Boolean
        } else {
            val intents=selected?.intents ?: if(target.intents.isNotEmpty())ShortcutIntentCodec.restore(target)else error("快捷方式已删除或尚未发布")
            require(intents.isNotEmpty() && intents.size<=16){"快捷方式没有可启动的 Intent 栈"}
            val method=requireNotNull(bound.publisher){"此系统不能启动未发布的固定快捷方式"}
            val stack=intents.map(::Intent).toTypedArray();stack[0].addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val theme=selected?.let{startingTheme?.let{m->call(m,it) as? String}} ?: target.startingTheme
            val options=theme?.takeIf{it.isNotEmpty()}?.let{Bundle().apply{putString(themeKey,it)}}
            token.check();check(activeUser()==owner && targetUser(owner, target.userId, key)==user){"快捷方式执行用户已改变"}
            val args=if(method.parameterCount==5)arrayOf(stack,target.packageName,null,options,user)else arrayOf(stack,target.packageName,options,user)
            call(method,bound.service,*args) as Boolean
        }
    }
}
