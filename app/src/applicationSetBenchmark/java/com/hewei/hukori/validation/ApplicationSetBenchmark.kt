package com.hewei.hukori.validation

import com.hewei.hukori.model.ApplicationProfileKey
import com.hewei.hukori.model.ApplicationReference
import com.hewei.hukori.model.ApplicationSet
import com.hewei.hukori.model.ApplicationSetCapabilities
import com.hewei.hukori.model.ApplicationSetsSettings
import com.hewei.hukori.model.InstalledApplication
import com.hewei.hukori.runtime.ApplicationSetReadView
import com.hewei.hukori.runtime.InstalledApplicationCatalog
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Only compiled into the explicitly selected isolated Release benchmark fixture. */
class ApplicationSetBenchmark private constructor() {
    private var deadlineNanos = 0L
    private val cases = JSONArray()

    private fun run(): JSONObject {
        val report = JSONObject()
            .put("status", "not-run")
            .put("source", "isolated-art-production-methods")
            .put("boundary", "Synthetic immutable rows and one synthetic profile; no Store, PM, Binder, system module, real multi-user, UI latency or ShortX comparison")
            .put("optimization", "Production sources and benchmark callsites optimized together in an isolated Release target; not identical formal APK bytecode")
            .put("threadPriority", android.os.Process.getThreadPriority(android.os.Process.myTid()))
            .put("warmupBatches", WARMUP_BATCHES)
            .put("recordedBatches", RECORDED_BATCHES)
            .put("clock", "System.nanoTime; setup and validation excluded; invocation and result-array writes included")
            .put("percentileMeaning", "Distribution of batch means, not percentiles of individual calls")
            .put("cardinalities", JSONArray(listOf(64, 853, 4096)))
            .put("cases", cases)
        try {
            deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
            for (size in listOf(64, 853, 4096)) measureFixture(Fixture(size))
            report.put("status", "measured").put("correctnessPassed", true)
                .put("completedBatches", cases.length() * RECORDED_BATCHES)
        } catch (error: Throwable) {
            report.put("status", "failed").put("correctnessPassed", false)
                .put("error", error.stackTraceToString())
        }
        return report
    }

    private fun measureFixture(fixture: Fixture) {
        for ((id, expected) in fixture.expectedCounts) {
            measure(fixture.size, "preset-count-cached-$id", 64,
                operation = { fixture.rows.builtinCounts.getValue(id) },
                validate = { check(it == expected) })
        }
        measure(fixture.size, "publication-rebuild-and-count", 1,
            operation = { InstalledApplicationCatalog.Rows.fromSorted(fixture.entries) },
            validate = { value ->
                val rows = value as InstalledApplicationCatalog.Rows
                check(rows !== fixture.rows && rows.builtinCounts == fixture.expectedCounts)
                check(rows.entries == fixture.entries && rows.byPackage.size == fixture.size)
            })

        val warmSettings = fixture.settings()
        warmSettings.find(SET_ID)!!.memberKeys
        for ((kind, target) in listOf("hit" to fixture.hit, "miss" to fixture.miss)) {
            val expected = kind == "hit"
            measure(fixture.size, "contains-warm-$kind", 64,
                operation = { fixture.view(warmSettings).contains(SET_ID, target) },
                validate = { check(it == expected) })
            var coldSettings = fixture.settings()
            measure(fixture.size, "contains-first-index-$kind", 1,
                prepare = { coldSettings = fixture.settings() },
                operation = { fixture.view(coldSettings).contains(SET_ID, target) },
                validate = { check(it == expected) })
        }
        measure(fixture.size, "expand-custom-complete", 1,
            operation = {
                fixture.view(warmSettings).expand(emptyList(), listOf(SET_ID), ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS)
            },
            validate = { check(it == fixture.expectedMembers) })
        measure(fixture.size, "expand-union-deduplicated", 1,
            operation = {
                fixture.view(warmSettings).expand(listOf(fixture.hit), listOf(SET_ID, SET_ID, ApplicationSetCapabilities.SYSTEM),
                    ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS)
            },
            validate = { check(it == fixture.expectedUnion) })
    }

