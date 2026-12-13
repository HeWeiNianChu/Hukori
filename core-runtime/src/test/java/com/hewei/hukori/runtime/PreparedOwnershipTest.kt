package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class PreparedOwnershipTest {
    @Test fun closeWaitsForPhysicalPreparationAndReleasesTheUnpublishedPlan() {
        val entered=CountDownLatch(1);val release=CompletableFuture<Unit>();val disposed=AtomicInteger()
        val engine=RuleEngine("owned-test",configureHandlers={ handlers ->
            handlers.registerPrepared("test.preparing", {
                entered.countDown();release.join()
                object:PreparedScript {
                    override fun execute(bindings:Map<String,Any?>,token:RunToken):Any?=true
                    override fun close(){disposed.incrementAndGet()}
                }
            },ConditionHandler { it as Boolean })
        })
        val worker=Executors.newSingleThreadExecutor()
        try {
            val pending=worker.submit { engine.prepareRule(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="test.preparing")))) }
            assertTrue(entered.await(3,TimeUnit.SECONDS));assertFalse(engine.isIdleForReload())
            engine.close();assertFalse(engine.awaitClosed(10));assertEquals(0,disposed.get())
            release.complete(Unit);pending.get(3,TimeUnit.SECONDS)
            assertTrue(engine.awaitClosed(3000));assertEquals(1,disposed.get())
        } finally { release.complete(Unit);engine.close();worker.shutdownNow() }
    }
    @Test fun supersededPreparationCannotOverwriteANewerPlanOrEscapeRetirement() {
        val entered=CountDownLatch(1);val release=CompletableFuture<Unit>();val disposed=LinkedBlockingQueue<String>()
        val engine=RuleEngine("owned-test",configureHandlers={ handlers ->
            handlers.registerPrepared("test.preparing", { node ->
                if(node.id=="old"){entered.countDown();release.join()}
                object:PreparedScript {
                    override fun execute(bindings:Map<String,Any?>,token:RunToken):Any?=node.id
                    override fun close(){disposed.offer(node.id)}
                }
            },ConditionHandler { false })
        })
        val worker=Executors.newSingleThreadExecutor()
        try {
            fun rule(id:String)=RuleDefinition(id="same",hook=null,actions=listOf(ScriptNode(id=id,provider="test.preparing")))
            val pending=worker.submit { engine.prepareRule(rule("old")) }
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            engine.prepareRule(rule("new"));assertFalse(engine.isIdleForReload())
            release.complete(Unit);pending.get(3,TimeUnit.SECONDS)
            assertEquals("old",disposed.poll(3,TimeUnit.SECONDS))
            engine.close();assertTrue(engine.awaitClosed(3000));assertEquals("new",disposed.poll(3,TimeUnit.SECONDS))
        } finally { release.complete(Unit);engine.close();worker.shutdownNow() }
    }
    @Test fun unpublishedPlanRetainsFailedImageLeaseUntilExplicitCloseRecovery() {
        LocalRuntimeHost(null,ShellExecutor()).use { local ->
            val entered=CountDownLatch(1);val release=CompletableFuture<Unit>()
            val imageAttempts=AtomicInteger();val scriptCloses=AtomicInteger()
            val fail=java.util.concurrent.atomic.AtomicBoolean(true)
            val hash="a".repeat(64)
            val host=object:RuntimeHost by local {
                override fun retainImageAssets(ids:Set<String>):AutoCloseable {
                    assertEquals(setOf(hash),ids);entered.countDown();release.join()
                    return AutoCloseable { imageAttempts.incrementAndGet();check(!fail.get()) { "image lease close failed" } }
                }
            }
            val engine=RuleEngine("owned-image-prepare",host=host,configureHandlers={handlers ->
                handlers.registerPrepared(WallpaperAction.PROVIDER,{object:PreparedScript {
                    override fun execute(bindings:Map<String,Any?>,token:RunToken):Any?=true
                    override fun close() { scriptCloses.incrementAndGet() }
                }},ConditionHandler { false })
            })
            val worker=Executors.newSingleThreadExecutor()
            try {
                val wallpaper=WallpaperAction.withSpec(ScriptNode(provider=WallpaperAction.PROVIDER),WallpaperSpec(WallpaperAction.ASSET_PREFIX+hash))
                val scoped=ScriptNode(provider=ExecutionDomains.ACTION,configuration=ExecutionDomains.config(ExecutionDomainSpec(actions=listOf(wallpaper))))
                val pending=worker.submit { engine.prepareRule(RuleDefinition(hook=null,actions=listOf(scoped))) }
                assertTrue(entered.await(3,TimeUnit.SECONDS));engine.close()
                assertFalse(engine.awaitClosed(10));assertEquals(0,scriptCloses.get());assertEquals(0,imageAttempts.get())
                release.complete(Unit)
                val error=assertThrows(ExecutionException::class.java) { pending.get(3,TimeUnit.SECONDS) }
                assertEquals("image lease close failed",error.cause?.message)
                assertEquals(1,scriptCloses.get());assertEquals(1,imageAttempts.get())
                assertFalse(engine.isIdleForReload());assertFalse(engine.awaitClosed(10))
                fail.set(false);engine.close();assertTrue(engine.awaitClosed(5000))
                assertEquals(1,scriptCloses.get());assertEquals(2,imageAttempts.get());assertTrue(engine.isIdleForReload())
            } finally { fail.set(false);release.complete(Unit);engine.close();worker.shutdownNow() }
        }
    }
    private class Tracker {
        val prepared = AtomicInteger(); val closed = AtomicInteger(); val closeEvent = LinkedBlockingQueue<Unit>()
        var execute: () -> Any? = { true }
        fun register(handlers: CapabilityHandlers) = handlers.registerPrepared("owned.resource", {
            prepared.incrementAndGet()
            object : PreparedScript {
                override fun execute(bindings: Map<String, Any?>, token: RunToken): Any? = execute()
                override fun close() { closed.incrementAndGet(); closeEvent.offer(Unit) }
            }
        }, ConditionHandler { it as Boolean })
        fun rule(id: String) = Samples.command().copy(id = id, conditions = emptyList(), actions = listOf(ScriptNode(provider = "owned.resource")))
    }
    @Test fun manualPreparationIsBoundedAndReplacementAndDeletionReleaseOwners() {
        val t = Tracker()
        RuleEngine("owned-test", configureHandlers = t::register).use { e ->
            repeat(40) { e.prepareRule(t.rule("manual-$it")) }
            assertEquals(40, t.prepared.get()); assertEquals(24, t.closed.get())
            val rule = t.rule("manual-39"); e.prepareRule(rule); assertEquals(25, t.closed.get()) // different node ID => replacement
            e.forgetRule(rule.id); assertEquals(26, t.closed.get())
        }
        assertEquals(t.prepared.get(), t.closed.get())
    }
    @Test fun transientRunsReleaseAfterActualExitAndDoNotReplaceStoredPlan() {
        val t = Tracker(); val entered = CountDownLatch(1); val release = CompletableFuture<Unit>()
        RuleEngine("owned-test", configureHandlers = t::register).use { e ->
            val stored = t.rule("same-id"); e.prepareRule(stored)
            t.execute = { entered.countDown(); release.join(); true }
            val id = e.runTransient(stored.copy(name = "draft"))
            assertTrue(entered.await(2, TimeUnit.SECONDS)); e.cancel(id)
            // Blocking handler owns its prepared resource even after cancellation is requested.
            assertEquals(0, t.closed.get()); release.complete(Unit)
            assertNotNull(t.closeEvent.poll(3, TimeUnit.SECONDS)); assertEquals(1, t.closed.get())
            e.prepareRule(stored); assertEquals(2, t.prepared.get())
        }
        assertEquals(2, t.closed.get())
    }
    @Test fun closedTransientRunReportsUnavailableWithoutCreatingAnotherPlan() {
        val t = Tracker(); val e = RuleEngine("owned-test", configureHandlers = t::register)
        e.close(); assertTrue(e.awaitClosed(5000))
        val id = e.runTransient(t.rule("closed"))
        assertEquals(RunStatus.UNAVAILABLE, e.executionRecords(listOf(id)).single().status)
        assertEquals(0, t.prepared.get()); assertEquals(0, t.closed.get())
    }
    @Test fun busyTransientRunDoesNotPrepareUnusedResources() {
        val t=Tracker();val entered=CountDownLatch(1);val release=CompletableFuture<Unit>()
        val e=RuleEngine("owned-test",configureHandlers=t::register)
        try {
            val rule=t.rule("busy");e.prepareRule(rule)
            t.execute={entered.countDown();release.join();true}
            e.run(rule);assertTrue(entered.await(5,TimeUnit.SECONDS))
            val id=e.runTransient(rule.copy(name="draft"))
            assertEquals(RunStatus.SKIPPED,e.executionRecords(listOf(id)).single().status)
            assertEquals(1,t.prepared.get());assertEquals(0,t.closed.get())
            release.complete(Unit);e.close();assertTrue(e.awaitClosed(5000))
            assertEquals(1,t.closed.get())
        } finally {release.complete(Unit);e.close()}
    }
    @Test fun closedNotificationRunReportsUnavailableAndReleasesItsLease() {
        LocalRuntimeHost(null,ShellExecutor()).use {host ->
            val owner=RuleDefinition(hook=null,actions=listOf(ScriptNode(language=Language.MVEL,source="true")))
            host.update {it.copy(rules=listOf(owner))}
            val lease=AtomicInteger();val e=RuleEngine("owned-notification",host=host)
            e.close();assertTrue(e.awaitClosed(5000))
            val publication=NotificationPublication(NotificationHandle(0,owner.id,"notice","owned-key",NotificationPublisher.APP),NotificationSpec())
            val id=e.runNotificationCallbacks(publication,emptyList(),"",AutoCloseable {lease.incrementAndGet()})
            assertEquals(RunStatus.UNAVAILABLE,e.executionRecords(listOf(id)).single().status)
            assertEquals(1,lease.get());assertTrue(e.isIdleForReload())
        }
    }
    @Test fun automaticPreparedRulesAreNotEvictedByManualCommands() {
        val t = Tracker()
        RuleEngine("owned-test", configureHandlers = t::register).use { e ->
            val auto = t.rule("automatic").copy(automatic = true, enabled = false); e.prepareRule(auto)
            repeat(25) { e.prepareRule(t.rule("manual-$it")) }
            e.prepareRule(auto); assertEquals(26, t.prepared.get()); assertEquals(9, t.closed.get())
        }
        assertEquals(t.prepared.get(), t.closed.get())
    }
}
