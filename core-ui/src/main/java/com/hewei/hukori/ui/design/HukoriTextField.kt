package com.hewei.hukori.ui.design

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import kotlin.math.ceil
import androidx.compose.foundation.text.input.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.text.coerceIn
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TextFieldDefaults
import top.yukonga.miuix.kmp.glass.GlassTextFieldDefaults
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Hide
import top.yukonga.miuix.kmp.icon.symbol.Show
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val PasswordShowIcon by lazy { MiuixIcons.Symbol.Show.toImageVector(defaultSize = 22.dp) }
private val PasswordHideIcon by lazy { MiuixIcons.Symbol.Hide.toImageVector(defaultSize = 22.dp) }

/** Set only by the actual translucent host; child Window dialogs reset it. */
val LocalHukoriGlassInputSurface = staticCompositionLocalOf { false }

@Composable
private fun inputColors() = if (LocalHukoriGlassInputSurface.current)
    GlassTextFieldDefaults.textFieldColors() else TextFieldDefaults.textFieldColors()

/** A content-independent line box avoids CJK fallback metrics moving the field and its dialog. */
@Composable
fun hcInputTextStyle(base: TextStyle = MiuixTheme.textStyles.main): TextStyle {
    val measurer=rememberTextMeasurer(cacheSize=4)
    val density=LocalDensity.current
    return remember(base,measurer,density) {
        val fixed=base.copy(
            lineHeight=maxOf(if(base.lineHeight.isSp)base.lineHeight.value else 0f,base.fontSize.value*26f/17f).sp,
            platformStyle=PlatformTextStyle(includeFontPadding=false),
        )
        fun baseline(text:String,alignment:LineHeightStyle.Alignment)=measurer.measure(text,
            fixed.copy(lineHeightStyle=LineHeightStyle(alignment,LineHeightStyle.Trim.None,LineHeightStyle.Mode.Fixed)),
            softWrap=false,maxLines=1).firstBaseline
        val latinTop=baseline("Ag",LineHeightStyle.Alignment.Top)
        val cjkTop=baseline("国Ag",LineHeightStyle.Alignment.Top)
        val latinSpace=baseline("Ag",LineHeightStyle.Alignment.Bottom)-latinTop
        val cjkSpace=baseline("国Ag",LineHeightStyle.Alignment.Bottom)-cjkTop
        // One fixed leading ratio for this font/scale aligns Latin and fallback CJK baselines.
        // Deriving it from the installed fonts also handles Android's nonlinear font scaling.
        val difference=latinSpace-cjkSpace
        val alignment=if(difference>0f)LineHeightStyle.Alignment(((cjkTop-latinTop)/difference).coerceIn(0f,1f))
            else LineHeightStyle.Alignment.Proportional
        fixed.copy(lineHeightStyle=LineHeightStyle(alignment,LineHeightStyle.Trim.None,LineHeightStyle.Mode.Fixed))
    }
}

/** Shared full field height, including the floating label's stable line box and padding. */
@Composable
fun hukoriSingleLineInputHeight(style: TextStyle = hcInputTextStyle()): Dp {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    // Measure one stable mixed-script line; Android fallback fonts can round above lineHeight.toPx().
    val lineHeight = remember(measurer, style, density) {
        measurer.measure("国Ag", style, softWrap = false, maxLines = 1).size.height
    }
    val pixels = lineHeight + with(density) { 2 * 16.dp.roundToPx() }
    return with(density) { pixels.toDp() }
}

@Composable
private fun Modifier.inputHeight(style: TextStyle): Modifier = height(hukoriSingleLineInputHeight(style))

/** Native label spacing computed before the field is composed, independent of its value. */
@androidx.compose.runtime.Immutable
data class HukoriInputGeometry(val insideMargin: DpSize, val minimumHeight: Dp)

/**
 * A form already owns the field width and any trailing slot. Keep its input modifier on
 * the native field: focus, semantics and input actions must not move to this layout.
 * Public Miuix margins provide the clearance; its label animation remains unmodified.
 */
@Composable
fun HukoriLabelledInputLayout(
    label: String,
    modifier: Modifier = Modifier,
    trailingWidth: Dp = 0.dp,
    textStyle: TextStyle = MiuixTheme.textStyles.main,
    content: @Composable (HukoriInputGeometry) -> Unit,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer(cacheSize = 4)
    val style = hcInputTextStyle(textStyle)
    val labelStyle = MiuixTheme.textStyles.main.copy(
        // Pinned native chrome: 17sp, then drawn at 10/17 while floating.
        fontSize = 17.sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Start,
    )
    BoxWithConstraints(modifier, propagateMinConstraints = true) {
        val width = constraints.maxWidth
        val geometry = remember(width, label, trailingWidth, style, labelStyle, density, measurer) {
            with(density) {
                // Native chrome has both 16dp side margins without a trailing slot,
                // or only the start margin when the slot owns the end spacing.
                val horizontal = if (trailingWidth > 0.dp) 16.dp + trailingWidth else 32.dp
                val available = if (width == Constraints.Infinity) width
                    else (width - horizontal.roundToPx()).coerceAtLeast(1)
                val labelLayout = measurer.measure(label, labelStyle,
                    constraints = Constraints(maxWidth = available))
                val stableLine = measurer.measure("国Ag", style, softWrap = false, maxLines = 1).size.height
                val floatingScale = 10f / 17f
                val margin = if (labelLayout.lineCount <= 1) 16.dp.roundToPx() else
                    maxOf(16.dp.roundToPx(), ceil(labelLayout.size.height * floatingScale).toInt() + 4.dp.roundToPx())
                HukoriInputGeometry(
                    DpSize(16.dp, margin.toDp()),
                    (maxOf(stableLine, labelLayout.size.height) + 2 * margin).toDp(),
                )
            }
        }
        content(geometry)
    }
}

