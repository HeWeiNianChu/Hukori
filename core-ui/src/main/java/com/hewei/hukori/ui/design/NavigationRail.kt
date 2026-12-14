package com.hewei.hukori.ui.design

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.NavigationRail
import top.yukonga.miuix.kmp.basic.NavigationRailItem
import top.yukonga.miuix.kmp.basic.NavigationRailState
import top.yukonga.miuix.kmp.basic.NavigationRailValue
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun HukoriNavigationRail(items: List<HukoriNavigationItem>, selectedIndex: Int, onSelected: (Int) -> Unit,
    expanded: Boolean, onExpanded: (Boolean) -> Unit, modifier: Modifier = Modifier, saveError: String? = null,
    onReselect: ((Int) -> Unit)? = null) {
    val state = remember { NavigationRailState(if (expanded) NavigationRailValue.Expanded else NavigationRailValue.Collapsed) }
    val save by rememberUpdatedState(onExpanded)
    LaunchedEffect(expanded) { if (expanded) state.expand() else state.collapse() }
    LaunchedEffect(state.currentValue) { if (state.isExpanded != expanded) save(state.isExpanded) }
    NavigationRail(state, modifier.testTag("navigation_rail"), minWidth = 80.dp, expandedWidth = 240.dp, showDivider = false,
        expandContentDescription = "展开侧边导航", collapseContentDescription = "收起侧边导航",
        header = saveError?.let { message -> { Text(message, Modifier.padding(8.dp),
            style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.error) } }) {
        items.forEachIndexed { index, item ->
            NavigationRailItem(selected = index == selectedIndex,
                onClick = { if (index != selectedIndex) onSelected(index) else onReselect?.invoke(index) }, icon = item.icon, label = item.label,
                modifier = Modifier.testTag("rail_tab_$index"))
        }
    }
}
