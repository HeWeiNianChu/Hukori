package com.hewei.hukori.ipc
object Protocol {
    const val RUNTIME_VERSION = 72
    const val APPLICATION_DIRECTORY_VERSION = 69
    const val TILE_ACTIVE_SUBSCRIPTION_VERSION = 67
    const val TILE_MOBILE_VERSION = 66
    const val TILE_COLOR_VERSION = 65
    const val TILE_SENSOR_VERSION = 64
    const val TILE_NETWORK_VERSION = 63
    const val WALLPAPER_IMAGES = "wallpaperImages"
    const val NOTIFICATION_ICON = "notificationIcon"
    const val NATIVE_NOTIFICATION = "nativeNotification"
    const val POST_NOTIFICATION = "postNotification"
    const val SHOW_TOAST = "showToast"
    const val TOAST_CHECK = android.os.IBinder.FIRST_CALL_TRANSACTION
    const val RETIRING_GENERATION = Long.MIN_VALUE
    const val HOT_RELOAD_EXPLICIT = "hukori.explicitReload"
    const val RETIRE = "retireRuntime"
    const val RETIRE_ACK = "runtimeRetired"
    const val STORE_BINDER = "storeBinder"
    const val PERSIST = "persistSnapshot"
    const val REGISTER = "registerRuntime"
    const val CONNECT = "connectRuntime"
    const val CONNECT_PEER = "connectHookPeer"
    const val PEER_READY_PATH = "runtime-ready"
    const val MANAGER_READY = "com.hewei.hukori.MANAGER_READY"
    const val CONNECT_PERMISSION = "com.hewei.hukori.permission.CONNECT_BACKEND"
    const val BINDER = "runtimeBinder"
    const val SNAPSHOT = "snapshot"
    const val PREFS = "hukori_rules"
    const val PAYLOAD = "payload"
    const val DIGEST = "sha256"
}
