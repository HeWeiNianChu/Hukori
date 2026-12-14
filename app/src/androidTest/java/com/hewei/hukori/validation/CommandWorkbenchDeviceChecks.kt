package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.MainActivity
import com.hewei.hukori.data.CommandClipboard
import com.hewei.hukori.model.*
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** All persistence and UI actions are confined to this test package and owned inert fixtures. */
object CommandWorkbenchDeviceChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == "com.hewei.hukori.workbench.editorcheck")
        val context=runner.targetContext
        val app=context.applicationContext as HukoriApplication
        val repo=app.repository
        val directory=File(context.getExternalFilesDir(null),"workbench-${System.currentTimeMillis()}").apply{mkdirs()}
        val passed=JSONArray()
        val fake=EditorUiChecks.FakeRuntime(repo)
        var activity: Activity?=null
        fun ui(block:()->Unit) {var error:Throwable?=null;runner.runOnMainSync{try{block()}catch(e:Throwable){error=e}};error?.let{throw it}}
        fun root():AccessibilityNodeInfo? {if(android.os.Build.VERSION.SDK_INT>=34)runner.uiAutomation.clearCache() else runner.uiAutomation.serviceInfo=runner.uiAutomation.serviceInfo;return runner.uiAutomation.rootInActiveWindow}
        fun find(node:AccessibilityNodeInfo?,text:String):AccessibilityNodeInfo? {
            if(node==null)return null
            if(node.isVisibleToUser && (node.text?.toString()==text || node.contentDescription?.toString()==text || node.viewIdResourceName==text))return node
            repeat(node.childCount){find(node.getChild(it),text)?.let{return it}};return null
        }
        fun waitFor(block:()->Boolean) {val end=SystemClock.elapsedRealtime()+15000;while(!block()){check(SystemClock.elapsedRealtime()<end){"Timed out"};SystemClock.sleep(60)}}
        fun await(text:String):AccessibilityNodeInfo {try{waitFor{find(root(),text)!=null}}catch(e:Exception){error("Not visible: $text")};return requireNotNull(find(root(),text)){text}}
        fun scrollable(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {if(node==null)return null;for(i in node.childCount-1 downTo 0){scrollable(node.getChild(i))?.let{return it}};return node.takeIf{it.isVisibleToUser&&it.isScrollable}}
        fun scrollTo(tag:String,up:Boolean=false) {
            repeat(20){if(find(root(),tag)!=null)return;val n=scrollable(root());if(n==null){SystemClock.sleep(200);return@repeat};n.performAction(if(up)AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);SystemClock.sleep(300)}
            error("Not visible: $tag")
        }
        fun click(text:String) {
            val original=await(text);var node:AccessibilityNodeInfo?=original
            while(node!=null && !node.isClickable)node=node.parent
            if(node!=null)check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            else {
                val rect=Rect().also(original::getBoundsInScreen);val start=SystemClock.uptimeMillis()
                for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                    val event=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,rect.centerX().toFloat(),rect.centerY().toFloat(),0).apply{source=android.view.InputDevice.SOURCE_TOUCHSCREEN}
                    try{check(runner.uiAutomation.injectInputEvent(event,true))}finally{event.recycle()};SystemClock.sleep(60)
                }
            }
            SystemClock.sleep(500)
        }
        fun menuClick(text:String) { scrollTo(text);click(text) }
        fun bounds(text:String)=Rect().also{await(text).getBoundsInScreen(it)}
        fun tap(x:Float,y:Float,long:Boolean=false) {
            val start=SystemClock.uptimeMillis()
            for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                if(action==MotionEvent.ACTION_UP)SystemClock.sleep(if(long)650 else 60)
                val event=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,x,y,0).apply{source=android.view.InputDevice.SOURCE_TOUCHSCREEN}
                try{check(runner.uiAutomation.injectInputEvent(event,true))}finally{event.recycle()}
            };SystemClock.sleep(450)
        }
        fun longPress(tag:String) {val r=bounds(tag);tap(r.centerX().toFloat(),r.centerY().toFloat(),true)}
        fun drag(from:String,to:String) {
            val a=bounds(from);val b=bounds(to);val start=SystemClock.uptimeMillis()
            fun send(action:Int,y:Float) {
                val event=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,a.centerX().toFloat(),y,0).apply{source=android.view.InputDevice.SOURCE_TOUCHSCREEN}
                try{check(runner.uiAutomation.injectInputEvent(event,true))}finally{event.recycle()}
            }
            send(MotionEvent.ACTION_DOWN,a.centerY().toFloat())
            repeat(30){step->send(MotionEvent.ACTION_MOVE,a.centerY()+(b.centerY()-a.centerY())*(step+1)/30f);SystemClock.sleep(20)}
            send(MotionEvent.ACTION_UP,b.centerY().toFloat());SystemClock.sleep(500)
        }
        fun capture(name:String) {SystemClock.sleep(300);runner.uiAutomation.takeScreenshot()?.let{b->File(directory,"$name.png").outputStream().use{b.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};b.recycle()}}
        fun back() {runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);SystemClock.sleep(450)}
        fun field(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {
            if(node==null)return null
            if(node.isVisibleToUser && node.isEditable)return node
            repeat(node.childCount){field(node.getChild(it))?.let{return it}};return null
        }
        fun text(value:String,tag:String?=null) {val n=checkNotNull(field(if(tag==null)root() else await(tag)));check(n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply{putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value)}));SystemClock.sleep(150)}
        fun footerPaste(kind:CapabilityKind) {scrollTo("node_paste_area_$kind");val r=bounds("node_paste_area_$kind");tap(r.right-22f,r.centerY().toFloat());click("粘贴")}
        fun allIds(store:RuleStore,q:P.Query):List<String> {var query=q;val ids=mutableListOf<String>();do{val p=store.query(query);ids+=p.cardsList.map{it.id};query=query.toBuilder().setCursor(p.nextCursor).build()}while(!query.cursor.isEmpty);return ids}
        fun dump(node:AccessibilityNodeInfo?,depth:Int=0):String=if(node==null)"" else " ".repeat(depth)+"${node.text} ${node.contentDescription} ${node.viewIdResourceName} visible=${node.isVisibleToUser} bounds=${Rect().also(node::getBoundsInScreen)}\n"+(0 until node.childCount).joinToString(""){dump(node.getChild(it),depth+1)}
        try {
            for(engine in StoreFactory.engines) {
                val data=(0..30).map {i->newCommandDefinition(true).copy(id="owned-store-$i",name=if(i%3==0)"名称" else "名称 $i",order=i.toLong()+1,
                    createdAt=(i%5+1).toLong(),updatedAt=(i%4+1).toLong(),enabled=i%2==0,pinned=i%4==0,
                    actions=listOf(ScriptNode(source="42",note="注释 $i")))}
                val at=File(directory,"stores/$engine")
                StoreFactory.open(engine,at).use {s->
                    s.commit(P.Mutation.newBuilder().addAllUpserts(data.map(RuleCodec::encode)).build())
                    for(sort in 0..4) {
                        val cmp=when(sort){0->compareBy<RuleDefinition>{it.order};1->compareBy{it.name};2->compareBy{it.updatedAt};3->compareBy{it.createdAt};else->compareBy<RuleDefinition>{!it.enabled}.thenBy{it.name}}.thenBy{it.id}
                        for(reverse in listOf(false,true))for(enabled in listOf(false,true)) {
                            val expected=data.filter{!enabled||it.enabled}.sortedWith(if(reverse)cmp.reversed()else cmp).sortedBy{!it.pinned}.map{it.id}
                            check(expected==allIds(s,P.Query.newBuilder().setSort(sort).setReverse(reverse).setEnabledOnly(enabled).setLimit(4).build())) {"$engine sort=$sort reverse=$reverse enabled=$enabled"}
                        }
                    }
                    if(engine.startsWith("hybrid")){waitFor{s.readIndexStatus().state=="ready"};check(allIds(s,P.Query.newBuilder().setSort(1).setReverse(true).setLimit(4).build()).size==data.size)}
                    check(RuleCodec.decode(s.rule(data[0].id)!!)==data[0])
                    val backup=File(directory,"$engine.backup");StoreBackup.write(s,backup)
                    StoreFactory.open(engine,File(directory,"restored/$engine")).use {restored->StoreBackup.restore(backup,restored);StoreBackup.verifyRestored(backup,restored);check(allIds(restored,P.Query.getDefaultInstance()).size==data.size)}
                }
                passed.put("storage_${engine}_sort_pagination_annotations_and_restore")
            }
            for(legacyVersion in listOf(1,2)) {
                val at=File(directory,"legacy-relational-$legacyVersion").apply{mkdirs()}
                val legacyRule=RuleCodec.encode(newCommandDefinition(true).copy(id="owned-legacy",name="旧关系库",order=77,
                    actions=listOf(ScriptNode(source="42")))).toBuilder().addConditions(P.Node.newBuilder().setId("legacy-cond").setEnabled(true).setSource("true")).build()
                val legacyCard=legacyRule.card.toBuilder().clearCreatedAt().build()
                val old=legacyRule.toBuilder().setCard(legacyCard).build()
                android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(at,"store.db"),null).use { db ->
                    for(table in listOf("meta","bodies","entries"))db.execSQL("CREATE TABLE $table(key TEXT PRIMARY KEY COLLATE BINARY,value BLOB NOT NULL) WITHOUT ROWID")
                    db.execSQL("CREATE TABLE cards(key TEXT PRIMARY KEY COLLATE BINARY,value BLOB NOT NULL,kind INTEGER NOT NULL,group_key TEXT NOT NULL,enabled INTEGER NOT NULL,pinned INTEGER NOT NULL,s0 TEXT NOT NULL,s1 TEXT NOT NULL,s2 TEXT NOT NULL) WITHOUT ROWID")
                    db.execSQL("CREATE TABLE terms(term TEXT NOT NULL,card_key TEXT NOT NULL,PRIMARY KEY(term,card_key)) WITHOUT ROWID")
                    db.execSQL("CREATE INDEX terms_by_card ON terms(card_key,term)")
                    db.execSQL("CREATE VIEW logical_kv AS SELECT key,value FROM meta UNION ALL SELECT key,value FROM bodies UNION ALL SELECT key,value FROM entries UNION ALL SELECT key,value FROM cards")
                    for((k,v)in mapOf("m/schema" to "1","m/layout" to "compact-v1","m/generation" to "4"))db.execSQL("INSERT INTO meta VALUES(?,?)",arrayOf(k,v.toByteArray()))
                    db.execSQL("INSERT INTO bodies VALUES(?,?)",arrayOf("b/${SearchIndex.hex(old.card.id)}",old.toByteArray()))
                    db.execSQL("INSERT INTO cards VALUES(?,?,?,?,?,?,?,?,?)",arrayOf("r/${SearchIndex.hex(old.card.id)}",old.card.toByteArray(),1,"",0,0,"old0","old1","old2"))
                    db.version=legacyVersion
                }
                RelationalRuleStore(at,trackReplica=legacyVersion==2).use { store ->
                    check(store.rule(old.card.id)!!.conditionsCount==0 && store.rule(old.card.id)!!.card.createdAt==77L)
                    check(P.Rule.parseFrom(store.entry("migration-backup","command-library-v3:${old.card.id}")!!.value)==old)
                    for(sort in 0..4)for(reverse in listOf(false,true))check(allIds(store,P.Query.newBuilder().setSort(sort).setReverse(reverse).build())==listOf(old.card.id))
                    store.backupSource.verifyIntegrity()
                }
            }
            passed.put("legacy_relational_schemas_atomic_upgrade_and_original_backup")
            val original=repo.client!!.remote
            val legacyCalls=java.util.Collections.synchronizedList(mutableListOf<String>())
            val legacy=object:com.hewei.hukori.ipc.IHukoriStore.Stub() {
                override fun openGesture(id:String):android.os.ParcelFileDescriptor=error("legacy fixture")
                override fun commitGesture(mutation:android.os.ParcelFileDescriptor):ByteArray=error("legacy fixture")
                override fun registerClipboardListener(listener: com.hewei.hukori.ipc.IHukoriClipboardListener) {}
        override fun unregisterClipboardListener(listener: com.hewei.hukori.ipc.IHukoriClipboardListener) {}
        override fun openClipboard(id: String, kind: String): android.os.ParcelFileDescriptor = error("not supported in this fixture")
                override fun getTransportVersion()=2
                override fun request(bytes:ByteArray):ByteArray {
                    val operation=P.Request.parseFrom(bytes).operation;legacyCalls.add(operation)
                    check(operation in setOf("hello","status")) { "Old backend unexpectedly received $operation" }
                    return P.Response.newBuilder().setVersion(1).setEngine("sqlite").build().toByteArray()
                }
                override fun openRule(bytes:ByteArray):android.os.ParcelFileDescriptor=error("No reads from old backend")
                override fun registerListener(listener:com.hewei.hukori.ipc.IHukoriStoreListener){}
                override fun unregisterListener(listener:com.hewei.hukori.ipc.IHukoriStoreListener){}
            }
            try {
                repo.connectStore(legacy)
                waitFor {repo.connection.value==com.hewei.hukori.data.StoreConnectionState.INCOMPATIBLE}
                check(runCatching {repo.save(newCommandDefinition(true).copy(name="blocked"))}.isFailure)
                check(runCatching {repo.selectEngine("sqlite")}.isFailure)
                check(legacyCalls.all{it=="hello"})
            } finally {
                repo.connectStore(original.asBinder())
                waitFor {repo.connection.value==com.hewei.hukori.data.StoreConnectionState.CONNECTED}
            }
            passed.put("old_backend_rejects_writes_and_engine_selection")
            val command=newCommandDefinition(true).copy(id="owned-workbench-command",name="主页与编辑验证长标题需要显示省略号",description="这是一段比较长的指令描述，用于核对两行省略和小字号表现",createdAt=10000,actions=listOf(
                ScriptNode(id="owned-a",source="var veryLongPreview = '测试动作的两行省略，不应该占据整张卡片';\nveryLongPreview;"),
                ScriptNode(id="owned-b",source="40 + 2",enabled=false)))
            val auto=newCommandDefinition(false).copy(id="owned-workbench-auto",name="自动验证",createdAt=10,
                triggers=listOf(TriggerInstance(id="owned-trigger",spec=TriggerSpec(provider=Providers.BROADCAST,hook=null,broadcast=BroadcastSpec(actions=setOf("owned.event"))))),
                conditions=listOf(ScriptNode(id="owned-condition",source="true")),actions=listOf(ScriptNode(id="owned-auto-action",source="42")))
            repo.save(command);repo.save(auto);runBlocking {repo.edits.open(command.id,command,true).also { it.declineRecovery(); it.discard() };repo.edits.open(auto.id,auto,true).also { it.declineRecovery(); it.discard() };for(key in listOf("new-command","new-rule"))repo.edits.obtain(key).also { it.declineRecovery(); it.discard() }};repo.save(auto.copy(id="owned-workbench-auto-on",name="开启验证",enabled=true,createdAt=11))
            repeat(65){repo.save(newCommandDefinition(true).copy(id="owned-workbench-filler-$it",name="指令 ${it.toString().padStart(2,'0')}",createdAt=it.toLong()+1))}
            repo.setLayout(true,ListPreferences(columns=1));repo.setLayout(false,ListPreferences(columns=1));repo.runtime.value=fake
            repo.setAppearance{it.copy(themeMode="LIGHT",scalePercent=100)}
            waitFor{repo.directLayout.value.columns==1}
            activity=runner.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ui{activity!!.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)}
            click("布局");click("双列");waitFor{repo.directLayout.value.columns==2};await("指令 00")
            click("布局");click("单列");waitFor{repo.directLayout.value.columns==1};await("指令 00");passed.put("layout_change_retains_cards")
            click("command_sort");click("按名称");waitFor{repo.directLayout.value.sort=="NAME"}
            click("command_sort");click("倒序");waitFor{repo.directLayout.value.reverse};passed.put("sort_popup_and_reverse_persist")
            repo.setLayout(true,ListPreferences(columns=1));SystemClock.sleep(600)
            scrollTo("command_tile_${command.id}");longPress("command_tile_${command.id}")
            listOf("置顶","选择","创建桌面快捷","创建动态快捷","移除动态快捷","创建副本","编辑","分享","移动到集合","移出集合","指令记录","删除").forEach{scrollTo(it)}
            scrollTo("选择",true);click("选择");await("已选择 1 项");click("取消选择");longPress("command_tile_${command.id}");click("置顶")
            waitFor{repo.getRule(command.id).pinned};SystemClock.sleep(800);check(bounds("command_tile_${command.id}").top<650);capture("01-pinned-home")
            longPress("command_tile_${command.id}");click("取消置顶")
            waitFor{!repo.getRule(command.id).pinned};SystemClock.sleep(1200);await("command_tile_${command.id}")
            longPress("command_tile_${command.id}");click("置顶");waitFor{repo.getRule(command.id).pinned};SystemClock.sleep(1000)
            check(bounds("command_tile_${command.id}").top<650)
            passed.put("long_press_menu_selection_and_pin_reveal_across_pages")
            click("home_search_anchor");await("home_search_query");SystemClock.sleep(400);text("主页与编辑","home_search_query");await(command.name);capture("02-home-search")
            click("home_search_cancel");await("command_tile_${command.id}");passed.put("search_return_retains_home_anchor")
            click("command_tile_${command.id}");await("编辑一键指令");check(find(root(),"条件（可选）")==null);capture("03-direct-editor")
            val session=repo.edits.find(command.id)!!
            val before=bounds("node_row_owned-b").height()
            longPress("node_row_owned-b");menuClick("启用");check(session.working.value.actions[1].enabled);check(bounds("node_row_owned-b").height()==before)
            click("node_menu_owned-b");menuClick("禁用");check(!session.working.value.actions[1].enabled);check(bounds("node_row_owned-b").height()==before)
            capture("04-disabled-node");passed.put("disabled_node_keeps_height")
            longPress("node_row_owned-a");menuClick("复制");check(CommandClipboard.matching(CapabilityKind.ACTION).size==1)
            footerPaste(CapabilityKind.ACTION);check(session.working.value.actions.size==3)
            scrollTo("node_menu_owned-a",true);click("node_menu_owned-a");menuClick("复制");footerPaste(CapabilityKind.ACTION)
            await("粘贴动作");capture("05-clipboard");click("clipboard_entry_${CommandClipboard.entries.value.first().id}")
            await("编辑一键指令");check(session.working.value.actions.size==4);check(session.working.value.actions.map{it.id}.distinct().size==4)
            passed.put("single_and_multiple_clipboard_paste")
            scrollTo("node_menu_owned-a",true);click("node_menu_owned-a");menuClick("备注");text("节点备注");click("node_annotation_save");check(session.working.value.actions.first().note=="节点备注");check(session.working.value.actions.size==4)
            click("node_menu_owned-a");menuClick("出错时");click("继续执行后续动作");check(session.working.value.actions.first().continueOnError)
            click("node_menu_owned-a");menuClick("执行");waitFor{fake.definitions.isNotEmpty()};check(fake.definitions.last().actions.size==1 && fake.definitions.last().conditions.isEmpty())
            check(repo.getRule(command.id).actions.first().note.isEmpty());passed.put("note_error_policy_and_unsaved_single_action_execution")
            click("node_menu_owned-a");menuClick("排序");click("下移动作 1");click("action_order_save");check(session.working.value.actions[1].id=="owned-a");check(session.working.value.actions.size==4)
            val remove=session.working.value.actions.last().id;scrollTo("delete_node_$remove");click("delete_node_$remove");check(session.working.value.actions.size==3)
            check(find(root(),"移除节点")==null);click("command_save");await("command_tile_${command.id}")
            check(repo.getRule(command.id).actions[1].note=="节点备注");passed.put("reorder_delete_without_confirmation_and_explicit_save")
            click("自动指令");await(auto.name);click("command_enabled_filter");await("开启验证");check(find(root(),auto.name)==null)
            click("command_enabled_filter");await(auto.name);passed.put("enabled_filter")
            longPress("command_tile_${auto.id}")
            listOf("置顶","选择","执行动作","创建副本","编辑","分享","移动到集合中","移出集合","指令记录","另存为一键指令","删除").forEach{scrollTo(it)}
            menuClick("另存为一键指令");waitFor{repo.allCards(1).any{it.name=="${auto.name} · 副本"}}
            val copy=repo.getRule(repo.allCards(1).first{it.name=="${auto.name} · 副本"}.id)
            check(copy.conditions.isEmpty() && copy.triggerInstances().isEmpty() && copy.actions.size==1)
            click("command_tile_${auto.id}");await("编辑自动指令");check(find(root(),"command_description")==null)
            click("command_description_toggle");text("已有描述", "command_description");click("command_description_toggle");check(find(root(),"command_description")==null)
            click("node_menu_owned-trigger");menuClick("设置标签");text("标签甲");click("node_annotation_save")
            val autoSession=repo.edits.find(auto.id)!!;check(autoSession.working.value.triggerInstances().first().tag=="标签甲")
            scrollTo("node_menu_owned-condition");longPress("node_row_owned-condition");menuClick("取反");check(autoSession.working.value.conditions.first().invert)
            click("node_menu_owned-condition");menuClick("复制");footerPaste(CapabilityKind.CONDITION)
            check(autoSession.working.value.conditions.size==2 && CommandClipboard.entries.value.size==3)
            scrollTo("node_menu_owned-trigger",true);longPress("node_row_owned-trigger")
            listOf("在上方粘贴","在下方粘贴","复制","备注","设置标签","禁用").forEach{scrollTo(it)}
            menuClick("禁用");val triggerHeight=bounds("node_row_owned-trigger").height()
            click("node_menu_owned-trigger");menuClick("启用");check(bounds("node_row_owned-trigger").height()==triggerHeight)
            click("node_menu_owned-trigger");menuClick("复制");footerPaste(CapabilityKind.TRIGGER)
            check(autoSession.working.value.triggerInstances().size==2)
            val pastedTrigger=autoSession.working.value.triggerInstances().last().id
            click("delete_node_$pastedTrigger");check(autoSession.working.value.triggerInstances().size==1)
            scrollTo("node_menu_owned-condition");longPress("node_row_owned-condition")
            listOf("在上方粘贴","在下方粘贴","复制","备注","取反","禁用").forEach{scrollTo(it)}
            menuClick("禁用");val conditionHeight=bounds("node_row_owned-condition").height()
            click("node_menu_owned-condition");menuClick("启用");check(bounds("node_row_owned-condition").height()==conditionHeight)
            passed.put("trigger_and_condition_menus_disabled_height_and_typed_trigger_paste")
            scrollTo("delete_node_owned-trigger",true);click("delete_node_owned-trigger");check(autoSession.working.value.triggerInstances().isEmpty())
            capture("06-auto-editor");click("command_save");await(auto.name);click("command_tile_${auto.id}");await("command_description")
            passed.put("auto_description_trigger_tag_inversion_typed_paste_and_conversion")
            back();click("添加指令");click("新建");await("新建自动指令");check(repo.edits.find("new-rule")!!.working.value.actions.isEmpty());capture("07-new-auto")
            back();click("一键指令");click("添加指令");click("新建");await("新建一键指令");check(find(root(),"command_description")==null);click("command_description_toggle");await("command_description");capture("08-new-direct")
            val fresh=repo.edits.find("new-command")!!
            click("add_node_ACTION");click("JavaScript");await("编辑脚本");back();await("新建一键指令")
            val anchor=fresh.working.value.actions.single().id;check(fresh.working.value.actions.single().source.isEmpty())
            click("node_menu_$anchor");click("在上方插入");click("MVEL 表达式");await("编辑脚本");back();await("新建一键指令")
            check(fresh.working.value.actions.map{it.language}==listOf(Language.MVEL,Language.JS))
            click("node_menu_$anchor");click("在下方插入");click("Shell 命令");await("编辑脚本");back();await("新建一键指令")
            check(fresh.working.value.actions.map{it.language}==listOf(Language.MVEL,Language.JS,Language.SHELL));check(fresh.working.value.actions.all{it.source.isEmpty()})
            click("node_menu_$anchor");click("在上方粘贴");await("粘贴动作");back();check(fresh.working.value.actions.size==3)
            click("node_menu_$anchor");menuClick("备注");text("取消的备注");click("取消");check(fresh.working.value.actions[1].note.isEmpty())
            val initialIds=fresh.working.value.actions.map{it.id}
            click("node_menu_$anchor");menuClick("排序");click("下移动作 1");back();check(fresh.working.value.actions.map{it.id}==initialIds)
            click("node_menu_$anchor");menuClick("排序");drag("action_drag_${initialIds[0]}","action_drag_${initialIds[2]}");capture("10-drag-order");click("action_order_save")
            check(fresh.working.value.actions.map{it.id}==listOf(initialIds[1],initialIds[2],initialIds[0]))
            click("node_menu_$anchor");click("在上方粘贴");await("粘贴动作");click("clipboard_entry_${CommandClipboard.matching(CapabilityKind.ACTION).first().id}")
            check(fresh.working.value.actions[1].id==anchor)
            click("node_menu_$anchor");click("在下方粘贴");await("粘贴动作");click("clipboard_entry_${CommandClipboard.matching(CapabilityKind.ACTION).first().id}")
            check(fresh.working.value.actions.size==5 && fresh.working.value.actions[1].id==anchor)
            scrollTo("action_section_menu",true);click("action_section_menu");await("执行动作");click("动作记录");await("等待一次触动");back();await("新建一键指令");SystemClock.sleep(350)
            back();click("放弃");waitFor{repo.edits.find("new-command")==null}
            passed.put("blank_action_creation_adjacent_insert_paste_cancel_drag_and_logs")
            click("command_tile_${command.id}");repo.setAppearance{it.copy(themeMode="DARK",scalePercent=130)};SystemClock.sleep(700);capture("09-dark-large-text")
            passed.put("empty_forms_and_dark_large_font")
            File(directory,"result.json").writeText(JSONObject().put("passed",passed).put("failures",0).toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply{putString("passed",passed.toString());putString("artifacts",directory.path)})
        } catch(e:Throwable) {
            runCatching{File(directory,"failure-tree.txt").writeText(dump(root()));capture("failure")}
            File(directory,"result.json").writeText(JSONObject().put("passed",passed).put("error",android.util.Log.getStackTraceString(e)).toString(2))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply{putString("stack",android.util.Log.getStackTraceString(e));putString("artifacts",directory.path)})
        } finally {repo.runtime.value=null;runCatching{ui{activity?.finish()}}}
    }
}
