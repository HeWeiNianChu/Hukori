package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable enum class InputMethod { AUTO, CONNECTION, SET_TEXT, PASTE, KEYBOARD, NODE, TOUCH, MOUSE, WHEEL }
@Serializable enum class InputTargetKind { FOCUSED, NODE, POINT, CONTEXT }
@Serializable enum class InputCoordinateSpace { PIXEL, PERCENT, NODE_PERCENT }
@Serializable enum class InputTextOperation { INSERT, REPLACE, APPEND }
@Serializable enum class InputTextChunks { ALL, GRAPHEME, COUNT, LINE }
@Serializable enum class InputCursor { AFTER, START, END, SELECT }
@Serializable enum class InputCurve { LINEAR, EASE_IN, EASE_OUT, EASE_IN_OUT }
@Serializable enum class InputDirection { UP, DOWN, LEFT, RIGHT, FORWARD, BACKWARD, TOP, BOTTOM, POSITION }
@Serializable data class InputPoint(val x: Double, val y: Double)
@Serializable data class InputNodeReference(val userId: Int, val displayId: Int, val windowId: Int,
    val windowGeneration: Long, val nodeId: String, val packageName: String = "", val source: String = "SYSTEM_NODE")
@Serializable data class InputTargetSpec(
    val kind: InputTargetKind = InputTargetKind.POINT, val displayId: Int = 0,
    val packages: Set<String> = emptySet(), val viewId: String = "", val className: String = "",
    val text: TextMatchSpec = TextMatchSpec(), val description: TextMatchSpec = TextMatchSpec(),
    val windowTypes: Set<Int> = emptySet(), val region: ScreenRect? = null, val index: Int = 1,
    val waitMs: Long = 3000, val point: InputPoint = InputPoint(50.0, 50.0),
    val space: InputCoordinateSpace = InputCoordinateSpace.PERCENT,
    val offset: InputPoint = InputPoint(0.0, 0.0), val findParent: Boolean = false,
    val enhancedPackages: Set<String> = emptySet(), val reference: InputNodeReference? = null,
) {
    fun query() = ScreenQuery(displayId = displayId, packages = packages, windowTypes = windowTypes,
        region = region, enhancedPackages = enhancedPackages, timeoutMs = 3000, eventMode = ScreenCaptureMode.EVERY_CHANGE)
}
@Serializable data class InputActionSpec(
    val provider: String, val method: InputMethod, val target: InputTargetSpec,
    val text: String = "", val operation: InputTextOperation = InputTextOperation.INSERT,
    val chunks: InputTextChunks = InputTextChunks.ALL, val chunkSize: Int = 1,
    val intervalMinMs: Long = 100, val intervalMaxMs: Long = 100, val focus: Boolean = true,
    val cursor: InputCursor = InputCursor.AFTER, val editorAction: String = "NONE", val restoreClipboard: Boolean = true,
    val count: Int = 1, val doubleClick: Boolean = false, val pressMs: Long = 50, val durationMs: Long = 300,
    val points: List<InputPoint> = emptyList(), val curve: InputCurve = InputCurve.LINEAR, val sampleHz: Int = 60,
    val direction: InputDirection = InputDirection.UP, val distance: Double = 60.0, val wheelStep: Double = 3.0,
    val row: Int = 0, val column: Int = 0, val maxScrolls: Int = 100, val scrollTimeoutMs: Long = 30000,
    val mouseButton: String = "PRIMARY",
    val editAction: String = "COPY",
)

