package com.hewei.hukori.validation

import android.app.Instrumentation

/** Kept as the existing runner entry; configuration checks now exercise explicit confirmation. */
object DeviceCapabilityUiChecks {
    @JvmStatic fun run(runner: Instrumentation) = NodeConfigurationUiChecks.run(runner)
}
