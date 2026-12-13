package com.hewei.hukori.screentools.worker

import android.content.Context
import java.io.File

/** Local-only bounded diagnostics, installed before any original/native code is invoked. */
internal class HukoriWorkerDiagnostics(context: Context) {
    private val file = File(context.filesDir, "hukori-screen-tools/worker-errors.log")
    @Synchronized fun record(error: Throwable) {
        try {
            check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
            if (file.length() > 256 * 1024) {
                val previous = File(file.parentFile, "worker-errors.previous.log")
                if (previous.exists() && !previous.delete()) return
                if (!file.renameTo(previous)) return
            }
            file.appendText("${System.currentTimeMillis()} ${Thread.currentThread().name}\n${error.stackTraceToString().take(16384)}\n")
        } catch (_: Throwable) { /* A failed logger must not cause a system-provider crash report. */ }
    }
}
