package com.hewei.hukori.ui.design

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.AddCircle
import top.yukonga.miuix.kmp.icon.symbol.AppData
import top.yukonga.miuix.kmp.icon.symbol.AppRecording
import top.yukonga.miuix.kmp.icon.symbol.AppSettings
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Backup
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Clear
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.CloudFill
import top.yukonga.miuix.kmp.icon.symbol.ControlCenter
import top.yukonga.miuix.kmp.icon.symbol.Copy
import top.yukonga.miuix.kmp.icon.symbol.Data
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.Edit
import top.yukonga.miuix.kmp.icon.symbol.ExpandMore1
import top.yukonga.miuix.kmp.icon.symbol.Favorites
import top.yukonga.miuix.kmp.icon.symbol.FavoritesFill
import top.yukonga.miuix.kmp.icon.symbol.Filter
import top.yukonga.miuix.kmp.icon.symbol.Folder
import top.yukonga.miuix.kmp.icon.symbol.FolderFill
import top.yukonga.miuix.kmp.icon.symbol.GesturePassword
import top.yukonga.miuix.kmp.icon.symbol.GridView
import top.yukonga.miuix.kmp.icon.symbol.Help
import top.yukonga.miuix.kmp.icon.symbol.Hide
import top.yukonga.miuix.kmp.icon.symbol.HomeScreen
import top.yukonga.miuix.kmp.icon.symbol.Image
import top.yukonga.miuix.kmp.icon.symbol.Import
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Keyboard
import top.yukonga.miuix.kmp.icon.symbol.Layers
import top.yukonga.miuix.kmp.icon.symbol.Link
import top.yukonga.miuix.kmp.icon.symbol.ListView
import top.yukonga.miuix.kmp.icon.symbol.Lock
import top.yukonga.miuix.kmp.icon.symbol.Log1
import top.yukonga.miuix.kmp.icon.symbol.Menu
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.icon.symbol.MoreCircle
import top.yukonga.miuix.kmp.icon.symbol.Notes
import top.yukonga.miuix.kmp.icon.symbol.NotesFill
import top.yukonga.miuix.kmp.icon.symbol.Notifications
import top.yukonga.miuix.kmp.icon.symbol.Ok
import top.yukonga.miuix.kmp.icon.symbol.Paste
import top.yukonga.miuix.kmp.icon.symbol.Pause
import top.yukonga.miuix.kmp.icon.symbol.Pin
import top.yukonga.miuix.kmp.icon.symbol.Play
import top.yukonga.miuix.kmp.icon.symbol.Processor
import top.yukonga.miuix.kmp.icon.symbol.Recent
import top.yukonga.miuix.kmp.icon.symbol.RecentTasks
import top.yukonga.miuix.kmp.icon.symbol.Redo
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Remove1
import top.yukonga.miuix.kmp.icon.symbol.Replace
import top.yukonga.miuix.kmp.icon.symbol.Reset
import top.yukonga.miuix.kmp.icon.symbol.Save
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.SelectAll
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Share
import top.yukonga.miuix.kmp.icon.symbol.Sort1
import top.yukonga.miuix.kmp.icon.symbol.Store
import top.yukonga.miuix.kmp.icon.symbol.Tags
import top.yukonga.miuix.kmp.icon.symbol.Theme
import top.yukonga.miuix.kmp.icon.symbol.Tune
import top.yukonga.miuix.kmp.icon.symbol.Undo
import top.yukonga.miuix.kmp.icon.symbol.Unlock
import top.yukonga.miuix.kmp.icon.symbol.Unpin
import top.yukonga.miuix.kmp.icon.symbol.UploadCloud
import top.yukonga.miuix.kmp.icon.symbol.Widget
import top.yukonga.miuix.kmp.icon.symbol.Wlan
import top.yukonga.miuix.kmp.symbol.toImageVector

/**
 * Shared 28.dp Miuix Symbol icons aligned with Mishka UI guidelines.
 * Uses solid/filled variants (`FolderFill`, `FavoritesFill`, `NotesFill`, `CloudFill`) where
 * visual emphasis is appropriate, and crisp outline symbols for toolbar/settings actions.
 * User-selected rule icons continue to resolve via IconRegistry for backward compatibility.
 */
