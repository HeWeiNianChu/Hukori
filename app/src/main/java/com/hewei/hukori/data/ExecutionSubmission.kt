package com.hewei.hukori.data

import kotlinx.serialization.Serializable

@Serializable data class ExecutionSubmission(
    val requestId: String,
    val ruleId: String,
    val executionId: String? = null,
    val startedElapsedNs: Long? = null,
    val bootCount: Int = -1,
    val totalDurationNs: Long? = null,
    val error: String? = null,
    val resultVisibleDurationNs: Long? = null,
)
