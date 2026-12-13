package com.hewei.hukori.dialog

import androidx.compose.foundation.text.input.maxLengthReject

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.core.graphics.drawable.toBitmap
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import com.hewei.hukori.ui.icons.IconRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.squircle.squircleSurface
import androidx.compose.ui.state.ToggleableState

/** Used by the real system window and the editor preview. No platform Dialog is created here. */
@Composable fun DialogContent(
    spec: DialogSpec,
    appearance: AppearancePreferences = AppearancePreferences(),
    interaction: () -> Unit = {},
    finish: (DialogReply) -> Unit,
    preview: Boolean = false,
    active: () -> Boolean = { true },
    backProgress: Float = 0f,
) {
    val theme = parseThemeModeOrDefault(if (spec.style.theme == "APP") appearance.themeMode else spec.style.theme)
    HukoriAppTheme(
        themeMode = theme,
        appearance = appearance,
        accentColor = appearance.accentColorHex.takeIf { it.isNotBlank() }?.let { runCatching { Color(android.graphics.Color.parseColor(it)) }.getOrNull() },
    ) {
        val original = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(original.density, original.fontScale * spec.style.fontScale)) {
            DialogLayout(spec, interaction, finish, preview, active, backProgress)
        }
    }
}
@Composable private fun DialogLayout(spec:DialogSpec,activity:()->Unit,finish:(DialogReply)->Unit,preview:Boolean,active:()->Boolean,backProgress:Float) {
    val alive=remember(spec) { AtomicBoolean(true) }
    val contentActive=rememberUpdatedState(LocalHukoriContentActive.current)
    val iconCache=remember(spec) { android.util.LruCache<String,android.graphics.Bitmap>(64) }
    DisposableEffect(alive,iconCache) { onDispose { alive.set(false); synchronized(iconCache) { iconCache.evictAll() } } }
    fun canInteract()=alive.get() && contentActive.value && active()
    fun interact(block:()->Unit) { if(canInteract())block() }
    var selection by remember(spec) { mutableStateOf(DialogCapabilities.initialIndices(spec).toSet()) }
    var values by remember(spec) { mutableStateOf(spec.fields.associate { it.key to DialogCapabilities.initialField(it) }) }
    var errors by remember(spec) { mutableStateOf(emptyMap<String,String>()) }
    var query by remember(spec) { mutableStateOf("") }
    var searchExpanded by remember(spec) { mutableStateOf(false) }
    val style=spec.style
    val fontSize=style.fontSizeSp.takeIf { it>0 }?.sp ?: MiuixTheme.textStyles.main.fontSize
    val typography=MiuixTheme.textStyles.main.copy(fontSize=fontSize,letterSpacing=style.letterSpacing.sp,lineHeight=(fontSize.value*1.5f+style.lineSpacing).sp)
    val visible=remember(spec.items,query) { spec.items.withIndex().filter { query.isBlank() || it.value.title.contains(query,true) || it.value.description.contains(query,true) } }
    fun submit(button:DialogButton) {
        if(!canInteract())return
        activity()
        if(button.submit) {
            val problems=spec.fields.mapNotNull { f -> runCatching { DialogCapabilities.fieldValue(f,values[f.key] ?: JsonNull) }.exceptionOrNull()?.let { f.key to (it.message ?: "输入无效") } }.toMap()
            errors=problems;if(problems.isNotEmpty())return
        }
        finish(DialogReply(if(button.submit)"confirmed" else "cancelled",button.id,if(button.submit)selection.sorted()else emptyList(),if(button.submit)values else emptyMap()))
    }
    @Composable fun buttons() {
        Column(Modifier.fillMaxWidth().heightIn(max=240.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            spec.buttons.filter { !it.submit || spec.kind !in setOf(DialogKind.CHOICE,DialogKind.LIST) || spec.multiple || spec.confirm }.chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    row.forEach { button ->
                        TextButton(button.label,{submit(button)},Modifier.weight(1f).testTag("dialog_button_${button.id}"),
                            colors=if(button.submit)ButtonDefaults.textButtonColorsPrimary()else ButtonDefaults.textButtonColors(),textStyle=typography)
                    }
                }
            }
        }
    }
    val density = LocalDensity.current
    val imeOpen = !preview && WindowInsets.ime.getBottom(density) > 0
    val marginLeft = if (imeOpen) minOf(style.margin.left, 12f).dp else style.margin.left.dp
    val marginTop = if (imeOpen) minOf(style.margin.top, 8f).dp else style.margin.top.dp
    val marginRight = if (imeOpen) minOf(style.margin.right, 12f).dp else style.margin.right.dp
    val marginBottom = if (imeOpen) minOf(style.margin.bottom, 8f).dp else style.margin.bottom.dp
    val scrimModifier = Modifier
        .fillMaxSize()
        .background(Color.Black.copy(alpha = (.38f * (1f - 0.5f * backProgress)).coerceIn(0f, 1f)))
        .then(
            if (spec.outsideDismiss) {
                Modifier.clickable(
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                    indication = null,
                ) { if (canInteract()) finish(DialogReply("outside")) }
            } else {
                Modifier
            },
        )
        .testTag("dialog_scrim")
    Box(Modifier.fillMaxSize()) {
        Box(scrimModifier)
        BoxWithConstraints(Modifier.fillMaxSize().then(if (preview) Modifier else Modifier.imePadding().navigationBarsPadding().statusBarsPadding())) {
            val availableWidth = (maxWidth - marginLeft - marginRight).coerceAtLeast(1.dp)
            val availableHeight = (maxHeight - marginTop - marginBottom).coerceAtLeast(1.dp)
            val width = when { style.widthDp > 0 -> style.widthDp.dp; style.widthPercent > 0 -> maxWidth * (style.widthPercent / 100f); else -> minOf(availableWidth, 560.dp) }.coerceIn(1.dp, availableWidth)
            val height = if (style.heightDp > 0) Modifier.height(minOf(style.heightDp.dp, availableHeight)) else Modifier.heightIn(max = availableHeight)
            Box(Modifier.fillMaxSize().padding(start = marginLeft, top = marginTop, end = marginRight, bottom = marginBottom), contentAlignment = if (style.bottom) Alignment.BottomCenter else Alignment.Center) {
                Column(
                    Modifier
                        .graphicsLayer {
                            val clamped = backProgress.coerceIn(0f, 1f)
                            val scale = 1f - 0.08f * clamped
                            scaleX = scale
                            scaleY = scale
                            alpha = 1f - 0.25f * clamped
                        }
                        .width(width)
                        .then(height)
                        .squircleSurface(color = DialogDefaults.backgroundColor(), cornerRadius = DialogDefaults.CornerRadius)
                        .clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {}
                        .padding(start = style.padding.left.dp, top = style.padding.top.dp, end = style.padding.right.dp, bottom = style.padding.bottom.dp)
                        .testTag("dialog_content"),
                    verticalArrangement = Arrangement.spacedBy(style.itemSpacing.dp),
                ) {
                    if (spec.title.isNotEmpty()) Text(spec.title, style = typography.copy(fontSize = (fontSize.value * 1.2f).sp, fontWeight = FontWeight.SemiBold))
                    if (!spec.bottomConfirm) buttons()
                    if (spec.kind in setOf(DialogKind.CHOICE, DialogKind.LIST, DialogKind.MENU) && spec.search)
                        HukoriInputSearchBar(query, { value -> interact { query = value; activity() } }, searchExpanded, { value -> interact { searchExpanded = value } }, "搜索", { value -> interact { query = value; activity() } }, { interact { activity() } }, inputModifier = Modifier.testTag("dialog_search"))
                    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).testTag("dialog_rows"), verticalArrangement = Arrangement.spacedBy(style.itemSpacing.dp)) {
                        // Keep bulk controls in the same scroll owner as the options. A
                        // fixed header can otherwise consume the entire list viewport
                        // when a docked IME and large type leave a short window.
                        if (spec.multiple && spec.batchSelection && spec.kind in setOf(DialogKind.CHOICE, DialogKind.LIST)) item {
                            val enabled = visible.filter { it.value.enabled }.map { it.index }.toSet()
                            val colors = MiuixTheme.colorScheme
                            Column(Modifier.fillMaxWidth().testTag("dialog_selection_controls"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                FlowRow(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(
                                        "全选" to { selection = selection + enabled },
                                        "清空" to { selection = selection - enabled },
                                        "反选" to { selection = (selection - enabled) + (enabled - selection) },
                                    ).forEach { (label, op) ->
                                        Box(
                                            modifier = Modifier
                                                .heightIn(min = 34.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(colors.secondaryContainer)
                                                .clickable(role = Role.Button) { interact { op(); activity() } }
                                                .padding(horizontal = 12.dp, vertical = 6.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = colors.onSecondaryContainer)
                                        }
                                    }
                                }
                                Text("已选 ${selection.size} 项 / 批量操作仅影响筛选项", style = typography.copy(fontSize = (fontSize.value * 0.875f).sp), color = colors.onSurfaceVariantSummary)
                            }
                        }
                        if (spec.message.isNotEmpty()) item { Text(spec.message, style = typography) }
                        if (spec.kind == DialogKind.INPUT) itemsIndexed(spec.fields, key = { _, f -> f.key }) { _, f ->
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                val current = values[f.key] ?: JsonNull
                                fun update(next: JsonElement) { if (!canInteract()) return; values = values + (f.key to next); errors = errors - f.key; activity() }
                                val fieldTitle = f.label.ifBlank { f.key } + if (f.required) " *" else ""
                                if (f.kind != DialogFieldKind.SWITCH) {
                                    Text(fieldTitle, style = typography)
                                }
                                when (f.kind) {
                                    DialogFieldKind.SWITCH -> {
                                        val isChecked = (current as? JsonPrimitive)?.booleanOrNull == true
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 48.dp)
                                                .hukoriRoundedInteraction()
                                                .clickable(role = Role.Switch) { update(JsonPrimitive(!isChecked)) }
                                                .padding(vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            Text(fieldTitle, modifier = Modifier.weight(1f), style = typography)
                                            Switch(
                                                checked = isChecked,
                                                onCheckedChange = null,
                                                modifier = Modifier.testTag("dialog_field_${f.key}"),
                                            )
                                        }
                                    }
                                    DialogFieldKind.SINGLE, DialogFieldKind.MULTIPLE -> Column {
                                        f.options.forEach { option ->
                                            val checked = if (f.kind == DialogFieldKind.SINGLE) current == option.value else (current as? JsonArray)?.contains(option.value) == true
                                            fun toggle() { if (f.kind == DialogFieldKind.SINGLE) update(option.value) else { val all = (current as? JsonArray)?.toList().orEmpty(); update(JsonArray(if (checked) all - option.value else all + option.value)) } }
                                            Row(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(min = 48.dp)
                                                    .alpha(if (option.enabled) 1f else 0.45f)
                                                    .hukoriRoundedInteraction()
                                                    .testTag("dialog_option_${f.key}_${option.id}")
                                                    .clickable(
                                                        enabled = option.enabled,
                                                        role = if (f.kind == DialogFieldKind.SINGLE) Role.RadioButton else Role.Checkbox,
                                                    ) { toggle() }
                                                    .padding(vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                if (f.kind == DialogFieldKind.SINGLE) RadioButton(selected = checked, onClick = null, enabled = option.enabled)
                                                else Checkbox(state = if (checked) ToggleableState.On else ToggleableState.Off, onClick = null, enabled = option.enabled)
                                                Text(option.title, Modifier.padding(start = 8.dp), style = typography)
                                            }
                                        }
                                    }
                                    DialogFieldKind.PASSWORD -> com.hewei.hukori.ui.design.HukoriPasswordField(
                                        value = (current as? JsonPrimitive)?.contentOrNull.orEmpty(), onValueChange = { update(JsonPrimitive(it)) },
                                        label = f.hint, maxLength = f.maxLength, textStyle = typography,
                                        modifier = Modifier.fillMaxWidth().testTag("dialog_field_${f.key}"),
                                    )
                                    else -> com.hewei.hukori.ui.design.HukoriTextField(
                                        value = (current as? JsonPrimitive)?.contentOrNull.orEmpty(), onValueChange = { if (it.length <= f.maxLength) update(JsonPrimitive(it)) },
                                        label = f.hint, singleLine = f.kind != DialogFieldKind.MULTILINE, modifier = Modifier.fillMaxWidth().testTag("dialog_field_${f.key}"), textStyle = typography,
                                        inputTransformation = androidx.compose.foundation.text.input.InputTransformation.maxLengthReject(f.maxLength),
                                        keyboardOptions = KeyboardOptions(keyboardType = when (f.kind) { DialogFieldKind.INTEGER -> KeyboardType.Number; DialogFieldKind.DECIMAL -> KeyboardType.Decimal; DialogFieldKind.PHONE -> KeyboardType.Phone; DialogFieldKind.EMAIL -> KeyboardType.Email; else -> KeyboardType.Text }),
                                    )
                                }
                                HukoriFormSwap(errors[f.key]) { message -> if (message != null) Text(message, color = MiuixTheme.colorScheme.error) }
                            }
                        }
                        if (spec.kind in setOf(DialogKind.CHOICE, DialogKind.LIST, DialogKind.MENU)) {
                            if (visible.isEmpty()) item { Text("没有匹配的选项", style = typography) }
                            itemsIndexed(visible, key = { _, v -> v.value.id }) { _, entry ->
                                val index = entry.index; val item = entry.value; val checked = index in selection
                                fun choose() {
                                    if (!item.enabled || !canInteract()) return
                                    activity()
                                    if (spec.kind == DialogKind.MENU) finish(DialogReply("confirmed", item.id, listOf(index)))
                                    else if (!spec.multiple && !spec.confirm) finish(DialogReply("confirmed", indices = listOf(index)))
                                    else selection = if (spec.multiple) if (checked) selection - index else selection + index else setOf(index)
                                }
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .animateItem()
                                        .heightIn(min = 48.dp)
                                        .alpha(if (item.enabled) 1f else 0.45f)
                                        .hukoriRoundedInteraction()
                                        .testTag("dialog_item_$index")
                                        .clickable(
                                            enabled = item.enabled,
                                            role = when {
                                                spec.kind == DialogKind.MENU -> Role.Button
                                                spec.multiple -> Role.Checkbox
                                                else -> Role.RadioButton
                                            },
                                        ) { choose() }
                                        .padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    if (item.icon.isNotEmpty()) DialogIcon(item.icon, iconCache, alive)
                                    Column(Modifier.weight(1f)) {
                                        Text(item.title, style = typography, color = if (item.enabled) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.onSurfaceVariantSummary)
                                        if (item.description.isNotEmpty()) Text(item.description, style = typography.copy(fontSize = (fontSize.value * .875f).sp), color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                                    }
                                    if (spec.kind != DialogKind.MENU) {
                                        if (spec.multiple) Checkbox(state = if (checked) ToggleableState.On else ToggleableState.Off, onClick = null, enabled = item.enabled)
                                        else RadioButton(selected = checked, onClick = null, enabled = item.enabled)
                                    }
                                }
                            }
                        }
                    }
                    if (spec.bottomConfirm) buttons()
                }
            }
        }
    }
}
@Composable private fun DialogIcon(icon:String,iconCache:android.util.LruCache<String,android.graphics.Bitmap>,alive:AtomicBoolean) {
    val ctx=LocalContext.current
    val iconPx = with(LocalDensity.current) { 32.dp.roundToPx().coerceIn(48, 192) }
    if(icon.startsWith("app://")) {
        val pkg=icon.removePrefix("app://")
        val cacheKey="$pkg@$iconPx"
        val bitmap by produceState<android.graphics.Bitmap?>(null,pkg,iconPx,iconCache) {
            value=withContext(Dispatchers.IO) {
                synchronized(iconCache){iconCache.get(cacheKey)} ?: runCatching { ctx.packageManager.getApplicationIcon(pkg).toBitmap(iconPx,iconPx) }.getOrNull()?.also {
                    coroutineContext.ensureActive()
                    synchronized(iconCache) { if(alive.get())iconCache.put(cacheKey,it) }
                }
            }
        }
        bitmap?.let { Image(it.asImageBitmap(),contentDescription=null,modifier=Modifier.size(32.dp)) } ?: Box(Modifier.size(32.dp))
    } else Icon(IconRegistry.resolve(icon),contentDescription=null,modifier=Modifier.size(28.dp))
}
