package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test

class SystemEventAvailabilityTest {
    private val triggers = BuiltinCapabilities.definitions.filter { it.kind == CapabilityKind.TRIGGER }
        .map { requireNotNull(it.trigger).provider }.toSet()

    @Test fun catalogContainsExactlyTheSystemTriggers() {
        val catalog = BuiltinCapabilities.definitions.filter { it.kind == CapabilityKind.TRIGGER && it.category == "系统事件" }.mapNotNull { it.trigger?.provider }.toSet()
        assertEquals(33, SystemEventAvailability.ids.size)
        assertEquals(catalog, SystemEventAvailability.ids)
    }
    @Test fun everyCatalogTriggerWithoutReportedFailureHasNoError() {
        assertEquals(Providers.triggers, triggers)
        for (id in triggers) {
            assertNull(id, SystemEventAvailability.error(id, emptyMap()))
        }
    }
    @Test fun screenKeysAndTimeUseReportedFailuresWithoutSeparateAdmissionLists() {
        for (id in KeyTriggers.ids + TimeTriggers.ids + ScreenContent.WATCH) {
            assertTrue(id, id in triggers)
            assertNull(id, SystemEventAvailability.error(id, emptyMap()))
            assertEquals(id, "source missing", SystemEventAvailability.error(id, mapOf(id to "source missing")))
        }
    }
    @Test fun everyCatalogTriggerKeepsItsOwnFailureAndSystemUiAlias() {
        for (id in triggers - Providers.HOOK) {
            val direct = "$id source missing"
            val systemUi = "$id SystemUI missing"
            assertEquals(id, direct, SystemEventAvailability.error(id, mapOf(id to direct)))
            assertEquals(id, systemUi, SystemEventAvailability.error(id, mapOf("com.android.systemui:$id" to systemUi)))
            assertEquals(id, direct, SystemEventAvailability.error(id,
                mapOf("com.android.systemui:$id" to systemUi, id to direct)))
            for (other in triggers - id) {
                assertNull("$id must not affect $other", SystemEventAvailability.error(other,
                    mapOf(id to direct, "com.android.systemui:$id" to systemUi)))
            }
        }
    }
    @Test fun keySourceAndScreenSubscriptionFailuresAreScopedAndNeverOverrideDirectErrors() {
        val shared = mapOf("keys" to "按键来源异常", ScreenContent.SUBSCRIPTION_ERROR to "订阅失败", "time" to "时间错误")
        for (provider in triggers) {
            val expected = when (provider) {
                in KeyTriggers.ids -> "按键来源异常"
                ScreenContent.WATCH -> "订阅失败"
                in TimeTriggers.ids -> "时间错误"
                else -> null
            }
            assertEquals(provider, expected, SystemEventAvailability.error(provider, shared))
            assertNull(provider, SystemEventAvailability.error(provider, mapOf("keys.delivery" to "队列已满")))
            if (provider == Providers.HOOK) continue
            val alias = shared + ("com.android.systemui:$provider" to "具体来源")
            assertEquals(provider, "具体来源", SystemEventAvailability.error(provider, alias))
            assertEquals(provider, "直接错误", SystemEventAvailability.error(provider, alias + (provider to "直接错误")))
        }
    }

