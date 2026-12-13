package com.hewei.hukori.network

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Test

class HukoriHttpTraceTest {
    private val call = OkHttpClient().newCall(Request.Builder().url("http://localhost/").build())
    private val first = InetSocketAddress.createUnresolved("first.test", 80)
    private val second = InetSocketAddress.createUnresolved("second.test", 80)

    @Test fun concurrentConnectionAttemptsKeepIndependentStartsIncludingFailures() {
        var ms = 0L
        val trace = HukoriHttpTrace { TimeUnit.MILLISECONDS.toNanos(ms) }
        ms = 10; trace.connectStart(call, first, Proxy.NO_PROXY)
        ms = 20; trace.connectStart(call, second, Proxy.NO_PROXY)
        ms = 30; trace.connectEnd(call, second, Proxy.NO_PROXY, Protocol.HTTP_1_1)
        ms = 40; trace.connectFailed(call, first, Proxy.NO_PROXY, null, IOException("fixture"))
        assertEquals(40L, trace.snapshot().connectMs) // (30 - 20) + (40 - 10)
        trace.callEnd(call)
        assertEquals(40L, trace.snapshot().connectMs)
    }

    @Test fun callTerminationReleasesAttemptsAndLateCallbacksCannotDoubleCount() {
        var ms = 0L
        val trace = HukoriHttpTrace { TimeUnit.MILLISECONDS.toNanos(ms) }
        ms = 10; trace.connectStart(call, first, Proxy.NO_PROXY)
        ms = 30; trace.callFailed(call, IOException("fixture"))
        ms = 40; trace.connectFailed(call, first, Proxy.NO_PROXY, null, IOException("late"))
        assertEquals(20L, trace.snapshot().connectMs)
    }

    @Test fun headerReadStartIsNotReportedAsAReceivedResponse() {
        var ms = 0L
        val trace = HukoriHttpTrace { TimeUnit.MILLISECONDS.toNanos(ms) }
        ms = 10; trace.responseHeadersStart(call)
        assertNull(trace.snapshot().firstResponseHeadersMs)
        val response = Response.Builder().request(call.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").build()
        ms = 90; trace.responseHeadersEnd(call, response)
        assertEquals(90L, trace.snapshot().firstResponseHeadersMs)
        ms = 100; trace.responseHeadersEnd(call, response)
        assertEquals(90L, trace.snapshot().firstResponseHeadersMs)
    }
}
