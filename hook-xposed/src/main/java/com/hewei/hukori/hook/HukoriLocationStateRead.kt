package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.HukoriMethodContracts

/** Prepare the actual no-argument boolean reader before acquiring a broadcast registration.
 * An absent API stays unavailable; never read Settings or introduce a polling substitute. */
internal object HukoriLocationStateRead {
    fun prepare(manager: Any): ControlCalls {
        val method = HukoriMethodContracts.optional(manager.javaClass, "isLocationEnabled", Boolean::class.javaPrimitiveType)
            ?: throw CapabilityUnavailable("定位开关读取接口没有匹配的无参布尔契约")
        return ControlCalls(HukoriMethodContracts.bind(manager, method), Boolean::class.javaPrimitiveType)
    }
}
