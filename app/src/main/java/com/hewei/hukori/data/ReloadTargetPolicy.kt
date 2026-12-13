package com.hewei.hukori.data

/** Framework target names can report the Android system process as either alias. */
internal fun requiresSystemReloadConfirmation(processName: String): Boolean =
    processName == "system" || processName == "system_server" ||
        processName == "com.android.systemui" || processName.startsWith("com.android.systemui:")
