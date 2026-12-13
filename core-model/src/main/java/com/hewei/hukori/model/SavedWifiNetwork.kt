package com.hewei.hukori.model

import kotlinx.serialization.Serializable

/** Manager-only metadata. Passwords, identities and credential-bearing WifiConfigurations never cross IPC. */
@Serializable data class SavedWifiNetwork(val networkId: Int, val ssid: String)
