package com.hewei.hukori.model

/** Active AppOps sessions only: permission checks and noted accesses have no synthetic lifetime. */
object PrivacyUsage {
    const val MIN_RUNTIME_VERSION = 21
    val operations = linkedMapOf("LOCATION" to "定位", "CAMERA" to "相机", "MICROPHONE" to "录音（麦克风）")
    fun selected(spec: TriggerSpec): Set<String> = if ("operations" in spec.configuration)
        ApplicationTriggers.strings(spec, "operations") else operations.keys
    /** Named platform operations are read once from the actual framework, including vendor backports. */
    val operationNames = linkedMapOf(
        "OP_COARSE_LOCATION" to "LOCATION", "OP_FINE_LOCATION" to "LOCATION", "OP_GPS" to "LOCATION",
        "OP_MONITOR_LOCATION" to "LOCATION", "OP_MONITOR_HIGH_POWER_LOCATION" to "LOCATION",
        "OP_FINE_LOCATION_SOURCE" to "LOCATION", "OP_COARSE_LOCATION_SOURCE" to "LOCATION", "OP_EMERGENCY_LOCATION" to "LOCATION",
        "OP_CAMERA" to "CAMERA", "OP_PHONE_CALL_CAMERA" to "CAMERA", "OP_CAMERA_SANDBOXED" to "CAMERA",
        "OP_RECORD_AUDIO" to "MICROPHONE", "OP_PHONE_CALL_MICROPHONE" to "MICROPHONE",
        "OP_RECORD_AUDIO_HOTWORD" to "MICROPHONE", "OP_RECORD_AUDIO_SANDBOXED" to "MICROPHONE",
    )
    fun bindOperations(constants: Map<String, Int>): Map<Int, String> {
        require(setOf("OP_COARSE_LOCATION", "OP_FINE_LOCATION", "OP_CAMERA", "OP_RECORD_AUDIO").all { it in constants }) {
            "隐私操作常量不完整"
        }
        return buildMap {
            operationNames.forEach { (name, operation) -> constants[name]?.let { code ->
                require(code >= 0 && (get(code) == null || get(code) == operation)) { "隐私操作常量冲突：$name" }
                put(code, operation)
            } }
        }
    }
    // Historical model fixtures; runtime adapters supply the verified map instead of an SDK profile.
    fun operation(code: Int, profile: Int): String? = when (code) {
        0, 1, 2, 41, 42, 108, 109 -> "LOCATION"
        26, 101 -> "CAMERA"
        27, 100, 102 -> "MICROPHONE"
        147 -> if (profile == 36) "LOCATION" else null
        134 -> if (profile == 36) "CAMERA" else null
        135 -> if (profile == 36) "MICROPHONE" else null
        else -> null
    }
}