    @Test fun catalogWarningUsesSourceAndConnectionStateIndependentlyOfMessageText() {
        val connected = RuntimeState(connected = true, systemUiConnected = true)
        val disconnected = RuntimeState()
        for (definition in BuiltinCapabilities.definitions) {
            val card = definition.card()
            val entry = SystemEventAvailability
            assertNull(card.id, entry.warning(card, connected))
            val detail = "适配服务连接失败"
            val failed = mapOf(card.provider to detail)
            if (card.kind != CapabilityKind.TRIGGER || card.provider == Providers.HOOK) {
                assertNull(card.id, entry.warning(card, disconnected.copy(errors = failed)))
                continue
            }
            assertSame(card.id, SystemEventAvailability.Warning.ModuleDisconnected, entry.warning(card, disconnected))
            for (state in listOf(connected, disconnected)) {
                val warning = entry.warning(card, state.copy(errors = failed))
                assertTrue(card.id, warning is SystemEventAvailability.Warning.SourceFailure)
                assertEquals(card.id, detail, warning!!.detail)
                assertEquals(card.id, "暂不可用", warning.badge)
            }
            val partial = entry.warning(card, connected.copy(systemUiConnected = false))
            if (card.provider == Providers.AUTHENTICATION) assertSame(SystemEventAvailability.Warning.SystemUiDisconnected, partial)
            else assertNull(card.id, partial)
        }
    }
    @Test fun screenshotHostsKeepTheirErrorsAndPrecedence() {
        val id = ScreenshotTriggers.ID
        for (host in ScreenshotNativeEvents.processes) {
            assertEquals(host, "$host unavailable", SystemEventAvailability.error(id, mapOf("$host:$id" to "$host unavailable")))
        }
        val vendorErrors = ScreenshotNativeEvents.processes.associate { "$it:$id" to "$it unavailable" }
        assertEquals("direct", SystemEventAvailability.error(id, vendorErrors + (id to "direct")))
        assertEquals("com.android.systemui unavailable", SystemEventAvailability.error(id, vendorErrors))
        assertEquals("com.android.systemui:screenshot unavailable", SystemEventAvailability.error(id,
            vendorErrors - "com.android.systemui:$id"))
        val renamed = "com.android.systemui:capture_worker"
        assertEquals("not ready", SystemEventAvailability.error(id, mapOf("$renamed:$id" to "not ready")))
        assertNull(SystemEventAvailability.error(id, mapOf("com.foreign:screenshot:$id" to "forged")))
    }
    @Test fun smsHostsAndLegacyAliasKeepTheirErrorsAndPrecedence() {
        val id = TelephonyTriggers.SMS
        for (host in PhoneNativeEvents.hosts + "phone") {
            assertEquals(host, "$host unavailable", SystemEventAvailability.error(id, mapOf("$host:$id" to "$host unavailable")))
        }
        val errors = PhoneNativeEvents.hosts.associate { "$it:$id" to "$it unavailable" } +
            mapOf("phone:$id" to "legacy", "com.android.systemui:$id" to "systemUi", id to "direct")
        assertEquals("direct", SystemEventAvailability.error(id, errors))
        assertEquals("systemUi", SystemEventAvailability.error(id, errors - id))
        assertEquals("com.android.phone unavailable", SystemEventAvailability.error(id, errors - id - "com.android.systemui:$id"))
        assertEquals("legacy", SystemEventAvailability.error(id, mapOf("phone:$id" to "legacy")))
    }
    @Test fun newProvidersDoNotNeedCatalogAdmissionEntries() {
        val id = "custom.trigger.future"
        assertNull(SystemEventAvailability.error(id, emptyMap()))
        assertEquals("actual failure", SystemEventAvailability.error(id, mapOf(id to "actual failure")))
    }
    @Test fun realErrorsAreNotFilteredByTheirWording() {
        val message = "当前系统构建尚未适配"
        assertEquals(message, SystemEventAvailability.error(ScreenContent.WATCH, mapOf(ScreenContent.WATCH to message)))
    }
    @Test fun methodHookKeepsItsDedicatedStatusHandling() {
        assertNull(SystemEventAvailability.error(Providers.HOOK, mapOf(Providers.HOOK to "hook error",
            "com.android.systemui:${Providers.HOOK}" to "SystemUI hook error")))
    }
    @Test fun timeProvidersUseTheirSharedFailureWithoutSampleAdmissionOrErrorLeakage() {
        for (id in TimeTriggers.ids) {
            assertNull(SystemEventAvailability.error(id, emptyMap()))
            assertEquals("clock registration failed", SystemEventAvailability.error(id,
                mapOf("time" to "clock registration failed")))
            assertEquals("provider failure", SystemEventAvailability.error(id,
                mapOf("time" to "shared", id to "provider failure")))
            assertEquals("specific process failure", SystemEventAvailability.error(id,
                mapOf("time" to "shared", "com.android.systemui:$id" to "specific process failure")))
        }
        for (id in triggers - TimeTriggers.ids) {
            assertNull(id, SystemEventAvailability.error(id, mapOf("time" to "clock registration failed")))
        }
    }
    @Test fun authenticationCountingSourceErrorIsVisibleInTheCatalog() {
        assertEquals("source update required", SystemEventAvailability.error(Providers.AUTHENTICATION,
            mapOf("authenticationCounting" to "source update required")))
    }
}
