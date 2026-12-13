package com.hewei.hukori.model

/** Catalog scope only. Individual runtime adapters still validate their DEX, fields and services. */
object SystemEventAvailability {
    val ids: Set<String> = setOf(Providers.HOOK, Providers.AUTHENTICATION, Providers.CREDENTIAL, Providers.BROADCAST, Providers.SETTING) +
        StateTriggers.ids + DeviceTriggers.ids + ScreenTriggers.ids + ScreenshotTriggers.ID + TouchIdleTriggers.ID

    sealed class Warning(val badge: String, val detail: String) {
        class SourceFailure(detail: String) : Warning("暂不可用", detail)
        object ModuleDisconnected : Warning("需连接模块", "需要连接系统模块")
        object SystemUiDisconnected : Warning("需连接 SystemUI", "SystemUI 尚未连接，密码、PIN 和图案结果暂不可用")
    }

    fun warning(card: CapabilityCard, runtime: RuntimeState): Warning? {
        if (card.kind != CapabilityKind.TRIGGER || card.provider == Providers.HOOK) return null
        error(card.provider, runtime.errors)?.let { return Warning.SourceFailure(it) }
        if (!runtime.connected) return Warning.ModuleDisconnected
        if (card.provider == Providers.AUTHENTICATION && !runtime.systemUiConnected) return Warning.SystemUiDisconnected
        return null
    }

    /** No reported error is not a claim of verification on the current device. */
    fun error(provider: String, errors: Map<String, String>): String? {
        if (provider == Providers.HOOK) return null
        errors[provider]?.let { return it }
        if (provider == Providers.AUTHENTICATION) errors["authenticationCounting"]?.let { return it }
        errors["com.android.systemui:$provider"]?.let { return it }
        if(provider==NfcTriggers.ID)errors["${NfcTriggers.PACKAGE}:$provider"]?.let{return it}
        if (provider in KeyTriggers.ids) return errors[KeyTriggers.SOURCE_ERROR]
        if (provider == ScreenContent.WATCH) return errors[ScreenContent.SUBSCRIPTION_ERROR]
        // The three time providers share one owned scheduler and its concrete failure channel.
        if (provider in TimeTriggers.ids) return errors["time"]
        if (provider == ScreenshotTriggers.ID) errors.entries.firstOrNull { (key, _) ->
            val suffix = ":$provider"
            key.endsWith(suffix) && key.removeSuffix(suffix).let { host ->
                ScreenshotNativeEvents.accepts(host, setOf(host.substringBefore(':')), host)
            }
        }?.let { return it.value }
        if (provider in FileMediaTriggers.peers) errors.entries.firstOrNull { it.key.endsWith(":$provider") }?.let { return it.value }
        if (provider == TelephonyTriggers.SMS) {
            PhoneNativeEvents.hosts.forEach { errors["$it:$provider"]?.let { error -> return error } }
            errors["phone:$provider"]?.let { return it }
        }
        return null
    }
}