/** No Activity in WindowContext hosts; resolve once, never scan on every input callback. */
@Composable
private fun rememberInputActivity(): Activity? {
    val context = LocalContext.current
    return remember(context) {
        var current: Context? = context
        repeat(32) {
            val candidate = current
            if (candidate is Activity) return@remember candidate
            val base = (candidate as? ContextWrapper)?.baseContext
            if (base == null || base === candidate) return@remember null
            current = base
        }
        null // A malformed wrapper chain must not loop during composition.
    }
}

/** Native state is owned by the caller, outside any departing form content. */
@Composable
fun HukoriTextField(
    state: TextFieldState, modifier: Modifier = Modifier, label: String = "",
    enabled: Boolean = true, singleLine: Boolean = true, maxLines: Int = if (singleLine) 1 else 6,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onKeyboardAction: KeyboardActionHandler? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    textStyle: TextStyle = MiuixTheme.textStyles.main,
    outputTransformation: OutputTransformation? = null,
    scrollState: ScrollState = rememberScrollState(),
    onUserTextChange: (String) -> Unit = {},
    inputTransformation: InputTransformation? = null,
    acceptsUserInput: () -> Boolean = { true },
    geometry: HukoriInputGeometry? = null,
) {
    val style = hcInputTextStyle(textStyle)
    val activity = rememberInputActivity()
    val active by rememberUpdatedState(enabled && LocalHukoriContentActive.current)
    val onChange by rememberUpdatedState(onUserTextChange)
    val transform by rememberUpdatedState(inputTransformation)
    val ownerActive by rememberUpdatedState(acceptsUserInput)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(state) { alive = true; onDispose { alive = false } }
    // Native undo/redo bypass InputTransformation. Observe those changes too, without
    // publishing an ordinary input twice or waiting until disposal to save its text.
    val published = remember(state) { arrayOf(state.text.toString()) }
    val input = remember(state) { object : InputTransformation {
        override val keyboardOptions: KeyboardOptions? get() = transform?.keyboardOptions
        override fun SemanticsPropertyReceiver.applySemantics() {
            transform?.let { with(it) { applySemantics() } }
        }
        override fun TextFieldBuffer.transformInput() {
            if (!active || !alive || !ownerActive() || activity?.isChangingConfigurations == true) revertAllChanges()
            else {
                transform?.let { with(it) { transformInput() } }
                val next = asCharSequence().toString()
                if (next != originalText.toString()) {
                    published[0] = next
                    // The callback updates the model, never this TextFieldState.
                    onChange(next)
                }
            }
        }
    } }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.collect { next ->
            if (next != published[0]) {
                published[0] = next
                if (alive && active && ownerActive() && activity?.isChangingConfigurations != true) onChange(next)
            }
        }
    }
    val fieldModifier = when {
        geometry != null && singleLine -> modifier.height(geometry.minimumHeight)
        geometry != null -> modifier.heightIn(min = geometry.minimumHeight)
        singleLine -> modifier.inputHeight(style)
        else -> modifier
    }
    TextField(state = state,
        modifier = fieldModifier
            .focusProperties { canFocus = active && alive },
        colors = inputColors(), insideMargin = geometry?.insideMargin ?: DpSize(16.dp, 16.dp), label = label,
        enabled = enabled, readOnly = !active, inputTransformation = input,
        lineLimits = if (singleLine) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(maxHeightInLines = maxLines),
        textStyle = style, keyboardOptions = keyboardOptions,
        onKeyboardAction = onKeyboardAction?.let { handler -> KeyboardActionHandler { default ->
            if (active && alive && ownerActive() && activity?.isChangingConfigurations != true) handler.onKeyboardAction(default)
        } },
        outputTransformation = outputTransformation, scrollState = scrollState, trailingIcon = trailingIcon)
}

