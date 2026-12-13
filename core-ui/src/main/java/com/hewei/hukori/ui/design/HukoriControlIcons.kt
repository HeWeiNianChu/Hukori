package com.hewei.hukori.ui.design

import androidx.compose.ui.graphics.vector.ImageVector

/** Semantic equivalents for app-owned controls. Never apply this mapping to saved user icons. */
fun hukoriControlIcon(name: String): ImageVector? = when (name.substringAfter(':')) {
    "Add" -> AppSymbols.Add
    "AddCircle" -> AppSymbols.AddCircle
    "Apps" -> AppSymbols.Apps
    "ArrowBack" -> AppSymbols.Back
    // Keep ArrowDropDown on the existing icon resolver until a matching disclosure glyph exists.
    "Check" -> AppSymbols.Ok
    "ChevronLeft" -> AppSymbols.ChevronBackward
    "ChevronRight" -> AppSymbols.ChevronForward
    "ClearAll" -> AppSymbols.Clear
    "Close" -> AppSymbols.Close
    "ContentCopy" -> AppSymbols.Copy
    "ContentPaste" -> AppSymbols.Paste
    "Delete" -> AppSymbols.Delete
    "DriveFolderUpload" -> AppSymbols.UploadCloud
    "Edit" -> AppSymbols.Edit
    "Favorites" -> AppSymbols.Favorites
    "FavoritesFill" -> AppSymbols.FavoritesFill
    "FilterAlt" -> AppSymbols.Filter
    "Folder" -> AppSymbols.Folder
    "FolderFill" -> AppSymbols.FolderFill
    "GridView" -> AppSymbols.GridView
    "History" -> AppSymbols.RecentTasks
    "Home" -> AppSymbols.HomeScreen
    "Image" -> AppSymbols.Image
    "Label" -> AppSymbols.Tags
    "Link" -> AppSymbols.Link
    "List" -> AppSymbols.ListView
    "Lock" -> AppSymbols.Lock
    "MoreHoriz" -> AppSymbols.More
    "MoreVert" -> AppSymbols.More
    "PauseCircleFilled" -> AppSymbols.Pause
    "PlayArrow" -> AppSymbols.Play
    "PushPin" -> AppSymbols.Pin
    "Recent" -> AppSymbols.RecentTasks
    "Refresh" -> AppSymbols.Refresh
    "RemoveCircle" -> AppSymbols.Remove
    "SaveAs" -> AppSymbols.Save
    "SearchCleanup" -> AppSymbols.Close
    "SelectAll" -> AppSymbols.SelectAll
    "Settings" -> AppSymbols.Settings
    "Share" -> AppSymbols.Share
    "Sort" -> AppSymbols.Sort
    "StickyNote2" -> AppSymbols.Notes
    "Tune" -> AppSymbols.Tune
    "Undo" -> AppSymbols.Undo
    "Unlock" -> AppSymbols.Unlock
    else -> null
}
