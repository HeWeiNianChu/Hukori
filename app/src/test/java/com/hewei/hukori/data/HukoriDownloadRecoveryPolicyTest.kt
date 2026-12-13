package com.hewei.hukori.data

import android.app.job.JobScheduler
import com.hewei.hukori.model.*
import com.hewei.hukori.network.HukoriDownloadRecord
import org.junit.Assert.*
import org.junit.Test

class HukoriDownloadRecoveryPolicyTest {
    private fun row() = HukoriDownloadRecord(
        spec = HukoriDownloadSpec(mode = HukoriDownloadMode.BACKGROUND, automaticRecovery = true),
        snapshot = HukoriDownloadTaskSnapshot("owned", "owned.bin", HukoriDownloadState.INTERRUPTED,
            error = HukoriNetworkError("PROCESS_INTERRUPTED", "fixture")), recoverable = true)

    @Test fun aProcessCheckpointMayRequestAnOrdinaryReplacement() {
        assertTrue(HukoriDownloadRecoveryPolicy.mayReplace(row(), intArrayOf(JobScheduler.PENDING_JOB_REASON_UNDEFINED)))
    }
    @Test fun runningRestrictedAndFutureUnknownReasonsRetainTheOldJob() {
        for (reason in listOf(-2, -1) + (1..16) + 12345) {
            assertFalse("reason=$reason", HukoriDownloadRecoveryPolicy.mayReplace(row(), intArrayOf(reason)))
            assertFalse("mixed=$reason", HukoriDownloadRecoveryPolicy.mayReplace(row(), intArrayOf(0, reason)))
        }
        assertFalse(HukoriDownloadRecoveryPolicy.mayReplace(row(), null))
        assertFalse(HukoriDownloadRecoveryPolicy.mayReplace(row(), intArrayOf()))
    }
    @Test fun systemInterruptionsAndUserDecisionsAreNotProcessRecovery() {
        for (state in HukoriDownloadState.entries.filter { it != HukoriDownloadState.INTERRUPTED })
            assertFalse(state.name, HukoriDownloadRecoveryPolicy.mayReplace(row().let { it.copy(snapshot = it.snapshot.copy(state = state)) }, intArrayOf(0)))
        for (code in listOf("JOB_INTERRUPTED", "USER_STOPPED", "NETWORK_UNAVAILABLE"))
            assertFalse(code, HukoriDownloadRecoveryPolicy.mayReplace(row().let { it.copy(snapshot = it.snapshot.copy(error = HukoriNetworkError(code, "fixture"))) }, intArrayOf(0)))
        assertFalse(HukoriDownloadRecoveryPolicy.mayReplace(row().copy(recoverable = false), intArrayOf(0)))
        assertFalse(HukoriDownloadRecoveryPolicy.mayReplace(row().let { it.copy(spec = it.spec.copy(automaticRecovery = false)) }, intArrayOf(0)))
        assertFalse(HukoriDownloadRecoveryPolicy.mayReplace(row().let { it.copy(spec = it.spec.copy(mode = HukoriDownloadMode.WAIT)) }, intArrayOf(0)))
    }
}
