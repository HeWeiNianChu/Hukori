package com.hewei.hukori.ipc

import java.io.OutputStream

/** Signal reliable-pipe failure before use closes its descriptor, including post-write digest errors. */
internal fun writeReliableGesture(output: OutputStream, reportFailure: (Throwable) -> Unit, write: (OutputStream) -> Unit) {
    output.use { stream ->
        try { write(stream) }
        catch (failure: Throwable) {
            try { reportFailure(failure) }
            catch (report: Throwable) { if (report !== failure) failure.addSuppressed(report) }
            throw failure
        }
    }
}
