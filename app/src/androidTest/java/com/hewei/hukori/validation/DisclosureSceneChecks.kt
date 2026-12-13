package com.hewei.hukori.validation

import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hewei.hukori.ui.InlineHelpText
import com.hewei.hukori.ui.design.*
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import kotlin.math.abs

/** Same composition, content, frame clock and timestamps; never align or warp the traces. */
internal object DisclosureSceneChecks {
    fun run(
        density: Float,
        present: (String, @Composable () -> Unit) -> Unit,
        frames: (String, () -> Unit, () -> JSONObject, (Int) -> Unit) -> List<JSONObject>,
        capture: (String) -> String,
        pixels: (String, android.graphics.Rect, Int, Int, (Boolean) -> Unit) -> JSONObject,
    ): JSONArray {
        val results = JSONArray()
        var open by mutableStateOf(false)
        var neighbourOpen by mutableStateOf(false)
        lateinit var neighbour: HukoriDisclosureState
        lateinit var help: HukoriDisclosureState
        var ownHeight = 0; var nativeHeight = 0
        var ownTop = 0f; var nativeTop = 0f
        var windowLeft = 0; var windowTop = 0; var measuredWidth = 0; var nativeWindowLeft = 0
        var ownBodyY = 0f; var nativeBodyY = 0f
        var ownLive = 0; var nativeLive = 0
        @Composable fun body(native: Boolean) {
            DisposableEffect(Unit) {
                if (native) nativeLive++ else ownLive++
                onDispose { if (native) nativeLive-- else ownLive-- }
            }
            Column(Modifier.fillMaxWidth().height(132.dp).onGloballyPositioned {
                if (native) nativeBodyY = it.positionInRoot().y else ownBodyY = it.positionInRoot().y
            }.background(Color(0xFFBAC8D3))) {
                Text("点击展开说明\n第一行 / 第二行\n同样的内容与高度", Modifier.width(130.dp), fontSize = 13.sp)
            }
        }
        present("fold-scene-native-reference") {
            HukoriMotionGroup { Column {
            Row(Modifier.padding(top = 64.dp, start = 12.dp).background(Color.White), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.width(150.dp)) {
                    Text("应弦 / InlineHelp", Modifier.height(48.dp), fontSize = 13.sp)
                    help = rememberHukoriDisclosureState(open, HukoriDisclosureScene.InlineHelp)
                    HukoriReveal(help, Modifier.onSizeChanged { ownHeight = it.height }
                        .onGloballyPositioned { ownTop = it.positionInRoot().y; measuredWidth = it.size.width
                            windowLeft = it.positionInWindow().x.toInt(); windowTop = it.positionInWindow().y.toInt() }) { body(false) }
                }
                Column(Modifier.width(150.dp)) {
                    Text("Miuix / 原生退场", Modifier.height(48.dp), fontSize = 13.sp)
                    // The native visibility Layout disappears at exit. Measure its
                    // surviving parent to observe the actual zero, not a stale 1px callback.
                    Box(Modifier.onSizeChanged { nativeHeight = it.height }
                        .onGloballyPositioned { nativeTop = it.positionInRoot().y; nativeWindowLeft = it.positionInWindow().x.toInt() }) {
                    androidx.compose.animation.CapturedAnimatedVisibility(open,
                        enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                        body(true)
                    }
                    }
                }
            }
            neighbour = rememberHukoriDisclosureState(neighbourOpen, HukoriDisclosureScene.FormSection)
            HukoriReveal(neighbour) { Spacer(Modifier.height(100.dp)) }
            } }
        }
        fun probe(): JSONObject {
            return JSONObject().put("height", ownHeight).put("referenceHeight", nativeHeight)
                .put("bodyY", ownBodyY - ownTop).put("referenceBodyY", nativeBodyY - nativeTop)
                .put("ownLive", ownLive).put("referenceLive", nativeLive)
                .put("target", open)
        }
        fun compare(id: String, samples: List<JSONObject>) {
            var maxHeight = 0; var maxY = 0.0
            samples.forEach { frame ->
                maxHeight = maxOf(maxHeight, abs(frame.getInt("height") - frame.getInt("referenceHeight")))
                check(frame.getInt("ownLive") == frame.getInt("referenceLive")) {
                    "$id native captured exit lifetime differs: $frame"
                }
                if (frame.getInt("ownLive") > 0 && frame.getInt("referenceLive") > 0 &&
                    (frame.getInt("height") > 0 || frame.getInt("referenceHeight") > 0))
                    maxY = maxOf(maxY, abs(frame.getDouble("bodyY") - frame.getDouble("referenceBodyY")))
            }
            check(maxHeight <= 1 && maxY <= 1.0) {
                "$id differs from native captured recipe at the same drawn timestamp: height=$maxHeight px, y=$maxY px"
            }
            results.put(JSONObject().put("id", id).put("maxHeightDeltaPx", maxHeight)
                .put("maxBodyYDeltaPx", maxY).put("status", "same-frame native parity passed"))
        }
        compare("fold-native-expand", frames("fold-native-expand", { open = true }, ::probe, {}))
        results.put(JSONObject().put("id", "fold-native-expanded").put("screenshot", capture("fold-native-expanded")))
        compare("fold-native-collapse", frames("fold-native-collapse", { open = false }, ::probe, {}))
        check(ownHeight == 0 && nativeHeight == 0 && ownLive == 0 && nativeLive == 0)
        var reversed = false; var reopened = false
        val reverse = frames("fold-native-reverse", { open = true }, ::probe, {
            if (!reversed && help.progress > .25f) { open = false; reversed = true }
            else if (reversed && !reopened && !open && help.progress < .2f) { open = true; reopened = true }
        })
        check(reversed && reopened)
        compare("fold-native-reverse", reverse)
        val width = measuredWidth
        val offset = nativeWindowLeft - windowLeft
        results.put(pixels("fold-native-composited", android.graphics.Rect(windowLeft, windowTop,
            windowLeft + offset + width, windowTop + ownHeight), offset, width) { open = it })
        compare("fold-native-late-reset", frames("fold-native-late-reset", { open = false }, ::probe, {}))
        var joined = false
        compare("fold-native-join-running-group", frames("fold-native-join-running-group", { neighbourOpen = true }, ::probe, {
            if (!joined && neighbour.progress > .1f) { open = true; joined = true }
        }))
        check(joined)

