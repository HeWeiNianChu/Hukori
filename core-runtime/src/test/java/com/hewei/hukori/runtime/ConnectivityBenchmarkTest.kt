package com.hewei.hukori.runtime
import org.junit.Test
import java.lang.management.ManagementFactory
class ConnectivityBenchmarkTest {
    @Test fun interleavedControllerMeasurements() {
        if(System.getenv("HUKORI_CONNECTIVITY_BENCHMARK") != "true") return
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val thread = Thread.currentThread().id
        ConnectivityBenchmark().run({ bean.currentThreadCpuTime }, { bean.getThreadAllocatedBytes(thread) }, ::println)
    }
}
