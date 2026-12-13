// Prior 26659f7 search implementation for same-device comparison; test APK only.
package com.hewei.hukori.validation

/** User tasks take priority over the icon library that happens to supply a drawing. */
internal object UnifiedIconCategoryBaseline {
    val common=listOf("Bolt","AccountTree","Code","Terminal","TouchApp","Notifications","Schedule","Timer","Wifi","Bluetooth","Settings","TextFields","Folder","Search","ContentCopy","Delete","Check","Add","Remove","PlayArrow","Visibility","CameraAlt","VolumeUp","LocationOn")
    private val vocabulary=linkedMapOf(
        "流程与逻辑" to listOf("code" to "代码脚本", "terminal" to "终端命令", "tree" to "流程分支", "branch" to "分支判断", "flow" to "流程", "rule" to "规则条件", "bolt" to "触发自动化", "play" to "运行执行", "pause" to "暂停停用", "stop" to "停止", "filter" to "筛选匹配", "swap" to "交换取反", "repeat" to "重复循环"),
        "时间与日程" to listOf("time" to "时间计时", "clock" to "时钟", "alarm" to "闹钟", "schedule" to "定时计划", "calendar" to "日历星期", "event" to "事件日程", "history" to "历史最近"),
        "通知与交流" to listOf("notification" to "通知提醒", "message" to "消息短信", "chat" to "聊天", "mail" to "邮件", "sms" to "短信", "call" to "通话", "reply" to "回复"),
        "屏幕与交互" to listOf("touch" to "触摸点击长按", "swipe" to "滑动手势", "screen" to "屏幕截图", "visibility" to "显示隐藏查看", "brightness" to "亮度", "keyboard" to "键盘输入", "mouse" to "鼠标", "gesture" to "手势", "text" to "文本输入"),
        "网络与连接" to listOf("wifi" to "无线网络", "bluetooth" to "蓝牙", "network" to "网络", "signal" to "信号", "cell" to "移动数据", "cloud" to "云端", "link" to "链接连接", "cast" to "投屏", "router" to "路由"),
        "文件与数据" to listOf("folder" to "文件夹集合", "file" to "文件", "copy" to "复制", "paste" to "粘贴", "storage" to "存储数据库", "data" to "数据", "save" to "保存", "download" to "下载", "upload" to "上传", "archive" to "归档", "list" to "列表清单"),
        "设备与系统" to listOf("settings" to "设置", "tune" to "管理配置", "battery" to "电池电量", "power" to "电源", "device" to "设备", "phone" to "手机电话", "lock" to "锁屏锁定", "security" to "安全", "memory" to "内存", "usb" to "USB连接"),
        "位置与出行" to listOf("location" to "位置定位", "map" to "地图", "navigation" to "导航", "directions" to "方向路线", "car" to "汽车", "train" to "火车", "flight" to "飞行飞机", "walk" to "步行"),
        "图片与声音" to listOf("camera" to "相机拍照", "photo" to "照片图片", "image" to "图片", "music" to "音乐", "audio" to "音频", "volume" to "音量声音", "mic" to "麦克风录音", "video" to "视频", "movie" to "电影"),
        "编辑与整理" to listOf("add" to "新增添加", "remove" to "移除停用", "delete" to "删除", "edit" to "编辑重命名", "check" to "确认完成", "close" to "关闭取消", "search" to "搜索查找", "sort" to "排序整理", "drag" to "拖动排序", "undo" to "撤销", "redo" to "重做", "favorite" to "喜欢收藏", "home" to "主页桌面"),
    )
    val names=listOf("常用","最近使用","全部")+vocabulary.keys+listOf("其他","应用")
    fun matches(name:String,category:String):Boolean=vocabulary[category]?.any{name.contains(it.first,true)}==true
    fun keywords(name:String)=vocabulary.values.flatten().filter{name.contains(it.first,true)}.joinToString(" "){it.second}
    fun inCategory(id:String,name:String,category:String,recent:List<String>):Boolean=when(category) {
        "全部"->true
        "常用"->id in common.map{"material:$it"}
        "最近使用"->id in recent
        "应用"->id.startsWith("app://")
        "其他"->!id.startsWith("app://") && vocabulary.keys.none{matches(name,it)}
        else->matches(name,category)
    }
}
