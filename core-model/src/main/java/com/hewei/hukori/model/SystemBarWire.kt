package com.hewei.hukori.model

import kotlinx.serialization.Serializable

/** Private authenticated SystemUI channel; does not reuse notification payloads. */
@Serializable data class SystemBarUiControl(
    val user: Int,
    val display: Int,
    val revision: Long,
    val status: SystemBarMode? = null,
    val navigation: SystemBarMode? = null,
    val statusSpec: SystemBarSpec = SystemBarSpec(),
    val navigationSpec: SystemBarSpec = SystemBarSpec(),
    val keyboard: Boolean = false,
    val transientStatus: Boolean = false,
    val transientNavigation: Boolean = false,
    val session: Long = 0,
)

@Serializable data class SystemBarUiState(
    val user: Int,
    val display: Int,
    val revision: Long,
    val sequence: Long,
    val lockscreen: Boolean,
    val notifications: Boolean,
    val statusVisible: Boolean?,
    val statusReserved: Boolean?,
    val navigationVisible: Boolean?,
    val error: String? = null,
    val session: Long = 0,
)
