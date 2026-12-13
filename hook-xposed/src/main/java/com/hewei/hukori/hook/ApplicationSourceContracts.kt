package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.model.ApplicationTriggers as A

/** Version/sample-backed layouts. API level never chooses a member or an argument position. */
internal object ApplicationSourceContracts {
    const val WM = "com.android.server.wm."
    const val AM = "com.android.server.am."
    const val AUDIO = "com.android.server.audio."
    const val NOTICE = "com.android.server.notification."
    data class Method(val role: String, val variants: List<SystemMethodDescriptor>, val delegated: Boolean = false) {
        fun select(exists: (SystemMethodDescriptor) -> Boolean): SystemMethodDescriptor {
            val found = variants.filter(exists)
            check(found.isNotEmpty()) { "method_not_found：$role" }
            // Only known wrapper -> final implementation pairs may coexist, in this explicit order.
            check(delegated || found.size == 1) { "ambiguous_method：$role" }
            return found.first()
        }
    }
    data class Field(val owner: String, val name: String, val types: List<String>, val role: String = name)
    /** Alternatives are complete layouts, selected by members, never by API level. */
    data class Group(val methods: List<Method>, val fields: List<Field>, val layout: String = "default",
        val alternatives: List<Group> = emptyList(), val absentMethods: List<SystemMethodDescriptor> = emptyList(),
        val absentFields: List<Field> = emptyList()) {
        fun layouts(): List<Group> = listOf(copy(alternatives = emptyList())) + alternatives
    }
    private fun m(owner: String, name: String, result: String = "void", vararg args: String) =
        Method(name, listOf(SystemMethodDescriptor(owner, name, args.toList(), result)))
    private fun variants(owner: String, name: String, result: String, vararg layouts: List<String>, delegated: Boolean = false) =
        Method(name, layouts.map { SystemMethodDescriptor(owner, name, it, result) }, delegated)
    private fun f(owner: String, name: String, vararg types: String) = Field(owner, name, types.toList())
    private val record = WM + "ActivityRecord"
    private val task = WM + "Task"
    private val display = WM + "DisplayContent"
    private val process = AM + "ProcessRecord"
    private val focus = AUDIO + "FocusRequester"
    private val nms = NOTICE + "NotificationManagerService"
    private val nr = NOTICE + "NotificationRecord"
    private val post = "$nms\$PostNotificationRunnable"
    private val player = "android.media.AudioPlaybackConfiguration"
    private val windowFields = listOf(f(WM+"WindowManagerService", "mGlobalLock", WM+"WindowManagerGlobalLock"),
        f(WM+"WindowManagerService", "mRoot", WM+"RootWindowContainer"), f(display, "mDisplayId", "int"))
    private val taskFields = listOf(f(task,"mTaskId","int"), f(task,"mUserId","int"))
    private val current: Map<String, Group> = linkedMapOf(
        A.ACTIVITY to Group(listOf(
            variants(record,"setState","void",listOf("$record\$State","java.lang.String"),listOf("$task\$ActivityState","java.lang.String"),
                listOf(WM+"ActivityStack\$ActivityState","java.lang.String")),
            variants(record,"activityResumedLocked","void",listOf("android.os.IBinder","boolean"),listOf("android.os.IBinder")),
            m(record,"forTokenLocked",record,"android.os.IBinder"),
            variants(record,"activityStopped","void",
                listOf("android.os.Bundle","android.os.PersistableBundle","android.app.HandoffActivityData","java.lang.CharSequence"),
                listOf("android.os.Bundle","android.os.PersistableBundle","java.lang.CharSequence")),
            m(record,"setVisible","void","boolean"), m(record,"removeImmediately"),
            m(display,"removeImmediately").copy(role="displayRemoved"),
            variants(WM+"RootWindowContainer","performSurfacePlacement","void",emptyList(),listOf("boolean")),
            m(record,"getDisplayId","int"),m(record,"getTask",task),m(record,"isVisible","boolean"),
            m(WM+"WindowContainer","forAllActivities","void","java.util.function.Consumer")
        ),windowFields+taskFields+listOf(f(record,"info","android.content.pm.ActivityInfo"),f(record,"intent","android.content.Intent"),
            f(record,"mState","$record\$State","$task\$ActivityState",WM+"ActivityStack\$ActivityState"),f(WM+"ActivityTaskManagerService","mRootWindowContainer",WM+"RootWindowContainer"))),
        A.PROCESS to Group(listOf(
            m(AM+"ProcessList","handleProcessStartedLocked","boolean",process,"int","boolean","long","boolean"),
            m(AM+"ProcessList","noteProcessDiedLocked","void",process),
            m(process,"addPackage","boolean","java.lang.String","long",AM+"ProcessStatsService"),
            m(process,"resetPackageList","void",AM+"ProcessStatsService"),
            m(process,"getPid","int"),m(process,"getStartSeq","long"),
            m(AM+"PackageList","forEachPackage","void","java.util.function.Consumer"),
            m("com.android.internal.app.ProcessMap","getMap","android.util.ArrayMap")
        ),listOf(f(process,"info","android.content.pm.ApplicationInfo"),f(process,"uid","int"),f(process,"processName","java.lang.String"),
            f(process,"mPkgList",AM+"PackageList"),f(AM+"ActivityManagerService","mProcessList",AM+"ProcessList"),
            f(AM+"ProcessList","mProcessNames",AM+"ProcessList\$MyProcessMap"))),
        A.NOTIFICATION to Group(listOf(
            Method("post",listOf(SystemMethodDescriptor(post,"postNotification",emptyList(),"boolean"),
                SystemMethodDescriptor(post,"run",emptyList(),"void")), delegated=true),
            m(NOTICE+"NotificationUsageStats","registerPostedByApp","void",nr),
            m(NOTICE+"NotificationUsageStats","registerUpdatedByApp","void",nr,nr),
            variants(nms,"cancelNotificationLocked","void",
                listOf(nr,"boolean","int","int","int","boolean","java.lang.String","long"),
                listOf(nr,"boolean","int","int","int","boolean","java.lang.String")),
            m(nr,"getSbn","android.service.notification.StatusBarNotification")
        ),listOf(f(nms,"mNotificationLock","java.lang.Object"),f(nms,"mNotificationList","java.util.ArrayList"),
            f(nms,"mNotificationsByKey","android.util.ArrayMap"),f(post,"this\$0",nms))),
        A.TASK to Group(listOf(m(WM+"RecentTasks","notifyTaskAdded","void",task),
            variants(WM+"RecentTasks","notifyTaskRemoved","void",listOf(task,"boolean","boolean","boolean"),
                listOf(task,"boolean","boolean"),delegated=true),m(task,"getBaseIntent","android.content.Intent")),
            windowFields+taskFields+listOf(f(WM+"RecentTasks","mTasks","java.util.ArrayList"),f(WM+"ActivityTaskManagerService","mRecentTasks",WM+"RecentTasks"))),
        A.WINDOW_FOCUS to Group(listOf(m(display,"updateFocusedWindowLocked","boolean","int","boolean","int"),
            m(display,"removeImmediately"),m(WM+"WindowState","getOwningUid","int"),m(WM+"WindowState","getOwningPackage","java.lang.String")),
            windowFields+listOf(f(display,"mCurrentFocus",WM+"WindowState"),f(WM+"RootWindowContainer","mChildren",WM+"WindowList","java.util.ArrayList"))),
        A.PACKAGE to Group(listOf(m("android.app.ApplicationPackageManager","getInstalledPackagesAsUser","java.util.List","int","int")),emptyList()),
        A.AUDIO_FOCUS to Group(listOf(
            variants(AUDIO+"MediaFocusControl","requestAudioFocus","int",
                listOf("android.media.AudioAttributes","int","android.os.IBinder","android.media.IAudioFocusDispatcher","java.lang.String","java.lang.String","int","int","boolean"),
                listOf("android.media.AudioAttributes","int","android.os.IBinder","android.media.IAudioFocusDispatcher","java.lang.String","java.lang.String","int","int","boolean","int"),
                listOf("android.media.AudioAttributes","int","android.os.IBinder","android.media.IAudioFocusDispatcher","java.lang.String","java.lang.String","java.lang.String","int","int","boolean","int"),
                listOf("android.media.AudioAttributes","int","android.os.IBinder","android.media.IAudioFocusDispatcher","java.lang.String","java.lang.String","int","int","boolean","int","boolean"),
                listOf("int","android.media.AudioAttributes","int","android.os.IBinder","android.media.IAudioFocusDispatcher","java.lang.String","java.lang.String","int","int","boolean","int","boolean")),
            m(focus,"handleFocusGainFromRequest","void","int"),m(focus,"handleFocusGain","void","int"),
            m(focus,"handleFocusLoss","void","int",focus,"boolean"),
            variants(focus,"dispatchFocusChange","int",listOf("int","java.lang.String"),listOf("int")),m(focus,"release"),
            m(AUDIO+"MediaFocusControl","removeFocusStackEntryOnDeath","void","android.os.IBinder"),
            Method("removeFocusEntryForExtPolicyOnDeath",listOf(
                SystemMethodDescriptor(AUDIO+"MediaFocusControl","removeFocusEntryForExtPolicyOnDeath",listOf("android.os.IBinder"),"void"),
                SystemMethodDescriptor(AUDIO+"MediaFocusControl","removeFocusEntryForExtPolicy",listOf("android.os.IBinder"),"void")))
        ),listOf(f(AUDIO+"AudioService","mMediaFocusControl",AUDIO+"MediaFocusControl"),
            f(AUDIO+"MediaFocusControl","mAudioFocusLock","java.lang.Object"),f(AUDIO+"MediaFocusControl","mFocusStack","java.util.Stack"),
            f(AUDIO+"MediaFocusControl","mMultiAudioFocusList","java.util.ArrayList"),
            f(focus,"mFocusGainRequest","int"),f(focus,"mFocusLossReceived","int"),f(focus,"mCallingUid","int"),
            f(focus,"mClientId","java.lang.String"),f(focus,"mPackageName","java.lang.String"))),
        A.PLAYBACK to Group(listOf(variants(player,"handleStateEvent","boolean",listOf("int","int[]"),listOf("int","int")),
            m(AUDIO+"PlaybackActivityMonitor","releasePlayer","void","int","int"),
            m(player,"getPlayerInterfaceId","int"),m(player,"getClientUid","int"),m(player,"getClientPid","int"),m(player,"getPlayerState","int")),
            listOf(f(AUDIO+"AudioService","mPlaybackMonitor",AUDIO+"PlaybackActivityMonitor"),
                f(AUDIO+"PlaybackActivityMonitor","mPlayerLock","java.lang.Object"),f(AUDIO+"PlaybackActivityMonitor","mPlayers","java.util.HashMap")))
    )