    private fun measure(
        cardinality: Int,
        name: String,
        operations: Int,
        prepare: () -> Unit = {},
        operation: () -> Any,
        validate: (Any) -> Unit,
    ) {
        val samples = JSONArray()
        val warmups = JSONArray()
        val record = JSONObject().put("name", name).put("cardinality", cardinality)
            .put("operationsPerBatch", operations).put("samples", samples)
            .put("warmups", warmups).put("status", "running")
        cases.put(record)
        // Allocate result holders outside the timer. Keep every operation's result alive
        // until it is validated; the optimizer must not discard unused lookups.
        val results = arrayOfNulls<Any>(operations)
        var validated = 0
        var completedWarmups = 0
        try {
            repeat(WARMUP_BATCHES + RECORDED_BATCHES) { batch ->
                check(System.nanoTime() < deadlineNanos) { "Bounded benchmark deadline exceeded" }
                val sample = JSONObject().put("index", if (batch < WARMUP_BATCHES) batch else batch - WARMUP_BATCHES)
                    .put("operations", operations).put("validation", "pending").put("stage", "setup")
                if (batch < WARMUP_BATCHES) warmups.put(sample) else samples.put(sample)
                prepare()
                sample.put("stage", "invocation")
                val start = System.nanoTime()
                try {
                    repeat(operations) { index -> results[index] = operation() }
                } catch (error: Throwable) {
                    sample.put("partialBatchNanos", System.nanoTime() - start)
                        .put("error", error.stackTraceToString())
                    throw error
                }
                val elapsed = System.nanoTime() - start
                sample.put("batchNanos", elapsed).put("meanNanosPerOperation", elapsed.toDouble() / operations)
                    .put("stage", "validation")
                for (index in results.indices) {
                    validate(checkNotNull(results[index]))
                    validated++
                    results[index] = null
                }
                sample.put("validation", "passed").put("stage", "completed")
                if (batch < WARMUP_BATCHES) completedWarmups++
            }
            record.put("status", "measured")
        } catch (error: Throwable) {
            record.put("status", "failed").put("error", error.stackTraceToString())
            throw error
        } finally {
            results.fill(null)
            record.put("validatedResults", validated).put("completedWarmups", completedWarmups)
        }
    }

    private class Fixture(val size: Int) {
        private val owner = ApplicationProfileKey("d150b7f30640433d84a9ecbb69922201", 0)
        val entries = List(size) { index ->
            val pkg = "hukori.benchmark.application" + index.toString().padStart(5, '0')
            val app = InstalledApplication(pkg, pkg, isSystem = index % 3 == 0,
                isXposedModule = index % 7 == 0, userId = 0, profile = owner)
            InstalledApplicationCatalog.Entry(app, pkg)
        }
        val rows = InstalledApplicationCatalog.Rows.fromSorted(entries)
        private val snapshot = InstalledApplicationCatalog.Snapshot(rows, ready = true, modulesReady = true, revision = 1)
        private val packages = entries.mapIndexed { index, entry ->
            if (index % 2 == 0) entry.application.packageName else owner.qualify(entry.application.packageName)
        }
        val expectedCounts = linkedMapOf(
            ApplicationSetCapabilities.ALL to size,
            ApplicationSetCapabilities.SYSTEM to entries.count { it.application.isSystem },
            ApplicationSetCapabilities.USER to entries.count { !it.application.isSystem },
            ApplicationSetCapabilities.XPOSED to entries.count { it.application.isXposedModule },
        )
        val hit = entries.last().application.packageName
        val miss = "hukori.benchmark.absent"
        val expectedMembers = entries.map { ApplicationReference(it.application.packageName, owner) }
        val expectedUnion = listOf(expectedMembers.last()) + expectedMembers.dropLast(1)

        init {
            check(size in 1..ApplicationSetCapabilities.MAX_PACKAGES_PER_SET)
            settings().validate()
            check(rows.builtinCounts == expectedCounts)
        }

        fun settings() = ApplicationSetsSettings(listOf(ApplicationSet(
            id = SET_ID, name = "Hukori benchmark", packages = packages, createdAt = 0, updatedAt = 0,
        )))

        fun view(settings: ApplicationSetsSettings) = ApplicationSetReadView(
            settings, owner, mapOf(owner to 0),
            load = { user, modules ->
                check(user == 0 && (!modules || snapshot.modulesReady))
                snapshot
            },
            checkActive = { check(snapshot.revision == 1L) },
        )
    }

    companion object {
        private const val SET_ID = "hukori_benchmark_members"
        private const val WARMUP_BATCHES = 5
        private const val RECORDED_BATCHES = 30

        @JvmStatic
        fun measure(): String = ApplicationSetBenchmark().run().toString()
    }
}