        // Every non-help scene must preserve the editable/readable top anchor.
        for (scene in HukoriDisclosureScene.entries.filter { it != HukoriDisclosureScene.InlineHelp }) {
            var expanded by mutableStateOf(false)
            var viewport = 0; var top = 0f; var bodyY = 0f; var alive = 0
            lateinit var state: HukoriDisclosureState
            present("fold-scene-${scene.name}") {
                state = rememberHukoriDisclosureState(expanded, scene)
                Column(Modifier.padding(12.dp)) {
                    Text(scene.name)
                    HukoriReveal(state, Modifier.onSizeChanged { viewport = it.height }
                        .onGloballyPositioned { top = it.positionInRoot().y }) {
                        DisposableEffect(Unit) { alive++; onDispose { alive-- } }
                        Text("顶部固定 / 编辑与校验\n第二行\n第三行", Modifier.fillMaxWidth().height(132.dp)
                            .onGloballyPositioned { bodyY = it.positionInRoot().y })
                    }
                }
            }
            fun anchoredProbe() = JSONObject().put("height", viewport).put("bodyY", bodyY - top)
                .put("opacitySource", "native-transition / not sampled by this geometry probe").put("live", alive)
            for (target in listOf(true, false)) {
                val trace = frames("fold-scene-${scene.name}-$target", { expanded = target }, ::anchoredProbe, {})
                check(trace.any { it.getInt("height") in 1 until (132 * density).toInt() })
                check(trace.filter { it.getInt("height") > 0 }.all { abs(it.getDouble("bodyY")) <= 1 }) {
                    "${scene.name} moved its top anchor"
                }
            }
            check(viewport == 0 && alive == 0)
            results.put(JSONObject().put("id", "fold-scene-${scene.name}").put("status", "top anchor, intermediate frames and disposal passed"))
        }

