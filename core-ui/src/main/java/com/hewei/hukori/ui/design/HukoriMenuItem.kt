package com.hewei.hukori.ui.design

import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import java.util.Collections
import java.util.WeakHashMap
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val MenuItemIcons: MutableMap<DropdownItem, ImageVector> = Collections.synchronizedMap(WeakHashMap())

/** Shared icon metadata for the existing ordinary and Glass menu renderers. */
fun hukoriMenuItem(text: String, icon: ImageVector, enabled: Boolean = true, selected: Boolean = false,
    summary: String? = null, children: List<DropdownItem>? = null, onClick: (() -> Unit)? = null): DropdownItem =
    DropdownItem(text = text, enabled = enabled, selected = selected, summary = summary, children = children,
        onClick = onClick, icon = { modifier ->
            Icon(icon, null, modifier.size(22.dp),
                tint = if (text.startsWith("删除") && enabled) MiuixTheme.colorScheme.error else LocalContentColor.current)
        }).also { MenuItemIcons[it] = icon }

fun DropdownItem.hukoriIconVector(): ImageVector? = MenuItemIcons[this]