object AppSymbols {
    val Add by lazy { MiuixIcons.Symbol.Add.toImageVector(defaultSize = 28.dp) }
    val AddCircle by lazy { MiuixIcons.Symbol.AddCircle.toImageVector(defaultSize = 28.dp) }
    val Apps by lazy { MiuixIcons.Symbol.AppData.toImageVector(defaultSize = 28.dp) }
    val AppRecording by lazy { MiuixIcons.Symbol.AppRecording.toImageVector(defaultSize = 28.dp) }
    val AppSettings by lazy { MiuixIcons.Symbol.AppSettings.toImageVector(defaultSize = 28.dp) }
    val Back by lazy { MiuixIcons.Symbol.Back.toImageVector(defaultSize = 28.dp) }
    val Backup by lazy { MiuixIcons.Symbol.Backup.toImageVector(defaultSize = 28.dp) }
    val ChevronBackward by lazy { MiuixIcons.Symbol.ChevronBackward.toImageVector(defaultSize = 28.dp) }
    val ChevronForward by lazy { MiuixIcons.Symbol.ChevronForward.toImageVector(defaultSize = 28.dp) }
    val Clear by lazy { MiuixIcons.Symbol.Clear.toImageVector(defaultSize = 28.dp) }
    val Close by lazy { MiuixIcons.Symbol.Close1.toImageVector(defaultSize = 28.dp) }
    val CloudFill by lazy { MiuixIcons.Symbol.CloudFill.toImageVector(defaultSize = 28.dp) }
    val ControlCenter by lazy { MiuixIcons.Symbol.ControlCenter.toImageVector(defaultSize = 28.dp) }
    val Copy by lazy { MiuixIcons.Symbol.Copy.toImageVector(defaultSize = 28.dp) }
    val Data by lazy { MiuixIcons.Symbol.Data.toImageVector(defaultSize = 28.dp) }
    val Delete by lazy { MiuixIcons.Symbol.Delete.toImageVector(defaultSize = 28.dp) }
    val Download by lazy { MiuixIcons.Symbol.Download.toImageVector(defaultSize = 28.dp) }
    val Edit by lazy { MiuixIcons.Symbol.Edit.toImageVector(defaultSize = 28.dp) }
    val ExpandMore by lazy { MiuixIcons.Symbol.ExpandMore1.toImageVector(defaultSize = 24.dp) }
    val Favorites by lazy { MiuixIcons.Symbol.Favorites.toImageVector(defaultSize = 28.dp) }
    val FavoritesFill by lazy { MiuixIcons.Symbol.FavoritesFill.toImageVector(defaultSize = 28.dp) }
    val Filter by lazy { MiuixIcons.Symbol.Filter.toImageVector(defaultSize = 28.dp) }
    val Folder by lazy { MiuixIcons.Symbol.Folder.toImageVector(defaultSize = 28.dp) }
    val FolderFill by lazy { MiuixIcons.Symbol.FolderFill.toImageVector(defaultSize = 28.dp) }
    val Gesture by lazy { MiuixIcons.Symbol.GesturePassword.toImageVector(defaultSize = 28.dp) }
    val GridView by lazy { MiuixIcons.Symbol.GridView.toImageVector(defaultSize = 28.dp) }
    val Help by lazy { MiuixIcons.Symbol.Help.toImageVector(defaultSize = 28.dp) }
    val Hide by lazy { MiuixIcons.Symbol.Hide.toImageVector(defaultSize = 28.dp) }
    val HomeScreen by lazy { MiuixIcons.Symbol.HomeScreen.toImageVector(defaultSize = 28.dp) }
    val Image by lazy { MiuixIcons.Symbol.Image.toImageVector(defaultSize = 28.dp) }
    val Import by lazy { MiuixIcons.Symbol.Import.toImageVector(defaultSize = 28.dp) }
    val Info by lazy { MiuixIcons.Symbol.Info.toImageVector(defaultSize = 28.dp) }
    val Layers by lazy { MiuixIcons.Symbol.Layers.toImageVector(defaultSize = 28.dp) }
    val Link by lazy { MiuixIcons.Symbol.Link.toImageVector(defaultSize = 28.dp) }
    val ListView by lazy { MiuixIcons.Symbol.ListView.toImageVector(defaultSize = 28.dp) }
    val Lock by lazy { MiuixIcons.Symbol.Lock.toImageVector(defaultSize = 28.dp) }
    val Log by lazy { MiuixIcons.Symbol.Log1.toImageVector(defaultSize = 28.dp) }
    val Menu by lazy { MiuixIcons.Symbol.Menu.toImageVector(defaultSize = 28.dp) }
    val More by lazy { MiuixIcons.Symbol.More.toImageVector(defaultSize = 28.dp) }
    val MoreCircle by lazy { MiuixIcons.Symbol.MoreCircle.toImageVector(defaultSize = 28.dp) }
    val Notes by lazy { MiuixIcons.Symbol.Notes.toImageVector(defaultSize = 28.dp) }
    val NotesFill by lazy { MiuixIcons.Symbol.NotesFill.toImageVector(defaultSize = 28.dp) }
    val Notifications by lazy { MiuixIcons.Symbol.Notifications.toImageVector(defaultSize = 28.dp) }
    val Ok by lazy { MiuixIcons.Symbol.Ok.toImageVector(defaultSize = 28.dp) }
    val Paste by lazy { MiuixIcons.Symbol.Paste.toImageVector(defaultSize = 28.dp) }
    val Pause by lazy { MiuixIcons.Symbol.Pause.toImageVector(defaultSize = 28.dp) }
    val Pin by lazy { MiuixIcons.Symbol.Pin.toImageVector(defaultSize = 28.dp) }
    val Play by lazy { MiuixIcons.Symbol.Play.toImageVector(defaultSize = 28.dp) }
    val Processor by lazy { MiuixIcons.Symbol.Processor.toImageVector(defaultSize = 28.dp) }
    val Recent by lazy { MiuixIcons.Symbol.Recent.toImageVector(defaultSize = 28.dp) }
    val RecentTasks by lazy { MiuixIcons.Symbol.RecentTasks.toImageVector(defaultSize = 28.dp) }
    val Redo by lazy { MiuixIcons.Symbol.Redo.toImageVector(defaultSize = 28.dp) }
    val Refresh by lazy { MiuixIcons.Symbol.Refresh.toImageVector(defaultSize = 28.dp) }
    val Remove by lazy { MiuixIcons.Symbol.Remove1.toImageVector(defaultSize = 28.dp) }
    val Replace by lazy { MiuixIcons.Symbol.Replace.toImageVector(defaultSize = 28.dp) }
    val Reset by lazy { MiuixIcons.Symbol.Reset.toImageVector(defaultSize = 28.dp) }
    val Save by lazy { MiuixIcons.Symbol.Save.toImageVector(defaultSize = 28.dp) }
    val Search by lazy { MiuixIcons.Symbol.Search.toImageVector(defaultSize = 28.dp) }
    val SelectAll by lazy { MiuixIcons.Symbol.SelectAll.toImageVector(defaultSize = 28.dp) }
    val Settings by lazy { MiuixIcons.Symbol.Settings.toImageVector(defaultSize = 28.dp) }
    val Share by lazy { MiuixIcons.Symbol.Share.toImageVector(defaultSize = 28.dp) }
    val Sort by lazy { MiuixIcons.Symbol.Sort1.toImageVector(defaultSize = 28.dp) }
    val Store by lazy { MiuixIcons.Symbol.Store.toImageVector(defaultSize = 28.dp) }
    val Tags by lazy { MiuixIcons.Symbol.Tags.toImageVector(defaultSize = 28.dp) }
    val Terminal by lazy { MiuixIcons.Symbol.Keyboard.toImageVector(defaultSize = 28.dp) }
    val Theme by lazy { MiuixIcons.Symbol.Theme.toImageVector(defaultSize = 28.dp) }
    val Tune by lazy { MiuixIcons.Symbol.Tune.toImageVector(defaultSize = 28.dp) }
    val Undo by lazy { MiuixIcons.Symbol.Undo.toImageVector(defaultSize = 28.dp) }
    val Unlock by lazy { MiuixIcons.Symbol.Unlock.toImageVector(defaultSize = 28.dp) }
    val Unpin by lazy { MiuixIcons.Symbol.Unpin.toImageVector(defaultSize = 28.dp) }
    val UploadCloud by lazy { MiuixIcons.Symbol.UploadCloud.toImageVector(defaultSize = 28.dp) }
    val Widget by lazy { MiuixIcons.Symbol.Widget.toImageVector(defaultSize = 28.dp) }
    val Wlan by lazy { MiuixIcons.Symbol.Wlan.toImageVector(defaultSize = 28.dp) }
}

fun Modifier.mirrorInRtl(layoutDirection: LayoutDirection): Modifier =
    if (layoutDirection == LayoutDirection.Rtl) graphicsLayer { scaleX = -1f } else this