    private fun Group.replaceMethods(vararg replacements: Method, remove: Set<String> = emptySet()) = copy(
        methods = methods.filter { it.role !in remove && replacements.none { r -> r.role == it.role } } + replacements)

    val groups: Map<String, Group> = current.mapValues { (id, group) -> when (id) {
        A.ACTIVITY -> {
            val oldTask = WM+"TaskRecord"
            val old = group.replaceMethods(
                m(record,"getTaskRecord",oldTask).copy(role="getTask"),
                m(record,"removeWindowContainer").copy(role="removeImmediately"),
                m(record,"activityStoppedLocked","void","android.os.Bundle","android.os.PersistableBundle","java.lang.CharSequence").copy(role="activityStopped"),
                remove=setOf("isVisible","forAllActivities"))
                .copy(layout="activity-container", fields=group.fields.filter { it.owner != task && it.name != "mRootWindowContainer" } + listOf(
                    f(record,"visible","boolean").copy(role="isVisible"),
                    f(oldTask,"taskId","int").copy(role="mTaskId"),f(oldTask,"userId","int").copy(role="mUserId"),
                    f(WM+"ActivityTaskManagerService","mRootActivityContainer",WM+"RootActivityContainer").copy(role="mRootWindowContainer"),
                    f(WM+"RootActivityContainer","mActivityDisplays","java.util.ArrayList"),
                    f(WM+"ActivityDisplay","mStacks","java.util.ArrayList"),
                    f(WM+"ActivityStack","mTaskHistory","java.util.ArrayList"),f(oldTask,"mActivities","java.util.ArrayList")))
            group.copy(layout="window-container",alternatives=listOf(old))
        }
        A.PROCESS -> {
            val oldFields = group.fields.filter { it.name != "mPkgList" } + listOf(
                f(process,"pid","int").copy(role="getPid"), f(process,"startSeq","long").copy(role="getStartSeq"))
            val old = group.replaceMethods(m(process,"getPackageList","java.lang.String[]"),
                remove=setOf("getPid","getStartSeq","forEachPackage"))
                .copy(layout="process-fields-death-note",fields=oldFields)
            val death = group.methods.single { it.role == "noteProcessDiedLocked" }.variants
            val cleanup = old.replaceMethods(m(AM+"ActivityManagerService","cleanUpApplicationRecordLocked","boolean",
                process,"boolean","boolean","int","boolean").copy(role="noteProcessDiedLocked"))
                .copy(layout="process-fields-cleanup",absentMethods=death)
            group.copy(layout="process-accessors",alternatives=listOf(old,cleanup))
        }
        A.NOTIFICATION -> group.copy(layout="notification-accessor",alternatives=listOf(
            group.replaceMethods(remove=setOf("getSbn")).copy(layout="notification-field",
                absentMethods=group.methods.single { it.role == "getSbn" }.variants,
                fields=group.fields+f(nr,"sbn","android.service.notification.StatusBarNotification").copy(role="getSbn"))))
        A.TASK -> {
            val oldTask=WM+"TaskRecord"
            group.copy(layout="task",alternatives=listOf(group.copy(layout="task-record",
                methods=group.methods.map { method -> method.copy(variants=method.variants.map { spec -> spec.copy(
                    owner=if(spec.owner==task)oldTask else spec.owner,parameters=spec.parameters.map { if(it==task)oldTask else it }) }) },
                fields=group.fields.map { field -> if(field.owner!=task)field else field.copy(owner=oldTask,
                    name=if(field.name=="mTaskId")"taskId" else "userId") })))
        }
        A.AUDIO_FOCUS -> {
            val multi=group.fields.single { it.name=="mMultiAudioFocusList" }
            group.copy(layout="focus-multi",alternatives=listOf(group.copy(layout="focus-stack-only",
                fields=group.fields-multi,absentFields=listOf(multi))))
        }
        A.PLAYBACK -> group.copy(layout="player-device",alternatives=listOf(
            group.replaceMethods(m(player,"handleStateEvent","boolean","int")).copy(layout="player-state",
                absentMethods=group.methods.single { it.role=="handleStateEvent" }.variants)))
        else -> group
    } }
}
