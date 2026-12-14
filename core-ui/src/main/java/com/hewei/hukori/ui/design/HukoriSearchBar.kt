package com.hewei.hukori.ui.design

import androidx.compose.animation.CapturedAnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.InputField
import top.yukonga.miuix.kmp.basic.SearchClearButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Stationary / inline search bar built directly on Miuix official [InputField] and [SearchClearButton]
 * (matching Miuix's SuperSearchBar example, with Hukori's mixed-script fixed line box and lifecycle guards).
 */
@Composable
fun HukoriInputSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    label: String,
    onSearch: (String) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    inputModifier: Modifier = Modifier,
    cancelModifier: Modifier = Modifier,
    forceCancel: Boolean = false,
    enabled: Boolean = true,
    consumeBack: Boolean = false,
    supportingContent: @Composable ColumnScope.() -> Unit = {},
    backHandler: @Composable (Boolean, () -> Unit) -> Unit = { _, _ -> },
    compact: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val currentActive by rememberUpdatedState(enabled && LocalHukoriContentActive.current && alive)
    val currentOnQueryChange by rememberUpdatedState(onQueryChange)
    val currentOnExpandedChange by rememberUpdatedState(onExpandedChange)
    val currentOnSearch by rememberUpdatedState(onSearch)
    val currentOnCancel by rememberUpdatedState(onCancel)

    LaunchedEffect(expanded, currentActive) {
        if (expanded && alive && currentActive) {
            if (focusRequester.requestFocus()) keyboard?.show()
        } else if (focused) {
            focus.clearFocus()
        }
    }

    fun dismissInput() {
        if (!alive || !currentActive) return
        currentOnExpandedChange(false)
        focus.clearFocus()
        keyboard?.hide()
    }

    fun cancel() {
        if (!alive || !currentActive) return
        currentOnQueryChange("")
        dismissInput()
        currentOnCancel()
    }

    backHandler(currentActive && consumeBack && (focused || expanded || query.isNotEmpty())) { cancel() }

    Row(
        modifier = modifier.hukoriContentInteraction(currentActive).fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f)) {
            InputField(
                query = query,
                onQueryChange = { next -> if (alive && currentActive) currentOnQueryChange(next) },
                onSearch = { keyword ->
                    if (alive && currentActive) {
                        dismissInput()
                        if (keyword.isNotBlank()) currentOnSearch(keyword)
                    }
                },
                expanded = expanded,
                onExpandedChange = { next -> if (alive && currentActive) currentOnExpandedChange(next) },
                modifier = inputModifier
                    .fillMaxWidth()
                    .then(if (compact) Modifier.heightIn(max = 38.dp) else Modifier)
                    .focusRequester(focusRequester)
                    .focusProperties { canFocus = alive && currentActive },
                label = label,
                enabled = currentActive,
                textStyle = hcInputTextStyle().let { style ->
                    if (compact) style.copy(fontSize = 13.5.sp, lineHeight = 18.5.sp) else style
                },
                leadingIcon = {
                    Icon(
                        painter = rememberSymbolPainter(MiuixIcons.Symbol.Search, defaultSize = 20.dp),
                        contentDescription = null,
                        modifier = Modifier
                            .size(if (compact) 38.dp else 44.dp)
                            .padding(start = if (compact) 8.dp else 16.dp, end = 8.dp),
                        tint = MiuixTheme.colorScheme.onSurfaceContainerHigh,
                    )
                },
                trailingIcon = {
                    Box(Modifier.size(if (compact) 38.dp else 44.dp), contentAlignment = Alignment.Center) {
                        if (query.isNotEmpty()) {
                            SearchClearButton(
                                onClick = {
                                    if (alive && currentActive) {
                                        currentOnQueryChange("")
                                        focusRequester.requestFocus()
                                    }
                                },
                                modifier = Modifier
                                    .size(if (compact) 38.dp else 44.dp)
                                    .padding(start = 8.dp, end = if (compact) 8.dp else 16.dp)
                                    .hukoriContentInteraction(currentActive),
                                contentDescription = "清除搜索",
                            )
                        }
                    }
                },
                interactionSource = interaction,
            )
            supportingContent()
        }
        CapturedAnimatedVisibility(
            visible = focused || expanded || query.isNotEmpty() || forceCancel,
            enter = expandHorizontally(expandFrom = Alignment.End) + slideInHorizontally(initialOffsetX = { it }) + fadeIn(),
            exit = shrinkHorizontally(shrinkTowards = Alignment.End) + slideOutHorizontally(targetOffsetX = { it }) + fadeOut(),
        ) {
            IconButton(
                onClick = ::cancel,
                enabled = currentActive,
                modifier = cancelModifier.padding(start = 4.dp).heightIn(min = if (compact) 38.dp else 44.dp),
                minHeight = if (compact) 38.dp else top.yukonga.miuix.kmp.basic.IconButtonDefaults.MinHeight,
            ) {
                Text(
                    text = "取消",
                    fontWeight = FontWeight.Bold,
                    color = MiuixTheme.colorScheme.primary,
                    style = if (compact) hcInputTextStyle().copy(fontSize = 13.5.sp, lineHeight = 18.5.sp) else MiuixTheme.textStyles.body1,
                )
            }
        }
    }
}

