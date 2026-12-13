package com.hewei.hukori.ui

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.hewei.hukori.ui.design.HukoriInputSearchBar

/** Application back handling around Miuix's official InputField search bar. */
@Composable
internal fun AppSearchBar(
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
) {
    HukoriInputSearchBar(
        query = query,
        onQueryChange = onQueryChange,
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        label = label,
        onSearch = onSearch,
        onCancel = onCancel,
        modifier = modifier,
        inputModifier = inputModifier,
        cancelModifier = cancelModifier,
        forceCancel = forceCancel,
        enabled = enabled,
        consumeBack = consumeBack,
        supportingContent = supportingContent,
        backHandler = { active, back -> TransientBackHandler(active, back) },
    )
}