/** Four native actions share one validated configuration contract and target model. */
object InputActions {
    const val EDIT_FOCUSED = "system.input.edit_text"
    const val EDIT_NODE = "system.input.edit_node"
    val editors = setOf(EDIT_FOCUSED, EDIT_NODE)
    val editOperations = listOf("SELECT_ALL", "CUT", "COPY", "PASTE", "SELECT_ALL_PASTE", "UNDO", "REDO", "START_SELECTION", "STOP_SELECTION")
    fun editLabel(value: String) = when(value) {
        "SELECT_ALL" -> "全选"; "CUT" -> "剪切"; "COPY" -> "复制"; "PASTE" -> "粘贴"; "SELECT_ALL_PASTE" -> "全选并粘贴"
        "UNDO" -> "撤销"; "REDO" -> "重做"; "START_SELECTION" -> "开始选择文本"; "STOP_SELECTION" -> "停止选择文本"; else -> value
    }
    const val TEXT = "system.input.text"
    const val CLICK = "system.input.click"
    const val SWIPE = "system.input.swipe"
    const val LONG_PRESS = "system.input.long_press"
    const val MIN_RUNTIME_VERSION = 32
    val providers = linkedSetOf(TEXT, CLICK, SWIPE, LONG_PRESS, EDIT_FOCUSED, EDIT_NODE)
    val methods = mapOf(
        EDIT_FOCUSED to listOf(InputMethod.CONNECTION), EDIT_NODE to listOf(InputMethod.CONNECTION),
        TEXT to listOf(InputMethod.AUTO, InputMethod.CONNECTION, InputMethod.SET_TEXT, InputMethod.PASTE, InputMethod.KEYBOARD),
        CLICK to listOf(InputMethod.AUTO, InputMethod.NODE, InputMethod.TOUCH, InputMethod.MOUSE),
        SWIPE to listOf(InputMethod.TOUCH, InputMethod.WHEEL, InputMethod.NODE),
        LONG_PRESS to listOf(InputMethod.TOUCH, InputMethod.NODE),
    )
    val titles = mapOf(EDIT_FOCUSED to "编辑当前输入框", EDIT_NODE to "编辑指定控件", TEXT to "输入文本", CLICK to "点击", SWIPE to "滑动", LONG_PRESS to "长按")
    val literalKeys = setOf("method", "target", "space", "matchTextMode", "matchTextCombination", "descriptionMode", "descriptionCombination",
        "editAction", "operation", "chunks", "cursor", "editorAction", "curve", "direction", "mouseButton", "clickKind", "focus", "findParent", "restoreClipboard", "pathMode")
    fun values(node: ScriptNode) = node.configuration + node.boundParameters
    fun defaultMethod(provider: String) = if(provider in editors) "CONNECTION" else if(provider in setOf(SWIPE, LONG_PRESS)) "TOUCH" else "AUTO"
    fun defaultTarget(provider: String) = if(provider == EDIT_NODE) "NODE" else if(provider == TEXT || provider == EDIT_FOCUSED) "FOCUSED" else "POINT"
    fun parse(node: ScriptNode, deferred: Boolean = false, validatePatterns: Boolean = true): InputActionSpec = parse(node.provider, values(node), deferred, validatePatterns)
    fun parse(provider: String, rawValues: Map<String, JsonElement>, deferred: Boolean = false, validatePatterns: Boolean = true): InputActionSpec {
        require(provider in providers) { "未知输入动作" }
        if(provider in editors) {
            val selected=if(provider==EDIT_FOCUSED)"FOCUSED" else (rawValues["target"] as? JsonPrimitive)?.content ?: "NODE"
            require(selected in if(provider==EDIT_FOCUSED)setOf("FOCUSED")else setOf("NODE","CONTEXT")){"编辑目标无效"}
            val action=(rawValues["editAction"] as? JsonPrimitive)?.content ?: "COPY"
            require(action in editOperations){"文本编辑操作无效"}
            val source=rawValues + mapOf("method" to JsonPrimitive("CONNECTION"),"target" to JsonPrimitive(selected),
                "focus" to JsonPrimitive(true),"restoreClipboard" to JsonPrimitive(false),"operation" to JsonPrimitive("INSERT"),
                "chunks" to JsonPrimitive("ALL"),"cursor" to JsonPrimitive("AFTER"),"editorAction" to JsonPrimitive("NONE"),"text" to JsonPrimitive(""))
            return parse(TEXT,source,deferred,validatePatterns).copy(provider=provider,editAction=action)
        }
        // Hidden branch values remain in the draft, but do not constrain a different execution method.
        fun raw(key: String, fallback: String) = (rawValues[key] as? JsonPrimitive)?.content ?: fallback
        val selectedMethod=raw("method",defaultMethod(provider))
        val selectedTarget=raw("target",defaultTarget(provider))
        val inactive=buildSet {
            if(provider!=TEXT) addAll(listOf("text","operation","chunks","chunkSize","focus","cursor","editorAction","restoreClipboard"))
            else {
                if(raw("chunks","ALL")!="COUNT")add("chunkSize")
                if(raw("chunks","ALL")=="ALL")addAll(listOf("intervalMinMs","intervalMaxMs"))
                if(selectedMethod!="PASTE")add("restoreClipboard")
            }
            if(provider!=CLICK)addAll(listOf("clickKind","pressMs","mouseButton"))
            if(provider==CLICK && selectedMethod!="MOUSE")add("mouseButton")
            if(selectedTarget!="NODE")addAll(listOf("viewId","matchText","matchTextMode","matchTextCombination","description","descriptionMode","descriptionCombination"))
            if(selectedTarget=="POINT")addAll(listOf("packages","className","nodeIndex","waitMs","findParent"))
            if(provider!=SWIPE || selectedMethod!="TOUCH")addAll(listOf("points","pathMode","startX","startY","endX","endY","curve","sampleHz","distance"))
            else when(raw("pathMode","DIRECTION")) {
                "DIRECTION"->addAll(listOf("points","startX","startY","endX","endY"))
                "POINTS"->addAll(listOf("points","distance","direction"))
                "PATH"->addAll(listOf("startX","startY","endX","endY","distance","direction"))
            }
            if(provider!=SWIPE || selectedMethod!="WHEEL")add("wheelStep")
            if(provider!=SWIPE || selectedMethod!="NODE")addAll(listOf("row","column","maxScrolls","scrollTimeoutMs"))
            else {
                if(raw("direction","UP")!="POSITION")addAll(listOf("row","column"))
                if(raw("direction","UP") !in setOf("TOP","BOTTOM"))add("maxScrolls")
            }
            if(provider !in setOf(SWIPE,LONG_PRESS) || selectedMethod!="TOUCH")add("durationMs")
            if(provider==SWIPE || provider==LONG_PRESS) add("pressMs")
        }
        val values=rawValues.filterKeys { it !in inactive }
        fun text(key: String, fallback: String = ""): String {
            val v = values[key] ?: return fallback
            require(v is JsonPrimitive && v != JsonNull) { "$key 必须是文本或数值" }
            val s = v.content
            return if(deferred && key !in literalKeys && InputReferences.mayDeferValidation(s)) fallback else s
        }
        fun number(key: String, fallback: Double, min: Double, max: Double): Double =
            (text(key, fallback.toString()).toDoubleOrNull() ?: error("$key 必须是数字")).also { require(it.isFinite() && it in min..max) { "$key 超出范围 $min–$max" } }
        fun integer(key: String, fallback: Long, min: Long, max: Long): Long =
            (text(key, fallback.toString()).toLongOrNull() ?: error("$key 必须是整数")).also { require(it in min..max) { "$key 超出范围 $min–$max" } }
        fun bool(key: String, fallback: Boolean) = text(key, fallback.toString()).toBooleanStrictOrNull() ?: error("$key 必须为 true 或 false")
        fun <T : Enum<T>> option(key: String, fallback: T, choices: List<T>) = choices.firstOrNull { it.name == text(key, fallback.name) } ?: error("$key 选项无效")
        fun lines(key: String) = text(key).lines().map(String::trim).filter(String::isNotEmpty)
        fun match(key: String): TextMatchSpec {
            val p = lines(key); require(p.size <= 128 && p.sumOf { it.length } <= 32768)
            val mode = option("${key}Mode", TextMatchMode.CONTAINS, TextMatchMode.entries)
            if(validatePatterns && mode in setOf(TextMatchMode.REGEX_CONTAINS, TextMatchMode.REGEX_FULL)) p.forEach { Regex(it) }
            return TextMatchSpec(p, mode, option("${key}Combination", MatchCombination.ANY, MatchCombination.entries))
        }
        val method = option("method", InputMethod.valueOf(defaultMethod(provider)), methods.getValue(provider))
        val kind = option("target", InputTargetKind.valueOf(defaultTarget(provider)), InputTargetKind.entries)
        val space = option("space", if(kind != InputTargetKind.POINT) InputCoordinateSpace.NODE_PERCENT else InputCoordinateSpace.PERCENT, InputCoordinateSpace.entries)
        val coordinateMax = if(space == InputCoordinateSpace.PIXEL) 100000.0 else 100.0
        fun point(x: String, y: String, dx: Double = 50.0, dy: Double = 50.0) = InputPoint(number(x,dx,0.0,coordinateMax), number(y,dy,0.0,coordinateMax))
        val region = text("region").takeIf(String::isNotBlank)?.let { raw ->
            val a = raw.split(',').map { it.trim().toIntOrNull() ?: error("区域需为左,上,右,下像素坐标") }
            require(a.size == 4 && a[0]>=0 && a[1]>=0 && a[2]>a[0] && a[3]>a[1]) { "区域无效" };ScreenRect(a[0],a[1],a[2],a[3])
        }
        val reference = if(kind == InputTargetKind.CONTEXT) values["targetRef"]?.let {
            val raw = if(it is JsonPrimitive) it.content else it.toString()
            if(deferred && InputReferences.mayDeferValidation(raw)) null else Wire.json.decodeFromString<InputNodeReference>(raw)
        } else null
        if(kind == InputTargetKind.CONTEXT && !deferred) require(reference != null) { "请提供控件引用" }
        val target = InputTargetSpec(kind, integer("displayId",0,0,Int.MAX_VALUE.toLong()).toInt(), lines("packages").toSet(),
            text("viewId"), text("className"), match("matchText"), match("description"),
            lines("windowTypes").map { it.toIntOrNull()?.takeIf { n -> n in 1..6 } ?: error("窗口类型无效") }.toSet(),
            region, integer("nodeIndex",1,1,50000).toInt(), integer("waitMs",3000,0,600000), point("x","y"), space,
            InputPoint(number("offsetX",0.0,-100000.0,100000.0),number("offsetY",0.0,-100000.0,100000.0)),
            bool("findParent",false),lines("enhancedPackages").toSet(),reference)
        val pathMode=text("pathMode","DIRECTION");require(pathMode in setOf("DIRECTION","POINTS","PATH")){"轨迹方式无效"}
        val paths = text("points").takeIf { pathMode=="PATH" && provider==SWIPE && method==InputMethod.TOUCH }?.takeIf(String::isNotBlank)?.lines()?.filter(String::isNotBlank)?.map { line ->
            val p=line.split(',').map { it.trim().toDoubleOrNull() ?: error("轨迹每行应为 x,y") }
            require(p.size==2 && p.all { it.isFinite() && it in 0.0..coordinateMax }) { "轨迹坐标无效" };InputPoint(p[0],p[1])
        }.orEmpty()
        require(paths.isEmpty() || paths.size in 2..256) { "轨迹需要 2–256 个点" }
        val route = if(paths.isNotEmpty())paths else if(pathMode=="POINTS") listOf(point("startX","startY",50.0,80.0),point("endX","endY",50.0,20.0)) else emptyList()
        if(provider==SWIPE && method==InputMethod.TOUCH && pathMode=="PATH")require(paths.size>=2){"多点轨迹至少需要两个点"}
        if(kind==InputTargetKind.CONTEXT && !(deferred && InputReferences.mayDeferValidation((values["targetRef"] as? JsonPrimitive)?.content.orEmpty())))require(reference!=null){"请输入上下文节点引用"}
        val min = integer("intervalMinMs",100,0,3600000)
        val max = integer("intervalMaxMs",min,min,3600000)
        val clickKind=text("clickKind","SINGLE");require(clickKind in setOf("SINGLE","DOUBLE","REPEAT"))
        val result = InputActionSpec(provider, method, target, text("text"),
            option("operation",InputTextOperation.INSERT,InputTextOperation.entries), option("chunks",InputTextChunks.ALL,InputTextChunks.entries),
            integer("chunkSize",1,1,65536).toInt(),min,max,bool("focus",true),option("cursor",InputCursor.AFTER,InputCursor.entries),
            text("editorAction","NONE").also {require(it in setOf("NONE","DONE","GO","NEXT","PREVIOUS","SEARCH","SEND","ENTER"))},bool("restoreClipboard",true),
            if(provider==CLICK && clickKind=="SINGLE")1 else if(provider==CLICK && clickKind=="DOUBLE")2 else integer("count",1,1,10000).toInt(),
            provider==CLICK && clickKind=="DOUBLE",integer("pressMs",50,1,10000),integer("durationMs",if(provider==LONG_PRESS)1000 else 300,1,3600000),
            route,option("curve",InputCurve.LINEAR,InputCurve.entries),integer("sampleHz",60,1,120).toInt(),
            option("direction",InputDirection.UP,InputDirection.entries),number("distance",60.0,0.01,coordinateMax),number("wheelStep",3.0,0.01,100000.0),
            integer("row",0,0,Int.MAX_VALUE.toLong()).toInt(),integer("column",0,0,Int.MAX_VALUE.toLong()).toInt(),
            integer("maxScrolls",100,1,10000).toInt(),integer("scrollTimeoutMs",30000,100,3600000),
            text("mouseButton","PRIMARY").also {require(it in setOf("PRIMARY","SECONDARY","TERTIARY"))})
        require(result.text.length<=1_000_000) { "输入文本过长" }
        if(provider == TEXT) require(kind != InputTargetKind.POINT) { "输入文本需要焦点或控件目标" }
        if(method == InputMethod.NODE) require(kind != InputTargetKind.POINT) { "控件方式需要控件目标" }
        if(method == InputMethod.WHEEL) require(result.direction in setOf(InputDirection.UP,InputDirection.DOWN,InputDirection.LEFT,InputDirection.RIGHT)) { "滚轮使用上下左右方向" }
        if(provider==SWIPE && method==InputMethod.TOUCH) require(result.direction in setOf(InputDirection.UP,InputDirection.DOWN,InputDirection.LEFT,InputDirection.RIGHT)) { "手指滑动使用上下左右方向" }
        if(space==InputCoordinateSpace.NODE_PERCENT)require(kind!=InputTargetKind.POINT){"控件内坐标需要控件目标"}
        require(result.count.toLong() * (result.durationMs + result.intervalMaxMs) <= 86_400_000L) { "重复操作总时间超过一天" }
        return result
    }
    fun resolve(node: ScriptNode, source: InputReferences.Source, validatePatterns: Boolean = true): InputActionSpec {
        val resolved=values(node).mapValues { (key,value) ->
            if(key in literalKeys || value !is JsonPrimitive || !value.isString) value else {
                val v=InputReferences.resolve(value.content,source).value
                when(v) { is JsonElement->v;is InputNodeReference->Wire.json.encodeToJsonElement(v);else->JsonPrimitive(InputReferences.render(v)) }
            }
        }
        return parse(node.provider,resolved,validatePatterns=validatePatterns)
    }
    val definitions by lazy { providers.map { id -> CapabilityDefinition(id="builtin.$id", name=titles.getValue(id), category="输入与交互",
        description=when(id) {EDIT_FOCUSED,EDIT_NODE->"通过真实输入连接执行文本编辑；指定控件必须唯一且可编辑。接受请求不代表后续业务完成。";TEXT->"多种方式输入文字，支持光标插入和间隔输入";CLICK->"按坐标、控件 ID、文字或描述点击";SWIPE->"手指滑动、鼠标滚轮或控件滚动";else->"按住指定时长，或触发控件长按行为"},
        keywords=listOf("输入","点击","滑动","长按","控件","坐标","滚轮","文本"), icon="material:"+when(id){TEXT->"TextFields";CLICK->"TouchApp";SWIPE->"Swipe";else->"PanTool"},
        script=ScriptNode(provider=id), outputs="inputResult：实际方式、目标引用、完成数量与提交阶段", createdAt=0) } }
}

