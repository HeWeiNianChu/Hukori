package com.hewei.hukori.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.UUID

private sealed interface KeyPickerTarget {
    data class ReplaceMember(val stepIndex: Int, val memberIndex: Int) : KeyPickerTarget
    data class AddMember(val stepIndex: Int) : KeyPickerTarget
    data object AddStep : KeyPickerTarget
}

/**
 * Tactile keycap pill used for inline chord and sequence key editors.
 * Tap body to replace key, tap trailing close to remove, long press for reorder/replace menu.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable private fun KeycapChip(
    label: String,
    badge: String = "",
    highlighted: Boolean = false,
    canMoveLeft: Boolean = false,
    canMoveRight: Boolean = false,
    canRemove: Boolean = true,
    tag: String = "",
    onReplace: () -> Unit,
    onMoveLeft: () -> Unit = {},
    onMoveRight: () -> Unit = {},
    onRemove: () -> Unit,
) {
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var menuOpen by remember { mutableStateOf(false) }
    val colors = MiuixTheme.colorScheme
    val container = if (highlighted) colors.primaryContainer else colors.surfaceContainerHigh
    val foreground = if (highlighted) colors.onPrimaryContainer else colors.onSurface
    Box {
        Row(
            Modifier
                .testTag(tag)
                .heightIn(min = 44.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(container)
                .combinedClickable(
                    enabled = active,
                    role = Role.Button,
                    onClick = { if (active) onReplace() },
                    onLongClick = { if (active) menuOpen = true },
                )
                .padding(start = 12.dp, end = if (canRemove) 4.dp else 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (badge.isNotEmpty()) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (highlighted) colors.primary else colors.surfaceContainerHighest)
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = badge,
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (highlighted) colors.onPrimary else colors.onSurfaceVariantSummary,
                        maxLines = 1,
                    )
                }
            }
            Text(
                text = label,
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
                color = foreground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (canRemove) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .combinedClickable(
                            enabled = active,
                            role = Role.Button,
                            onClick = { if (active) onRemove() },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = AppSymbols.Close,
                        contentDescription = "移除$label",
                        modifier = Modifier.size(16.dp),
                        tint = foreground.copy(alpha = 0.78f),
                    )
                }
            }
        }
        CommandPopup(
            show = menuOpen,
            dismiss = { menuOpen = false },
            entries = listOf(
                DropdownEntry(
                    buildList {
                        add(hukoriMenuItem("替换按键", AppSymbols.Edit) { onReplace() })
                        if (canMoveLeft) {
                            add(hukoriMenuItem("左移", AppSymbols.ChevronBackward) { onMoveLeft() })
                        }
                        if (canMoveRight) {
                            add(hukoriMenuItem("右移", AppSymbols.ChevronForward) { onMoveRight() })
                        }
                    },
                ),
                DropdownEntry(
                    listOf(
                        hukoriMenuItem("移除", AppSymbols.Delete, enabled = canRemove) { onRemove() },
                    ),
                ),
            ),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun AddKeyPill(
    label: String,
    enabled: Boolean,
    tag: String = "",
    onClick: () -> Unit,
) {
    val active by rememberUpdatedState(enabled && LocalEntryActive.current && LocalHukoriContentActive.current)
    val colors = MiuixTheme.colorScheme
    Row(
        Modifier
            .testTag(tag)
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) colors.primaryContainer else colors.surfaceContainerHigh)
            .combinedClickable(
                enabled = active,
                role = Role.Button,
                onClick = { if (active) onClick() },
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val tint = if (active) colors.onPrimaryContainer else colors.disabledOnSecondaryVariant
        Icon(AppSymbols.Add, contentDescription = if (label.isEmpty()) "添加按键" else null, Modifier.size(16.dp), tint = tint)
        if (label.isNotEmpty()) {
            Text(label, style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium, color = tint, maxLines = 1)
        }
    }
}

/**
 * Inline visual chord editor shared by Combination Key Trigger (`system.key.chord`)
 * and Key Chord Action (`system.input.key_chord`). Eliminates 3 layers of nested pages.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun KeyChordInlineEditor(
    title: String,
    members: List<KeyMember>,
    minRequired: Int = 2,
    keyboardOnly: Boolean = false,
    sequential: Boolean = false,
    heldPrefix: Boolean = false,
    onMembersChange: (List<KeyMember>) -> Unit,
) {
    var target by remember { mutableStateOf<KeyPickerTarget?>(null) }
    val undo = LocalHukoriUndo.current
    var ownedUndoId by remember(undo) { mutableStateOf<Long?>(null) }
    DisposableEffect(undo) {
        onDispose { ownedUndoId?.let { undo?.commitPending(it) } }
    }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val connector = if (sequential) "→" else "+"
    val orderMatters = sequential || heldPrefix

    fun moveMember(from: Int, to: Int) {
        if (!active || from !in members.indices || to !in members.indices || from == to) return
        val reordered = members.toMutableList().apply { add(to, removeAt(from)) }
        onMembersChange(reordered)
    }

    fun removeMember(index: Int) {
        if (!active || index !in members.indices) return
        val snapshot = members
        val label = KeyTriggers.label(members[index].button)
        onMembersChange(members.filterIndexed { i, _ -> i != index })
        ownedUndoId = undo?.showUndo(
            "已移除「$label」",
            onUndo = {
                ownedUndoId = null
                onMembersChange(snapshot)
            },
            onCommit = { ownedUndoId = null },
        )
    }

    Card(Modifier.fillMaxWidth().formContent(FormContentKind.SECTION).testTag("key_chord_inline_editor")) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(title, style = MiuixTheme.textStyles.main, fontWeight = FontWeight.Medium)
                MetaText("${members.size} / ${KeyTriggers.MAX_MEMBERS} 键")
            }
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                members.forEachIndexed { index, member ->
                    if (index > 0) {
                        Text(
                            text = connector,
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    val badge = when {
                        sequential -> "${index + 1}"
                        heldPrefix && members.size > 1 && index == members.lastIndex -> "触发键"
                        else -> ""
                    }
                    KeycapChip(
                        label = KeyTriggers.label(member.button),
                        badge = badge,
                        highlighted = heldPrefix && members.size > 1 && index == members.lastIndex,
                        canMoveLeft = orderMatters && index > 0,
                        canMoveRight = orderMatters && index < members.lastIndex,
                        tag = "key_chip_${member.id}",
                        onReplace = { target = KeyPickerTarget.ReplaceMember(0, index) },
                        onMoveLeft = { moveMember(index, index - 1) },
                        onMoveRight = { moveMember(index, index + 1) },
                        onRemove = { removeMember(index) },
                    )
                }
                if (members.size < KeyTriggers.MAX_MEMBERS) {
                    AddKeyPill(
                        label = "添加按键",
                        enabled = active,
                        tag = "key_chord_add_button",
                        onClick = { target = KeyPickerTarget.AddMember(0) },
                    )
                }
            }
            val helper = when {
                sequential -> "按从左到右顺序按下，保持后逆序松开；点击键帽替换，长按可调整顺序。"
                heldPrefix -> "先按住前面按键，最后按下「触发键」触发；点击键帽替换，长按可调整顺序。"
                else -> "点击键帽直接替换按键，无需跳转子页面。"
            }
            MetaText(helper)
            HukoriReveal(members.size < minRequired, scene = HukoriDisclosureScene.ValidationMessage) {
                MetaText("至少需要 $minRequired 个不同按键", error = true)
            }
        }
    }

    val currentTarget = target
    val initialButton = when (currentTarget) {
        is KeyPickerTarget.ReplaceMember -> members.getOrNull(currentTarget.memberIndex)?.button ?: KeyButton()
        else -> KeyButton()
    }
    val disabledTokens = remember(currentTarget, members) {
        when (currentTarget) {
            is KeyPickerTarget.ReplaceMember -> members.filterIndexed { i, _ -> i != currentTarget.memberIndex }.map { it.button.token }.toSet()
            is KeyPickerTarget.AddMember -> members.map { it.button.token }.toSet()
            else -> emptySet()
        }
    }
    KeyButtonPicker(
        show = currentTarget != null,
        selected = initialButton,
        dismiss = { target = null },
        keyboardOnly = keyboardOnly,
        disabledTokens = disabledTokens,
    ) { chosen ->
        when (val action = target) {
            is KeyPickerTarget.ReplaceMember -> {
                if (action.memberIndex in members.indices) {
                    onMembersChange(members.mapIndexed { i, m -> if (i == action.memberIndex) m.copy(button = chosen) else m })
                }
            }
            is KeyPickerTarget.AddMember -> {
                if (members.size < KeyTriggers.MAX_MEMBERS && members.none { it.button == chosen }) {
                    onMembersChange(members + KeyMember(id = UUID.randomUUID().toString(), button = chosen))
                }
            }
            else -> Unit
        }
        target = null
    }
}

/**
 * Inline visual step sequence editor for Sequence Key Trigger (`system.key.sequence`).
 * Eliminates 5 layers of nested collection pages while keeping every step's stable ID and combo mode intact.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun KeySequenceInlineEditor(
    steps: List<KeyChord>,
    onStepsChange: (List<KeyChord>) -> Unit,
) {
    var target by remember { mutableStateOf<KeyPickerTarget?>(null) }
    val undo = LocalHukoriUndo.current
    var ownedUndoId by remember(undo) { mutableStateOf<Long?>(null) }
    DisposableEffect(undo) {
        onDispose { ownedUndoId?.let { undo?.commitPending(it) } }
    }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)

    fun moveStep(from: Int, to: Int) {
        if (!active || from !in steps.indices || to !in steps.indices || from == to) return
        onStepsChange(steps.toMutableList().apply { add(to, removeAt(from)) })
    }

    fun duplicateStep(index: Int) {
        if (!active || index !in steps.indices || steps.size >= KeyTriggers.MAX_STEPS) return
        val source = steps[index]
        val copy = source.copy(
            id = UUID.randomUUID().toString(),
            members = source.members.map { it.copy(id = UUID.randomUUID().toString()) },
        )
        val next = steps.toMutableList().apply { add(index + 1, copy) }
        onStepsChange(next)
    }

    fun removeStep(index: Int) {
        if (!active || index !in steps.indices) return
        val snapshot = steps
        val summary = steps[index].members.joinToString(" + ") { KeyTriggers.label(it.button) }.ifBlank { "步骤 ${index + 1}" }
        onStepsChange(steps.filterIndexed { i, _ -> i != index })
        ownedUndoId = undo?.showUndo(
            "已删除步骤「$summary」",
            onUndo = {
                ownedUndoId = null
                onStepsChange(snapshot)
            },
            onCommit = { ownedUndoId = null },
        )
    }

    fun updateStep(index: Int, transform: (KeyChord) -> KeyChord) {
        if (!active || index !in steps.indices) return
        onStepsChange(steps.mapIndexed { i, step -> if (i == index) transform(step) else step })
    }

    FormBlocks(Modifier.testTag("key_sequence_inline_editor")) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("按键步骤", style = MiuixTheme.textStyles.subtitle, fontWeight = FontWeight.SemiBold)
                MetaText("${steps.size} / ${KeyTriggers.MAX_STEPS} 步 / 依次单击触发")
            }
            AddKeyPill(
                label = "添加步骤",
                enabled = active && steps.size < KeyTriggers.MAX_STEPS,
                tag = "key_sequence_add_step",
                onClick = { target = KeyPickerTarget.AddStep },
            )
        }

        if (steps.isEmpty()) {
            HintText("暂无按键步骤，点击右上角「添加步骤」选择首个按键。")
        }

        steps.forEachIndexed { stepIndex, step ->
            key(step.id) {
                var menuOpen by remember(step.id) { mutableStateOf(false) }
                val heldPrefix = step.mode == KeyChordMode.HELD_PREFIX && step.members.size > 1
                Card(Modifier.fillMaxWidth().formContent(FormContentKind.SECTION).testTag("key_step_card_${step.id}")) {
                    Column(
                        Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(26.dp)
                                    .clip(CircleShape)
                                    .background(MiuixTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "${stepIndex + 1}",
                                    style = MiuixTheme.textStyles.footnote1,
                                    fontWeight = FontWeight.Bold,
                                    color = MiuixTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                            FlowRow(
                                Modifier.weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                step.members.forEachIndexed { memberIndex, member ->
                                    if (memberIndex > 0) {
                                        Text(
                                            text = "+",
                                            style = MiuixTheme.textStyles.body2,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        )
                                    }
                                    KeycapChip(
                                        label = KeyTriggers.label(member.button),
                                        badge = if (heldPrefix && memberIndex == step.members.lastIndex) "触发键" else "",
                                        highlighted = heldPrefix && memberIndex == step.members.lastIndex,
                                        canMoveLeft = heldPrefix && memberIndex > 0,
                                        canMoveRight = heldPrefix && memberIndex < step.members.lastIndex,
                                        canRemove = step.members.size > 1,
                                        tag = "key_step_${step.id}_member_${member.id}",
                                        onReplace = { target = KeyPickerTarget.ReplaceMember(stepIndex, memberIndex) },
                                        onMoveLeft = {
                                            updateStep(stepIndex) { current ->
                                                val list = current.members.toMutableList()
                                                if (memberIndex > 0) list.add(memberIndex - 1, list.removeAt(memberIndex))
                                                current.copy(members = list)
                                            }
                                        },
                                        onMoveRight = {
                                            updateStep(stepIndex) { current ->
                                                val list = current.members.toMutableList()
                                                if (memberIndex < list.lastIndex) list.add(memberIndex + 1, list.removeAt(memberIndex))
                                                current.copy(members = list)
                                            }
                                        },
                                        onRemove = {
                                            val snapshot = steps
                                            val label = KeyTriggers.label(member.button)
                                            updateStep(stepIndex) { current ->
                                                current.copy(members = current.members.filterIndexed { i, _ -> i != memberIndex })
                                            }
                                            ownedUndoId = undo?.showUndo(
                                                "已移除「$label」",
                                                onUndo = {
                                                    ownedUndoId = null
                                                    onStepsChange(snapshot)
                                                },
                                                onCommit = { ownedUndoId = null },
                                            )
                                        },
                                    )
                                }
                                if (step.members.size < KeyTriggers.MAX_MEMBERS) {
                                    AddKeyPill(
                                        label = if (step.members.isEmpty()) "选择按键" else "组合键",
                                        enabled = active,
                                        tag = "key_step_add_member_${step.id}",
                                        onClick = { target = KeyPickerTarget.AddMember(stepIndex) },
                                    )
                                }
                            }
                            Box {
                                HukoriIconAction(
                                    icon = AppSymbols.More,
                                    label = "步骤 ${stepIndex + 1} 操作",
                                    modifier = Modifier.testTag("key_step_more_${step.id}"),
                                    enabled = active,
                                    onClick = { menuOpen = true },
                                )
                                CommandPopup(
                                    show = menuOpen,
                                    dismiss = { menuOpen = false },
                                    entries = listOf(
                                        DropdownEntry(
                                            buildList {
                                                add(
                                                    hukoriMenuItem(
                                                        "添加组合按键",
                                                        AppSymbols.Add,
                                                        enabled = step.members.size < KeyTriggers.MAX_MEMBERS,
                                                    ) { target = KeyPickerTarget.AddMember(stepIndex) },
                                                )
                                                add(
                                                    hukoriMenuItem(
                                                        "复制步骤",
                                                        AppSymbols.Copy,
                                                        enabled = steps.size < KeyTriggers.MAX_STEPS,
                                                    ) { duplicateStep(stepIndex) },
                                                )
                                                if (steps.size > 1) {
                                                    add(hukoriMenuItem("上移步骤", controlIcon("material:ArrowUpward"), enabled = stepIndex > 0) { moveStep(stepIndex, stepIndex - 1) })
                                                    add(hukoriMenuItem("下移步骤", controlIcon("material:ArrowDownward"), enabled = stepIndex < steps.lastIndex) { moveStep(stepIndex, stepIndex + 1) })
                                                }
                                            },
                                        ),
                                        DropdownEntry(
                                            listOf(
                                                hukoriMenuItem("删除步骤", AppSymbols.Delete) { removeStep(stepIndex) },
                                            ),
                                        ),
                                    ),
                                )
                            }
                        }
                        HukoriReveal(step.members.size > 1, scene = HukoriDisclosureScene.DependentField) {
                            Box(Modifier.padding(end = 10.dp)) {
                                CompositionLocalProvider(LocalPreferenceContainer provides PreferenceContainer.OUTLINED) {
                                    KeyChoice("组合方式", step.mode, KeyTriggers.modes) { mode ->
                                        updateStep(stepIndex) { it.copy(mode = mode) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        HukoriReveal(steps.size < 2, scene = HukoriDisclosureScene.ValidationMessage) {
            HintText("顺序按键至少需要 2 个单击步骤。", true)
        }
    }

    val currentTarget = target
    val initialButton = when (currentTarget) {
        is KeyPickerTarget.ReplaceMember -> steps.getOrNull(currentTarget.stepIndex)?.members?.getOrNull(currentTarget.memberIndex)?.button ?: KeyButton()
        else -> KeyButton()
    }
    val disabledTokens = remember(currentTarget, steps) {
        when (currentTarget) {
            is KeyPickerTarget.ReplaceMember -> steps.getOrNull(currentTarget.stepIndex)?.members
                ?.filterIndexed { i, _ -> i != currentTarget.memberIndex }?.map { it.button.token }?.toSet().orEmpty()
            is KeyPickerTarget.AddMember -> steps.getOrNull(currentTarget.stepIndex)?.members
                ?.map { it.button.token }?.toSet().orEmpty()
            else -> emptySet()
        }
    }
    KeyButtonPicker(
        show = currentTarget != null,
        selected = initialButton,
        dismiss = { target = null },
        keyboardOnly = false,
        disabledTokens = disabledTokens,
    ) { chosen ->
        when (val action = target) {
            is KeyPickerTarget.ReplaceMember -> {
                updateStep(action.stepIndex) { current ->
                    current.copy(
                        members = current.members.mapIndexed { i, m ->
                            if (i == action.memberIndex) m.copy(button = chosen) else m
                        },
                    )
                }
            }
            is KeyPickerTarget.AddMember -> {
                updateStep(action.stepIndex) { current ->
                    if (current.members.size < KeyTriggers.MAX_MEMBERS && current.members.none { it.button == chosen }) {
                        current.copy(members = current.members + KeyMember(id = UUID.randomUUID().toString(), button = chosen))
                    } else current
                }
            }
            is KeyPickerTarget.AddStep -> {
                if (steps.size < KeyTriggers.MAX_STEPS) {
                    onStepsChange(
                        steps + KeyChord(
                            id = UUID.randomUUID().toString(),
                            members = listOf(KeyMember(id = UUID.randomUUID().toString(), button = chosen)),
                        ),
                    )
                }
            }
            null -> Unit
        }
        target = null
    }
}
