package com.hewei.hukori.ui.design

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TooltipBox
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonDefaults
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun Modifier.hukoriRoundedInteraction(cornerRadius: Dp = 16.dp) = squircleClip(cornerRadius)

/**
 * Dialog action button that automatically uses Miuix [GlassDialogButton] inside a Glass dialog
 * and falls back to [TextButton] in ordinary mode.
 */
@Composable
fun HukoriDialogButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    destructive: Boolean = false,
    minHeight: Dp = 48.dp,
    insideMargin: PaddingValues = GlassDialogButtonDefaults.InsideMargin,
) {
    if (LocalHukoriGlassInputSurface.current) {
        val role = when {
            destructive -> GlassDialogButtonRole.Destructive
            primary -> GlassDialogButtonRole.Primary
            else -> GlassDialogButtonRole.Normal
        }
        GlassDialogButton(
            onClick = onClick,
            modifier = modifier.heightIn(min = minHeight),
            enabled = enabled,
            role = role,
            insideMargin = insideMargin,
        ) {
            Text(
                text = text,
                style = MiuixTheme.textStyles.button,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    } else {
        val buttonColors = when {
            destructive -> ButtonDefaults.textButtonColors(
                color = MiuixTheme.colorScheme.error,
                disabledColor = MiuixTheme.colorScheme.disabledPrimaryButton,
                textColor = MiuixTheme.colorScheme.onError,
                disabledTextColor = MiuixTheme.colorScheme.disabledOnPrimaryButton,
            )
            primary -> ButtonDefaults.textButtonColorsPrimary()
            else -> ButtonDefaults.textButtonColors()
        }
        TextButton(
            text = text,
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            minHeight = minHeight,
            colors = buttonColors,
        )
    }
}

@Composable
fun BackNavigationIcon(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String = "返回",
) {
    if (LocalAppearance.current.usesGlass) {
        GlassIconButton(onClick = onClick, modifier = modifier) {
            Icon(
                imageVector = AppSymbols.ChevronBackward,
                contentDescription = contentDescription,
                tint = MiuixTheme.colorScheme.onSurface,
                modifier = Modifier
                    .size(28.dp)
                    .mirrorInRtl(LocalLayoutDirection.current),
            )
        }
    } else {
        IconButton(onClick = onClick, modifier = modifier) {
            Icon(
                imageVector = AppSymbols.ChevronBackward,
                contentDescription = contentDescription,
                tint = MiuixTheme.colorScheme.onSurface,
                modifier = Modifier
                    .size(28.dp)
                    .mirrorInRtl(LocalLayoutDirection.current),
            )
        }
    }
}

@Composable
fun HukoriGlassMenuDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(
            horizontal = GlassPopupDefaults.DividerPaddingHorizontal,
            vertical = GlassPopupDefaults.DividerPaddingVertical,
        ),
        thickness = GlassPopupDefaults.DividerThickness,
    )
}

@Composable
fun TopBarIconButton(
    onClick: () -> Unit,
    icon: ImageVector,
    contentDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    tint: Color? = null,
) {
    val resolvedTint = tint ?: if (enabled) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.disabledOnSecondaryVariant
    TopBarIconButton(
        onClick = onClick,
        contentDescription = contentDescription,
        modifier = modifier,
        enabled = enabled,
        loading = loading,
    ) {
        Icon(icon, contentDescription, modifier = Modifier.size(28.dp), tint = resolvedTint)
    }
}

@Composable
fun TopBarIconButton(
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    content: @Composable () -> Unit,
) {
    val active by rememberUpdatedState(enabled && !loading && LocalHukoriContentActive.current)
    val action by rememberUpdatedState(onClick)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    if (LocalAppearance.current.usesGlass) {
        val gate = if (active) Modifier else Modifier.hukoriContentInteraction(false).semantics {
            role = Role.Button
            this.contentDescription = contentDescription
            disabled()
        }
        GlassIconButton(
            onClick = { if (active && alive) action() },
            modifier = modifier.then(gate),
        ) {
            if (loading) {
                InfiniteProgressIndicator(color = MiuixTheme.colorScheme.primary, size = 22.dp)
            } else {
                content()
            }
        }
    } else {
        IconButton(
            onClick = { if (active && alive) action() },
            enabled = enabled && !loading,
            modifier = modifier,
        ) {
            if (loading) {
                InfiniteProgressIndicator(color = MiuixTheme.colorScheme.primary, size = 22.dp)
            } else {
                content()
            }
        }
    }
}

/** Shared transparent action for app pages and runtime windows. */
@Composable
fun HukoriIconAction(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    val active by rememberUpdatedState(enabled && LocalHukoriContentActive.current)
    val action by rememberUpdatedState(onClick)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val tint = when {
        !enabled -> MiuixTheme.colorScheme.disabledOnSecondaryVariant
        selected -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.onSurface
    }
    TooltipBox(text = label) {
        if (LocalInTopAppBar.current && LocalAppearance.current.usesGlass) {
            TopBarIconButton(
                onClick = { if (active && alive) action() },
                contentDescription = label,
                enabled = enabled,
                modifier = modifier.semantics {
                    if (selected) stateDescription = "已选中"
                },
            ) {
                Icon(icon, label, Modifier.size(28.dp), tint = tint)
            }
        } else {
            IconButton(
                onClick = { if (active && alive) action() },
                enabled = enabled,
                backgroundColor = Color.Transparent,
                modifier = modifier.size(48.dp).semantics {
                    role=Role.Button
                    if(!enabled)disabled()
                    if(selected)stateDescription="已选中"
                },
            ) {
                Icon(icon, label, tint = tint)
            }
        }
    }
}