/** Matches one target at a time; ALL never combines fields from unrelated nodes. */
class InputTargetSelector(private val spec: InputTargetSpec) {
    fun select(snapshot:ScreenSnapshot,editable:Boolean=false):ScreenNode? = selectCandidates(candidates(snapshot,editable))
    fun editableTarget(snapshot: ScreenSnapshot): ScreenNode? = selectCandidates(candidates(snapshot), uniqueEditable = true)
    /** A remote matcher returns the same ordered subset; selection and uniqueness stay local. */
    fun selectCandidates(matches: List<ScreenNode>, uniqueEditable: Boolean = false): ScreenNode? {
        if (!uniqueEditable) return matches.getOrNull(spec.index - 1)
        require(matches.size <= 1) { "文本编辑目标不唯一，请缩小控件条件" }
        return matches.singleOrNull()?.also {
            require(it.editable) { "目标需要可编辑的控件" }
        }
    }
    fun candidates(snapshot: ScreenSnapshot, editable: Boolean = false): List<ScreenNode> =
        structuralCandidates(snapshot, editable).filter { n ->
            TriggerTextMatching.matches(spec.text, listOfNotNull(n.text, n.hintText.takeIf { n.text.isNullOrEmpty() })) &&
                TriggerTextMatching.matches(spec.description, listOfNotNull(n.contentDescription))
        }
    /** No user regex runs here; callers may safely isolate matching of this immutable subset. */
    fun structuralCandidates(snapshot: ScreenSnapshot, editable: Boolean = false): List<ScreenNode> {
        val windows=snapshot.windows.associateBy { it.id }
        val nodes=snapshot.nodes.filter { n ->
            val w=windows[n.windowId]
            n.visible && n.enabled && (!editable || n.editable) && w!=null && w.displayId==spec.displayId &&
                (spec.packages.isEmpty() || n.packageName in spec.packages) && (spec.windowTypes.isEmpty() || w.type in spec.windowTypes) &&
                (spec.region==null || n.visibleRegions.ifEmpty {listOfNotNull(n.boundsInScreen)}.any { it.intersects(spec.region) }) &&
                (spec.kind!=InputTargetKind.FOCUSED || n.focused) &&
                (spec.viewId.isEmpty() || n.viewId==spec.viewId || n.viewId?.substringAfter(":id/")==spec.viewId) &&
                (spec.className.isEmpty() || n.className==spec.className) &&
                (spec.reference==null || spec.reference.let {r->snapshot.userId==r.userId && snapshot.displayId==r.displayId && n.windowId==r.windowId && n.windowGeneration==r.windowGeneration && n.id==r.nodeId && n.source==r.source && (r.packageName.isEmpty() || n.packageName==r.packageName)})
        }.sortedWith(compareByDescending<ScreenNode> { windows[it.windowId]?.layer ?: 0 }.thenBy { it.order })
        return nodes
    }
    companion object {
        fun reference(snapshot: ScreenSnapshot,node: ScreenNode)=InputNodeReference(snapshot.userId,snapshot.displayId,node.windowId,node.windowGeneration,node.id,node.packageName,node.source)
        fun point(target: InputTargetSpec, display: ScreenRect, node: ScreenNode? = null, point: InputPoint = target.point): InputPoint {
            val area=when(target.space) {InputCoordinateSpace.NODE_PERCENT->node?.visibleRegions?.maxByOrNull {it.width.toLong()*it.height} ?: node?.boundsInScreen ?: error("控件没有可见坐标");else->display}
            val x=if(target.space==InputCoordinateSpace.PIXEL)point.x else area.left+(area.width-1)*point.x/100.0
            val y=if(target.space==InputCoordinateSpace.PIXEL)point.y else area.top+(area.height-1)*point.y/100.0
            return InputPoint(x+target.offset.x,y+target.offset.y).also {p->require(p.x>=display.left && p.x<display.right && p.y>=display.top && p.y<display.bottom){"操作坐标在显示屏之外"}
                if(target.space==InputCoordinateSpace.NODE_PERCENT)require(p.x>=area.left && p.x<area.right && p.y>=area.top && p.y<area.bottom){"操作坐标在控件可见区域之外"} }
        }
    }
}
