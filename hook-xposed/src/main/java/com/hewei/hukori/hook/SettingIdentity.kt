package com.hewei.hukori.hook

/** SettingsState: lower 32 bits are type/user; newer per-device keys use the upper 32 bits. */
internal data class SettingIdentity(val namespace: String, val user: Int) {
    companion object {
        fun local(key: Number): SettingIdentity? {
            val packed = key.toLong()
            if (key is Long && packed ushr 32 != 0L) return null
            val low = packed.toInt()
            val namespace = when (low ushr 28) { 1 -> "Global"; 2 -> "System"; 3 -> "Secure"; else -> return null }
            return SettingIdentity(namespace, low and 0x0fffffff)
        }
    }
}
