package com.hewei.hukori.model

/** A process is admitted only with the exact host selected from enabled system components. */
object ScreenshotNativeEvents {
    const val SYSTEM_UI = "com.android.systemui"
    const val SYSTEM_UI_SCREENSHOT = "$SYSTEM_UI:screenshot"
    const val OPLUS = "com.oplus.screenshot"
    const val MIUI = "com.miui.screenshot"
    val vendors = setOf(OPLUS, MIUI)
    private val vendorProcesses = setOf(OPLUS, "$OPLUS:activity", MIUI)
    /** Known diagnostic examples, not an Android/ROM/process admission whitelist. */
    val processes = setOf(SYSTEM_UI, SYSTEM_UI_SCREENSHOT) + vendorProcesses

    private val privateProcessName = Regex("[A-Za-z0-9_.]+")

    fun accepts(process: String, packages: Set<String>, expectedProcess: String): Boolean {
        if (process != expectedProcess || process.substringBefore(':') !in packages) return false
        return process in vendorProcesses || process == SYSTEM_UI ||
            process.startsWith("$SYSTEM_UI:") && process.substringAfter(':').matches(privateProcessName)
    }

    /** Only a native screenshot owner may project a system-wide screenshot process to the active user. */
    fun usesActiveUser(process: String, packages: Set<String>, expectedProcess: String) =
        accepts(process, packages, expectedProcess) && process.substringBefore(':') == SYSTEM_UI

    fun allowsStage(requested: Boolean, saved: Boolean, stage: String?) = when(stage) {
        "REQUESTED" -> requested
        "SAVED" -> saved
        else -> false
    }
}
