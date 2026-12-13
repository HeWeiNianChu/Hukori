package com.hewei.hukori.discovery

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DexKitLibraryLoaderTest {
    @Test fun moduleLoadsPackageManagerPathOnce() {
        val paths=mutableListOf<String>()
        val library=DexKitLibraryLoader({error("wrong loader")},{paths.add(it)})
        library.configure("/data/app/module/lib/arm64/libdexkit.so")
        library.load();library.configure("/unrelated/libdexkit.so");library.load()
        assertEquals(listOf("/data/app/module/lib/arm64/libdexkit.so"),paths)
    }
    @Test fun failedLoadCanRetryWithoutTryingAnotherPath() {
        var calls=0;val library=DexKitLibraryLoader({error("unexpected fallback")},{
            if(calls++==0)throw UnsatisfiedLinkError("fixture")
        })
        library.configure("/installed/libdexkit.so")
        assertThrows(UnsatisfiedLinkError::class.java) { library.load() }
        library.load();library.load();assertEquals(2,calls)
    }
    @Test fun configurationCanRecoverAnEarlierMissingDefaultPath() {
        val paths=mutableListOf<String>();val library=DexKitLibraryLoader({throw UnsatisfiedLinkError("APK compressed")},{paths.add(it)})
        assertThrows(UnsatisfiedLinkError::class.java) { library.load() }
        library.configure("/installed/libdexkit.so");library.load()
        assertEquals(listOf("/installed/libdexkit.so"),paths)
    }
    @Test fun concurrentRequestsLoadOnce() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val calls=AtomicInteger()
        val library=DexKitLibraryLoader({error("wrong loader")},{calls.incrementAndGet();entered.countDown();check(release.await(5,TimeUnit.SECONDS))})
        library.configure("/installed/libdexkit.so");val pool=Executors.newFixedThreadPool(4)
        try {
            val first=pool.submit { library.load() };assertTrue(entered.await(5,TimeUnit.SECONDS))
            val others=(1..3).map { pool.submit { library.load() } };release.countDown()
            first.get(5,TimeUnit.SECONDS);others.forEach { it.get(5,TimeUnit.SECONDS) };assertEquals(1,calls.get())
        } finally { release.countDown();pool.shutdownNow() }
    }
    @Test fun ordinaryApplicationUsesExistingNativeSearchPathOnce() {
        val count=AtomicInteger();val library=DexKitLibraryLoader({count.incrementAndGet()},{error("unused")})
        library.load();library.load();assertEquals(1,count.get())
    }
}
