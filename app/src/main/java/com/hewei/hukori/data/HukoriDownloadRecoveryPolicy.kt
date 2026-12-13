package com.hewei.hukori.data

import android.app.job.JobScheduler
import com.hewei.hukori.model.*
import com.hewei.hukori.network.HukoriDownloadRecord

/** One real recovery event may replace an interrupted job, without renewing UIDT privilege. */
internal object HukoriDownloadRecoveryPolicy {
    fun interrupted(row: HukoriDownloadRecord) = row.recoverable && row.spec.automaticRecovery &&
        row.spec.mode == HukoriDownloadMode.BACKGROUND &&
        row.snapshot.state == HukoriDownloadState.INTERRUPTED &&
        row.snapshot.error?.code == "PROCESS_INTERRUPTED"

    fun mayReplace(row: HukoriDownloadRecord, reasons: IntArray?): Boolean = interrupted(row) &&
        reasons?.size == 1 && reasons[0] == JobScheduler.PENDING_JOB_REASON_UNDEFINED
}