        // A section owns size while entering. A help child then runs independently;
        // closing its parent freezes the current child pixels, even if its target changes.
        var parentOpen by mutableStateOf(false)
        var childOpen by mutableStateOf(true)
        var warning by mutableStateOf(true)
        lateinit var parent: HukoriDisclosureState
        lateinit var child: HukoriDisclosureState
        lateinit var validation: HukoriDisclosureState
        var childLive = 0
        present("fold-mixed-parent-child") {
            HukoriMotionGroup {
                parent = rememberHukoriDisclosureState(parentOpen, HukoriDisclosureScene.FormSection)
                Column(Modifier.padding(12.dp)) {
                    HukoriReveal(parent) {
                        Column {
                            Text("配置章节")
                            child = rememberHukoriDisclosureState(childOpen, HukoriDisclosureScene.InlineHelp)
                            HukoriReveal(child) {
                                DisposableEffect(Unit) { childLive++; onDispose { childLive-- } }
                                Text("一墨短帮助\n父章节拥有当前折叠高度", Modifier.height(100.dp))
                            }
                            validation = rememberHukoriDisclosureState(warning, HukoriDisclosureScene.ValidationMessage)
                            HukoriReveal(validation) { Text("校验信息自动可见", Modifier.height(32.dp)) }
                        }
                    }
                }
            }
        }
        fun mixedProbe() = JSONObject().put("parent", parent.progress).put("child", child.progress)
            .put("childOpacitySource", "native-transition / not sampled by this geometry probe").put("validation", validation.progress).put("childLive", childLive)
        // The first probe precedes composition of a closed parent, so initialise by opening it.
        frames("fold-mixed-enter", { parentOpen = true }, {
            if (childLive == 0) JSONObject().put("parent", parent.progress) else mixedProbe()
        }, {})
        check(parent.progress == 1f && child.progress == 1f && validation.progress == 1f)
        val helpExit = frames("fold-mixed-child-close", { childOpen = false }, ::mixedProbe, {})
        check(helpExit.any { it.getDouble("child") in .01.. .99 })
        check(helpExit.all { it.getDouble("validation") == 1.0 }) { "Closing help hid validation" }
        frames("fold-mixed-child-open", { childOpen = true }, ::mixedProbe, {})
        var toggledChild = false; var reopenedParent = false
        val mixed = frames("fold-mixed-parent-reverse", { parentOpen = false }, ::mixedProbe, {
            if (!toggledChild && parent.progress < .8f) { childOpen = false; toggledChild = true }
            if (toggledChild && !reopenedParent && parent.progress < .45f) { parentOpen = true; reopenedParent = true }
        })
        check(toggledChild && reopenedParent && parent.progress == 1f && childLive == 0)
        check(mixed.filter { it.getDouble("parent") in .5.. .75 }.any { it.getDouble("child") == 1.0 }) {
            "Departing parent did not freeze its help child"
        }
        results.put(JSONObject().put("id", "fold-mixed-ownership").put("status", "parent size ownership, frozen exit, latest reopen and validation independence passed"))
        // Real shared help wrapper must contribute no outer padding or ghost card when closed.
        var show by mutableStateOf(false)
        var surfaceHeight = -1
        present("fold-inline-help-surface") {
            Column(Modifier.padding(12.dp)) {
                InlineHelpText(show, "短帮助保持原说明背景，正文采用一墨动画。",
                    Modifier.onSizeChanged { surfaceHeight = it.height })
                Text("后续设置")
            }
        }
        check(surfaceHeight == 0)
        frames("fold-help-surface-open", { show = true }, { JSONObject().put("height", surfaceHeight) }, {})
        check(surfaceHeight > 0)
        results.put(JSONObject().put("id", "fold-help-surface").put("screenshot", capture("fold-help-surface")))
        frames("fold-help-surface-close", { show = false }, { JSONObject().put("height", surfaceHeight) }, {})
        check(surfaceHeight == 0)
        return results
    }
}
