package com.hewei.hukori.ui

import com.hewei.hukori.ui.icons.IconEntry

/** User tasks take priority over the icon library that happens to supply a drawing. */
internal object IconCategories {
    val common=listOf("Bolt","AccountTree","Code","Terminal","TouchApp","Notifications","Schedule","Timer","Wifi","Bluetooth","Settings","TextFields","Folder","Search","ContentCopy","Delete","Check","Add","Remove","PlayArrow","Visibility","CameraAlt","VolumeUp","LocationOn")
    private val vocabulary=linkedMapOf(
        "流程与逻辑" to listOf("code", "terminal", "tree", "branch", "flow", "rule", "bolt", "play", "pause", "stop", "filter", "swap", "repeat"),
        "时间与日程" to listOf("time", "clock", "alarm", "schedule", "calendar", "event", "history"),
        "通知与交流" to listOf("notification", "message", "chat", "mail", "sms", "call", "reply"),
        "屏幕与交互" to listOf("touch", "swipe", "screen", "visibility", "brightness", "keyboard", "mouse", "gesture", "text"),
        "网络与连接" to listOf("wifi", "bluetooth", "network", "signal", "cell", "cloud", "link", "cast", "router"),
        "文件与数据" to listOf("folder", "file", "copy", "paste", "storage", "data", "save", "download", "upload", "archive", "list"),
        "设备与系统" to listOf("settings", "tune", "battery", "power", "device", "phone", "lock", "security", "memory", "usb"),
        "位置与出行" to listOf("location", "map", "navigation", "directions", "car", "train", "flight", "walk"),
        "图片与声音" to listOf("camera", "photo", "image", "music", "audio", "volume", "mic", "video", "movie"),
        "编辑与整理" to listOf("add", "remove", "delete", "edit", "check", "close", "search", "sort", "drag", "undo", "redo", "favorite", "home"),
    )
    val names=listOf("常用","最近使用","全部")+vocabulary.keys+listOf("其他","应用")
    private val synonyms = mapOf(
        "闪电" to listOf("bolt", "flash", "zap"),
        "雷电" to listOf("bolt", "flash"),
        "流程" to listOf("tree", "branch", "flow", "rule"),
        "分支" to listOf("tree", "branch", "fork"),
        "代码" to listOf("code", "terminal", "script"),
        "脚本" to listOf("code", "terminal"),
        "终端" to listOf("terminal", "console"),
        "时间" to listOf("time", "clock", "schedule", "timer"),
        "定时" to listOf("alarm", "timer", "schedule", "clock"),
        "闹钟" to listOf("alarm", "clock"),
        "时钟" to listOf("clock", "time", "watch"),
        "日历" to listOf("calendar", "event", "date"),
        "通知" to listOf("notification", "bell", "alert"),
        "消息" to listOf("message", "chat", "mail", "sms"),
        "短信" to listOf("sms", "message"),
        "邮件" to listOf("mail", "email"),
        "电话" to listOf("call", "phone"),
        "屏幕" to listOf("screen", "display", "monitor"),
        "触摸" to listOf("touch", "tap", "gesture"),
        "点击" to listOf("touch", "click", "tap"),
        "手势" to listOf("gesture", "swipe", "touch"),
        "亮度" to listOf("brightness", "sun", "light"),
        "键盘" to listOf("keyboard", "key"),
        "鼠标" to listOf("mouse"),
        "文字" to listOf("text", "font", "type"),
        "文本" to listOf("text", "notes"),
        "网络" to listOf("wifi", "network", "signal", "globe", "http"),
        "无线" to listOf("wifi", "wlan"),
        "蓝牙" to listOf("bluetooth"),
        "云" to listOf("cloud"),
        "链接" to listOf("link", "url"),
        "文件" to listOf("file", "folder", "doc", "archive"),
        "文件夹" to listOf("folder", "directory"),
        "下载" to listOf("download"),
        "上传" to listOf("upload"),
        "保存" to listOf("save", "disk"),
        "复制" to listOf("copy", "duplicate"),
        "粘贴" to listOf("paste", "clipboard"),
        "设置" to listOf("settings", "tune", "gear"),
        "电池" to listOf("battery", "power", "charge"),
        "电量" to listOf("battery", "power"),
        "锁" to listOf("lock", "security", "shield"),
        "锁屏" to listOf("lock", "screen"),
        "安全" to listOf("security", "shield", "lock"),
        "定位" to listOf("location", "gps", "pin", "map"),
        "位置" to listOf("location", "map", "navigation"),
        "地图" to listOf("map", "navigation"),
        "相机" to listOf("camera", "photo"),
        "拍照" to listOf("camera", "photo"),
        "图片" to listOf("image", "photo", "gallery"),
        "照片" to listOf("photo", "image", "camera"),
        "音乐" to listOf("music", "audio", "headphone"),
        "声音" to listOf("volume", "audio", "sound", "speaker"),
        "音量" to listOf("volume", "sound", "speaker"),
        "静音" to listOf("mute", "volume"),
        "麦克风" to listOf("mic", "record"),
        "录音" to listOf("mic", "record"),
        "视频" to listOf("video", "movie", "play"),
        "播放" to listOf("play", "arrow"),
        "暂停" to listOf("pause"),
        "停止" to listOf("stop"),
        "搜索" to listOf("search", "find"),
        "查找" to listOf("search", "find"),
        "删除" to listOf("delete", "trash", "remove"),
        "编辑" to listOf("edit", "pen", "pencil"),
        "添加" to listOf("add", "plus"),
        "新增" to listOf("add", "plus"),
        "关闭" to listOf("close", "cancel"),
        "完成" to listOf("check", "done", "ok"),
        "确认" to listOf("check", "done", "ok"),
        "收藏" to listOf("favorite", "star", "heart"),
        "主页" to listOf("home"),
        "首页" to listOf("home"),
        "刷新" to listOf("refresh", "sync", "reload"),
        "眼睛" to listOf("visibility", "eye", "show", "hide"),
        "隐藏" to listOf("hide", "visibility"),
        "显示" to listOf("show", "visibility"),
        "分享" to listOf("share"),
        "应用" to listOf("app", "apps", "widget"),
    )
    private val commonIds=common.mapTo(hashSetOf()){ "material:$it" }
    private val words=Regex("\\s+")
    fun matches(name:String,category:String):Boolean=vocabulary[category]?.any{name.contains(it,true)}==true
    fun searchWords(query:String):List<String> = query.trim().split(words).filter(String::isNotEmpty)
    fun matchesName(name:String,words:List<String>):Boolean = words.all { term ->
        if (name.contains(term, true)) return@all true
        val expanded = buildList {
            synonyms.forEach { (cn, enList) ->
                if (cn.contains(term) || term.contains(cn)) addAll(enList)
            }
            vocabulary.forEach { (cat, enList) ->
                if (cat.contains(term, true)) addAll(enList)
            }
        }
        expanded.any { name.contains(it, true) }
    }
    fun filter(entries:List<IconEntry>,family:String,category:String,query:String,recent:List<String>):List<IconEntry> {
        val terms=searchWords(query)
        return entries.filter { entry ->
            if (terms.isNotEmpty()) {
                matchesName(entry.name, terms) || entry.family.contains(query.trim(), true)
            } else {
                (family=="全部" || entry.family.equals(family,true)) &&
                    inCategory(entry.id,entry.name,category,recent)
            }
        }.let { if(category=="最近使用" && terms.isEmpty())it.sortedBy{entry->recent.indexOf(entry.id)}else it }
    }
    fun inCategory(id:String,name:String,category:String,recent:List<String>):Boolean=when(category) {
        "全部"->true
        "常用"->id in commonIds
        "最近使用"->id in recent
        "应用"->id.startsWith("app://")
        "其他"->!id.startsWith("app://") && vocabulary.keys.none{matches(name,it)}
        else->matches(name,category)
    }
}