/** Model adapter for simple fields; native state preserves selection/IME through model echoes. */
@Composable
fun HukoriTextField(value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier,
    label: String = "", enabled: Boolean = true, keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onKeyboardAction: KeyboardActionHandler? = null, trailingIcon: @Composable (() -> Unit)? = null,
    singleLine: Boolean = true, maxLines: Int = if (singleLine) 1 else 6,
    textStyle: TextStyle = MiuixTheme.textStyles.main,
    inputTransformation: InputTransformation? = null, geometry: HukoriInputGeometry? = null) {
    val state = rememberTextFieldState(value)
    var previousModel by remember { mutableStateOf(value) }
    val model by rememberUpdatedState(value)
    val change by rememberUpdatedState(onValueChange)
    SideEffect { if (value != previousModel) { previousModel = value; state.replaceExternalText(value) } }
    HukoriTextField(state, modifier, label, enabled, singleLine, maxLines,
        keyboardOptions, onKeyboardAction, trailingIcon, textStyle,
        onUserTextChange = { if (it != model) change(it) }, inputTransformation = inputTransformation, geometry = geometry)
}

/**
 * Miuix's supported value overload retains Foundation's password copy/cut protection.
 * Its state overload currently has no secure-input slot; output masking alone is not secure.
 */
@Composable
fun HukoriPasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "",
    enabled: Boolean = true,
    maxLength: Int = Int.MAX_VALUE,
    textStyle: TextStyle = MiuixTheme.textStyles.main,
    trailingIcon: @Composable (() -> Unit)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
) {
    val style = hcInputTextStyle(textStyle)
    val activity = rememberInputActivity()
    val active by rememberUpdatedState(enabled && LocalHukoriContentActive.current)
    val onChange by rememberUpdatedState(onValueChange)
    var alive by remember { mutableStateOf(true) }
    var visible by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val passwordMask = remember { PasswordVisualTransformation() }
    val trailingSpace = if (trailingIcon != null) 96.dp else 52.dp
    HukoriLabelledInputLayout(
        label = label,
        modifier = modifier,
        trailingWidth = trailingSpace,
        textStyle = textStyle,
    ) { geometry ->
        TextField(
            value = value,
            onValueChange = { next ->
                if (alive && active && activity?.isChangingConfigurations != true && next.length <= maxLength && next != value) onChange(next)
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(geometry.minimumHeight)
                .focusProperties { canFocus = active && alive },
            colors = inputColors(),
            insideMargin = geometry.insideMargin,
            label = label,
            enabled = enabled,
            readOnly = !active,
            singleLine = true,
            textStyle = style,
            keyboardOptions = keyboardOptions,
            visualTransformation = if (visible) VisualTransformation.None else passwordMask,
            trailingIcon = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(end = 4.dp),
                ) {
                    IconButton(
                        onClick = { if (alive && active) visible = !visible },
                        enabled = enabled,
                    ) {
                        Icon(
                            imageVector = if (visible) PasswordHideIcon else PasswordShowIcon,
                            contentDescription = if (visible) "隐藏明文" else "显示明文",
                            modifier = Modifier.size(20.dp),
                            tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                        )
                    }
                    trailingIcon?.invoke()
                }
            },
        )
    }
}

/** Compatibility at callers that explicitly own a selection; rendering uses only the state API. */
@Composable
fun HukoriTextField(value: TextFieldValue, onValueChange: (TextFieldValue) -> Unit, modifier: Modifier = Modifier,
    label: String = "", enabled: Boolean = true, keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    singleLine: Boolean = true, trailingIcon: @Composable (() -> Unit)? = null) {
    val state = rememberTextFieldState(value.text, value.selection)
    val onChange by rememberUpdatedState(onValueChange)
    val activity = rememberInputActivity()
    val active by rememberUpdatedState(enabled && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(state) { onDispose { alive = false } }
    var previousModel by remember(state) { mutableStateOf(value) }
    SideEffect {
        val previous = previousModel
        previousModel = value
        // Selection-only commands (for example "select all") are model changes too.
        // Identical text/selection echoes must not finish an active IME composition.
        if (previous.text != value.text || previous.selection != value.selection) {
            if (state.text.toString() != value.text || state.selection != value.selection) state.edit {
                if (toString() != value.text) replace(0, length, value.text)
                selection = value.selection.coerceIn(0, length)
            }
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { TextFieldValue(state.text.toString(), state.selection, state.composition) }.collect {
            if (alive && active && activity?.isChangingConfigurations != true) onChange(it)
        }
    }
    val publishEdit = remember(state) { InputTransformation {
        if (alive && active && activity?.isChangingConfigurations != true && asCharSequence().toString() != originalText.toString()) {
            // The transaction owns the new selection; state still contains the old one here.
            onChange(TextFieldValue(asCharSequence().toString(), selection))
        }
    } }
    HukoriTextField(state, modifier, label, enabled, singleLine, keyboardOptions = keyboardOptions,
        trailingIcon = trailingIcon, inputTransformation = publishEdit)
}

/** An unchanged model echo must never finish IME composition or reset the selection. */
fun TextFieldState.replaceExternalText(value: String) {
    if (text.toString() != value) edit {
        val previous = selection
        replace(0, length, value)
        selection = previous.coerceIn(0, value.length)
    }
}
