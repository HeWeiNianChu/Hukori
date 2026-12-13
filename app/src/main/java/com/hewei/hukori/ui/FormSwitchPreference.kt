package com.hewei.hukori.ui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

@Composable internal fun FormSwitchPreference(title:String,checked:Boolean,onCheckedChange:(Boolean)->Unit,
    summary:String?=null,modifier:Modifier=Modifier,enabled:Boolean=true,bottomAction:(@Composable ()->Unit)?=null) {
    val active by rememberUpdatedState(enabled && LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    val change by rememberUpdatedState(onCheckedChange)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    PreferenceSurface {
        top.yukonga.miuix.kmp.preference.SwitchPreference(title=title,summary=summary,checked=checked,onCheckedChange={if(alive && active)change(it)},modifier=modifier,enabled=enabled,bottomAction=bottomAction)
    }
}