/**
 * Full-screen Ordinary-mode search overlay following Miuix's official `SuperSearchBar` example
 * ([InputField] + [SearchClearButton] + [CapturedAnimatedVisibility]).
 */
@Composable
fun HukoriOrdinarySearchOverlay(
    expanded: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    onDismissRequest: () -> Unit,
    label: String = "搜索",
    topInsets: WindowInsets = WindowInsets.statusBars,
    horizontalInsetsModifier: Modifier = Modifier,
    backHandler: @Composable (Boolean, () -> Unit) -> Unit = { _, _ -> },
    content: @Composable (PaddingValues) -> Unit,
) {
    val surfaceColor = MiuixTheme.colorScheme.surface
    val surfaceAlpha by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = tween(200, easing = FastOutSlowInEasing),
        label = "ordinarySearchSurfaceAlpha",
    )
    val visible = expanded || surfaceAlpha > 1f / 255f
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val accepting by rememberUpdatedState(expanded && alive && LocalHukoriContentActive.current)

    LaunchedEffect(expanded) {
        if (expanded) {
            focusRequester.requestFocus()
            keyboard?.show()
        } else {
            focus.clearFocus()
            keyboard?.hide()
        }
    }

    backHandler(expanded) {
        if (alive) onDismissRequest()
    }

    if (!visible) return

    Column(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(5f)
            .drawBehind { drawRect(surfaceColor.copy(alpha = surfaceAlpha)) }
            .semantics { onClick { false } }
            .pointerInput(Unit) {}
            .imePadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(topInsets)
                .then(horizontalInsetsModifier)
                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.Start,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f)) {
                InputField(
                    query = query,
                    onQueryChange = { if (accepting) onQueryChange(it) },
                    onSearch = { keyboard?.hide() },
                    expanded = expanded,
                    onExpandedChange = { if (!it && accepting) onDismissRequest() },
                    label = label,
                    enabled = accepting,
                    textStyle = hcInputTextStyle(),
                    color = MiuixTheme.colorScheme.surfaceContainerHigh,
                    leadingIcon = {
                        Icon(
                            painter = rememberSymbolPainter(MiuixIcons.Symbol.Search, defaultSize = 20.dp),
                            contentDescription = null,
                            modifier = Modifier
                                .size(44.dp)
                                .padding(start = 16.dp, end = 8.dp),
                            tint = MiuixTheme.colorScheme.onSurfaceContainerHigh,
                        )
                    },
                    trailingIcon = {
                        Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                            CapturedAnimatedVisibility(
                                visible = query.isNotEmpty(),
                                enter = fadeIn() + scaleIn(),
                                exit = fadeOut() + scaleOut(),
                            ) {
                                SearchClearButton(
                                    onClick = {
                                        if (accepting) {
                                            onQueryChange("")
                                            focusRequester.requestFocus()
                                        }
                                    },
                                    modifier = Modifier
                                        .size(44.dp)
                                        .padding(start = 8.dp, end = 16.dp),
                                    contentDescription = "清除搜索",
                                )
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                )
            }
            Text(
                text = "取消",
                fontWeight = FontWeight.Bold,
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .clickable(
                        interactionSource = null,
                        enabled = accepting,
                        indication = null,
                        onClick = { if (accepting) onDismissRequest() },
                    ),
            )
        }
        CapturedAnimatedVisibility(
            visible = expanded,
            modifier = Modifier.fillMaxSize().weight(1f),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            val contentPadding = PaddingValues(0.dp)
            Box(Modifier.fillMaxSize().hukoriContentInteraction(accepting)) {
                CompositionLocalProvider(LocalHukoriContentActive provides accepting) {
                    content(contentPadding)
                }
            }
        }
    }
}
