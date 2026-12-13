package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inspector.WindowInspector
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.window.DialogWindowProvider
import com.hewei.hukori.data.CommandEditSession
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.data.Repository
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.FormGeometryKey
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/** Configuration-only checks in the owned review app. No capability is executed. */
@OptIn(InternalComposeUiApi::class)
internal class DeviceControlsMotionChecks(
    private val runner: Instrumentation,
    private val repo: Repository,
    private val parent: CommandEditSession,
    private val ruleId: String,
    private val directory: File,
    private val theme: String,
    private val fontScale: Float,
    private val activity: () -> Activity,
    private val openNode: (String, NodeFragment) -> NodeEditSession,
    private val clickText: (String) -> Unit,
    private val closeNode: (String) -> Unit,
) {
    private data class Located(val root: View, val node: SemanticsNode)
    private data class Scenario(
        val provider: String,
        val key: String,
        val selector: String,
        val first: String,
        val second: String,
        val firstMenu: String,
        val secondMenu: String,
        val firstField: String,
        val secondField: String,
        val hostKind: String,
    )
    private val report = JSONArray()
    private val parentBefore = parent.working.value
    private val persistedBefore = repo.getRule(ruleId)

    fun run(): JSONArray {
        check(Build.VERSION.SDK_INT >= 29)
        val scenarios = listOf(
            Scenario(DeviceAppControls.WIFI, "unit", "信号单位", "LEVEL", "DBM",
                "固定等级（0–4）", "dBm", "等级（0–4）", "信号强度（dBm）", "dialog"),
            Scenario(DeviceAppControls.REMOVE_TASKS, "scope", "移除范围", "SELECTED", "ALL",
                "指定应用", "全部任务", "应用包名（每行一个）", "排除的应用包名（每行一个）", "activity-page"),
        )
        for (scenario in scenarios) for (component in listOf(false, true)) {
            verifyMenus(scenario, component)
            for (direction in listOf("forward", "reverse", "rapid")) {
                verifyMotion(scenario, component, direction)
            }
        }
        unchangedParent()
        return report
    }

    private fun onMain(block: () -> Unit) {
        var failure: Throwable? = null
        runner.runOnMainSync { try { block() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
    }

    private fun owner(view: View): SemanticsOwner? {
        if (view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") {
            return view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
        }
        if (view is ViewGroup) repeat(view.childCount) { owner(view.getChildAt(it))?.let { result -> return result } }
        return null
    }

    private fun nodes(root: View? = null): List<Located> {
        val roots = root?.let(::listOf) ?: WindowInspector.getGlobalWindowViews().filter { it.isShown }
        // Keep clearing-semantics descendants: these are needed to observe the outgoing layer.
        return roots.flatMap { view -> owner(view)?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()
            .filter { node -> generateSequence(node.layoutInfo) { it.parentInfo }.all { it.isAttached && it.isPlaced } }
            .map { Located(view, it) } }
    }

    private fun active(node: SemanticsNode): Boolean =
        generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics }

    private fun textNodes(root: View, text: String): List<SemanticsNode> = nodes(root).map { it.node }
        .filter { node -> node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.any { it.text == text } }

    private fun fields(root: View, label: String): List<SemanticsNode> = textNodes(root, label).mapNotNull { labelNode ->
        generateSequence(labelNode) { it.parent }.firstOrNull { it.config.getOrElse(FormGeometryKey) { "" } == "field" }
    }.distinctBy { it.id }

    private fun dialog(view: View): Window? {
        if (view is DialogWindowProvider) return view.window
        if (view is ViewGroup) repeat(view.childCount) { dialog(view.getChildAt(it))?.let { result -> return result } }
        return null
    }

    private fun window(scenario: Scenario): Window {
        var result: Window? = null
        onMain {
            val roots = nodes().filter { active(it.node) &&
                it.node.config.getOrElse(SemanticsProperties.TestTag) { "" } == "node_config_save" }
                .map { it.root }.distinct()
            val root = roots.single()
            result = if (scenario.hostKind == "dialog") checkNotNull(dialog(root)) else activity().window.also {
                check(root === it.decorView) { "Expected the configuration page in the owned Activity" }
            }
        }
        return checkNotNull(result)
    }

    private fun open(scenario: Scenario, component: Boolean, value: String, id: String): NodeEditSession {
        val definition = DeviceAppControls.definitions.single { it.script?.provider == scenario.provider }
        val values = mapOf(scenario.key to JsonPrimitive(value)) + if (scenario.provider == DeviceAppControls.REMOVE_TASKS)
            mapOf("packages" to JsonPrimitive(runner.targetContext.packageName),
                "excludedPackages" to JsonPrimitive("com.hewei.hukori.motionexcluded")) else emptyMap()
        val node = if (component) ScriptNode(component = CapabilityRef(definition.id, definition.version, values))
            else checkNotNull(definition.script).copy(configuration = values)
        val session = openNode(id, NodeFragment(definition.kind, node = node))
        // Only fixture settling; capture timings are measured from actual window draws below.
        runner.waitForIdleSync()
        SystemClock.sleep(450)
        return session
    }

    private fun selected(session: NodeEditSession, key: String): String {
        val node = checkNotNull(session.value.node)
        return ((node.component?.arguments ?: node.configuration)[key] as JsonPrimitive).content
    }

    private fun set(session: NodeEditSession, key: String, value: String) {
        val fragment = session.value
        val node = checkNotNull(fragment.node)
        val changed = node.component?.let { node.copy(component = it.copy(arguments = it.arguments + (key to JsonPrimitive(value)))) }
            ?: node.copy(configuration = node.configuration + (key to JsonPrimitive(value)))
        session.update(fragment.copy(node = changed))
    }

    private fun unchangedParent() {
        check(parent.working.value == parentBefore) { "Motion fixture changed its parent draft" }
        check(repo.getRule(ruleId) == persistedBefore) { "Motion fixture published a command" }
    }

    private fun verifyMenus(scenario: Scenario, component: Boolean) {
        val id = "device-controls-menu-${scenario.provider}-${if (component) "component" else "native"}"
        val session = open(scenario, component, scenario.first, id)
        clickText(scenario.selector)
        clickText(scenario.secondMenu)
        check(selected(session, scenario.key) == scenario.second)
        clickText(scenario.selector)
        clickText(scenario.firstMenu)
        check(selected(session, scenario.key) == scenario.first)
        unchangedParent()
        report.put(JSONObject().put("id", id).put("theme", theme).put("fontScale", fontScale)
            .put("driver", "actual menu semantics actions; no capability execution")
            .put("status", "menu selection and parent isolation passed"))
        closeNode(id)
    }

    private fun textCallback(root: View, label: String): (AnnotatedString) -> Boolean {
        val field = fields(root, label).single { active(it) }
        return checkNotNull(nodes(root).map { it.node }.single { node ->
            node.config.contains(SemanticsActions.SetText) &&
                generateSequence(node) { it.parent }.any { it.id == field.id }
        }.config[SemanticsActions.SetText].action)
    }

    private fun geometry(node: SemanticsNode): JSONObject {
        val position = node.positionInWindow
        val clipped = node.boundsInWindow
        return JSONObject().put("nodeId", node.id).put("active", active(node))
            .put("left", position.x).put("top", position.y)
            .put("right", position.x + node.size.width).put("bottom", position.y + node.size.height)
            .put("clipped", JSONArray(listOf(clipped.left, clipped.top, clipped.right, clipped.bottom)))
    }

    private fun probe(root: View, scenario: Scenario, session: NodeEditSession): JSONObject {
        val definition = DeviceAppControls.definitions.single { it.script?.provider == scenario.provider }
        val selector = textNodes(root, scenario.selector).single { active(it) }
        val description = textNodes(root, definition.description).single { active(it) }
        val fieldEvidence = JSONArray()
        for (label in listOf(scenario.firstField, scenario.secondField)) {
            for (field in fields(root, label)) {
                val entry = geometry(field).put("label", label)
                val labelNode = textNodes(root, label).first { node -> generateSequence(node) { it.parent }.any { it.id == field.id } }
                entry.put("textBounds", geometry(labelNode))
                fieldEvidence.put(entry)
            }
        }
        return JSONObject().put("target", selected(session, scenario.key)).put("fields", fieldEvidence)
            .put("selector", geometry(selector)).put("description", geometry(description))
            .put("contentSpan", description.positionInWindow.y - selector.positionInWindow.y)
    }

    private fun verifyMotion(scenario: Scenario, component: Boolean, direction: String) {
        val origin = if (component) "component" else "native"
        val id = "device-controls-motion-${scenario.provider}-$origin-$direction"
        val start = if (direction == "reverse") scenario.second else scenario.first
        val target = if (direction == "reverse") scenario.first else scenario.second
        val startLabel = if (direction == "reverse") scenario.secondField else scenario.firstField
        val targetLabel = if (direction == "reverse") scenario.firstField else scenario.secondField
        val session = open(scenario, component, start, id)
        val ownedWindow = window(scenario)
        val root = ownedWindow.decorView
        val lateInputs = JSONArray()
        var leavingCallback: ((AnnotatedString) -> Boolean)? = null
        onMain { leavingCallback = textCallback(root, startLabel) }
        fun lateInput(stage: String) {
            val before = session.child.working.value
            val returned = checkNotNull(leavingCallback).invoke(AnnotatedString("hukori-stale-$stage"))
            check(session.child.working.value == before) { "Outgoing callback wrote the node draft: $stage" }
            // A Compose SetText action may report delivery=true while the product rejects the stale write.
            lateInputs.put(JSONObject().put("stage", stage).put("semanticsReturned", returned).put("draftUnchanged", true))
        }
        fun fieldRetired(leaving: String, entering: String): Boolean =
            fields(root, leaving).none { active(it) } && fields(root, entering).count { active(it) } == 1
        val changes = mutableListOf(
            OwnedWindowMotionCapture.Change(120, "select-$target") { set(session, scenario.key, target) },
            OwnedWindowMotionCapture.Change(160, "outgoing-input", { fieldRetired(startLabel, targetLabel) }) {
                lateInput("outgoing")
            },
        )
        if (direction == "rapid") {
            changes += OwnedWindowMotionCapture.Change(200, "reverse-$start") {
                leavingCallback = textCallback(root, targetLabel)
                set(session, scenario.key, start)
            }
            changes += OwnedWindowMotionCapture.Change(240, "reversal-outgoing-input", { fieldRetired(targetLabel, startLabel) }) {
                lateInput("reversal-outgoing")
            }
        }
        val capture = OwnedWindowMotionCapture.capture(runner, ownedWindow, directory, id, scenario.hostKind,
            changes, { probe(root, scenario, session) }, durationMillis = 1000)
        val finalValue = if (direction == "rapid") start else target
        val finalLabel = if (direction == "rapid") startLabel else targetLabel
        assertFrames(capture, scenario, start, finalValue, finalLabel, direction)
        onMain { lateInput("disposed-content") }
        unchangedParent()
        // Retire the owned UI as well as its draft, matching a real editor dismissal.
        closeNode(id)
        check(session.closed)
        onMain { lateInput("closed-node") }
        unchangedParent()
        capture.put("theme", theme).put("fontScale", fontScale).put("provider", scenario.provider)
            .put("origin", origin).put("direction", direction).put("lateInputs", lateInputs)
            .put("driver", "direct child-draft selection; actual menu interactions checked separately")
            .put("status", "geometry, semantics, stale callbacks and draft boundaries passed; pixel review pending")
        File(directory, "$id-assertions.json").writeText(capture.toString(2))
        report.put(JSONObject().put("id", id).put("theme", theme).put("fontScale", fontScale)
            .put("assertions", "$id-assertions.json").put("status", capture.getString("status")))
    }

    private fun assertFrames(capture: JSONObject, scenario: Scenario, start: String, end: String, finalLabel: String, direction: String) {
        check(capture.getBoolean("overlayRemoved") && capture.getBoolean("callbackDrained"))
        val frames = capture.getJSONArray("frames").let { array -> (0 until array.length()).map(array::getJSONObject) }
        val ids = capture.getJSONArray("uniqueDrawIds").let { array -> (0 until array.length()).map(array::getInt).toSet() }
        val sampled = frames.filter { it.getInt("drawId") in ids }
        check(sampled.size >= 8) { "Insufficient independent window frames" }
        val before = sampled.filter { it.getLong("frameElapsedMillis") < 120 }
        val after = sampled.filter { it.getLong("frameElapsedMillis") >= 700 }
        check(before.isNotEmpty() && after.size >= 3)
        check(before.all { it.getString("target") == start } && after.all { it.getString("target") == end })
        for (frame in sampled) {
            val fields = frame.getJSONArray("fields").let { array -> (0 until array.length()).map(array::getJSONObject) }
            check(fields.size in 1..2) { "Unexpected retained field layers: $fields" }
            check(fields.count { it.getBoolean("active") } == 1) { "Expected one interactive target field: $fields" }
        }
        for (frame in after) {
            val fields = frame.getJSONArray("fields")
            check(fields.length() == 1 && fields.getJSONObject(0).getString("label") == finalLabel) { "Outgoing content did not release" }
        }
        val endSpan = after.map { it.getDouble("contentSpan") }
        check(endSpan.max() - endSpan.min() <= 1.0) { "Content boundary did not settle" }
        val firstSpan = before.last().getDouble("contentSpan")
        val lastSpan = after.last().getDouble("contentSpan")
        if (scenario.provider == DeviceAppControls.WIFI || direction == "rapid") {
            check(abs(firstSpan - lastSpan) <= 1.0) { "Equal endpoint content moved its boundary" }
        } else {
            check(abs(firstSpan - lastSpan) > 12.0) { "Height-change fixture did not change height" }
            val intermediate = sampled.count { frame ->
                val span = frame.getDouble("contentSpan")
                span > minOf(firstSpan, lastSpan) + 1 && span < maxOf(firstSpan, lastSpan) - 1
            }
            check(intermediate >= 2) { "No sustained height transition in copied window frames" }
        }
        if (direction == "rapid") check(sampled.any { it.getString("target") != start }) { "Rapid target never reached a drawn frame" }
        capture.put("geometryAssertions", JSONObject().put("independentFrames", sampled.size)
            .put("settledFrames", after.size).put("startSpan", firstSpan).put("endSpan", lastSpan)
            .put("singleInteractiveLayer", true).put("outgoingContentReleased", true))
    }
}
