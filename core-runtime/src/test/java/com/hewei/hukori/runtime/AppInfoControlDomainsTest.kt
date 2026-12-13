package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AppInfoControlDomainsTest {
    private fun plan(spec: AppInfoSpec) = AppInfoAction.plan(ScriptNode(provider = AppInfoAction.PROVIDER,
        configuration = AppInfoAction.configuration(spec)))
    @Test fun everyOptionalGroupLeavesTheCheapPackageAndNameLanes() {
        val basic = AppInfoSpec(query = "test.app")
        assertEquals(ControlDomain.APP_INFO, ControlDomain.of(plan(basic)))
        assertEquals(ControlDomain.APP_INFO_INDEX, ControlDomain.of(plan(basic.copy(target = AppInfoTarget.APP_NAME))))
        for(group in AppInfoFieldGroup.entries.filter { it != AppInfoFieldGroup.BASIC }) {
            for(target in AppInfoTarget.entries) {
                assertEquals("$target / $group", if(group == AppInfoFieldGroup.STORAGE) ControlDomain.APP_INFO_STORAGE else ControlDomain.APP_INFO_DETAILS,
                    ControlDomain.of(plan(basic.copy(target = target, groups = setOf(AppInfoFieldGroup.BASIC, group)))))
            }
        }
        assertEquals(ControlDomain.APP_INFO_DETAILS, ControlDomain.of(plan(basic.copy(target = AppInfoTarget.FOREGROUND))))
    }
    @Test fun blockedStorageDoesNotBlockBasicRequestsOrLogicalCancellationAndCloseWaitsForExit() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val closed = CountDownLatch(1)
        val controller = SystemControlController(SystemControlBackend { domain, _ -> object : SystemControlBinding {
            override fun execute(plan: SystemControlPlan, token: RunToken): Any {
                if(domain == ControlDomain.APP_INFO_STORAGE) { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
                return mapOf("status" to "FOUND")
            }
            override fun read(plan: SystemControlPlan, token: RunToken): Any = error("not a condition")
            override fun matches(plan: SystemControlPlan, value: Any) = false
            override fun close() { if(domain == ControlDomain.APP_INFO_STORAGE) closed.countDown() }
        } }, { 0 })
        val basic = controller.prepare(plan(AppInfoSpec(query = "test.app")))
        val storage = controller.prepare(plan(AppInfoSpec(query = "test.app", groups = setOf(AppInfoFieldGroup.STORAGE))))
        try {
            val parent = RunToken()
            val pending = storage.execute(emptyMap(), parent) as PendingAction
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val fast = basic.execute(emptyMap(), RunToken()) as PendingAction
            assertEquals("FOUND", (fast.future.get(3, TimeUnit.SECONDS) as Map<*, *>)["status"])
            parent.cancelled = true; assertTrue(pending.future.isCompletedExceptionally)
            storage.close(); assertEquals(1L, closed.count)
            release.countDown(); assertTrue(closed.await(3, TimeUnit.SECONDS))
        } finally { release.countDown(); basic.close(); storage.close(); controller.close(); assertTrue(controller.awaitClosed(3000)) }
    }
}
