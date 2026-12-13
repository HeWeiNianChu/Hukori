package com.hewei.hukori.hook

import android.content.pm.ApplicationInfo
import android.os.Build
import com.hewei.hukori.files.FileStartupException
import com.hewei.hukori.files.FileManager
import com.hewei.hukori.runtime.HukoriFileWorkers
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModuleInterface
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowProcess
import org.robolectric.util.ReflectionHelpers

/** Actual module entry through a local API102 fixture; stops before unrelated JNI/Hook work. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class FileWorkerPreparationTest {
    @get:Rule val folder = TemporaryFolder()
    @After fun release() { HukoriFileWorkers.releasePrepared(); ShadowProcess.setUid(10000) }
    private fun field(value: Any, name: String): Any? = value.javaClass.getDeclaredField(name).run {
        isAccessible = true; get(value)
    }
    private fun source() = requireNotNull(field(HukoriFileWorkers, "source"))
    private fun apk(file: File = folder.newFile("base.apk")): File {
        ReflectionHelpers.setStaticField(Build::class.java, "SUPPORTED_64_BIT_ABIS", arrayOf("x86_64"))
        ReflectionHelpers.setStaticField(Build::class.java, "SUPPORTED_32_BIT_ABIS", arrayOf("x86"))
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((abi, machine, bits) in listOf(Triple("x86_64", 62, 2), Triple("x86", 3, 1))) {
                val bytes = ByteArray(if (bits == 2) 64 else 52)
                byteArrayOf(127, 69, 76, 70, bits.toByte(), 1, 1).copyInto(bytes)
                bytes[16] = 3; bytes[18] = machine.toByte()
                bytes[if (bits == 2) 52 else 40] = bytes.size.toByte()
                zip.putNextEntry(ZipEntry("assets/hukori-files/$abi/worker")); zip.write(bytes); zip.closeEntry()
            }
        }
        return file
    }
    private fun initial(apk: File, system: Boolean): HukoriModule {
        val info = ApplicationInfo().apply {
            sourceDir = apk.path
            nativeLibraryDir = File(folder.root.parentFile, "hukori-unrelated-native-fixture").path
        }
        val framework = Proxy.newProxyInstance(XposedInterface::class.java.classLoader,
            arrayOf(XposedInterface::class.java)) { _, method, _ ->
            when (method.name) {
                "getModuleApplicationInfo" -> info
                else -> error("Unexpected framework call: ${method.name}")
            }
        } as XposedInterface
        val module = HukoriModule()
        module.attachFramework(framework) { error("Unexpected detach") }
        val failure = assertThrows(IllegalStateException::class.java) {
            module.onModuleLoaded(object : XposedModuleInterface.ModuleLoadedParam {
                override fun isSystemServer() = system
                override fun getProcessName() = if (system) "system-alias" else "owned.app"
            })
        }
        assertEquals("native_installation_mismatch", failure.message)
        return module
    }
    @Test fun systemIdentityCapturesBeforeInstallationDisappearsAndRetirementReleasesIt() {
        val apk = apk(); val module = initial(apk, true)
        val state = source(); val image = requireNotNull(field(state, "prepared"))
        assertNull(field(state, "resolve")); assertTrue(apk.delete())
        val capture = state.javaClass.getDeclaredMethod("capture").apply { isAccessible = true }
        assertSame(image, capture.invoke(state))
        module.javaClass.getDeclaredMethod("closeOwnedResources").apply { isAccessible = true }.invoke(module)
        assertNull(field(HukoriFileWorkers, "source"))
    }
    @Test fun ordinaryModuleEntryDoesNotCaptureUnusedFileImage() {
        val apk = apk(); initial(apk, false)
        assertNull(field(source(), "prepared")); assertNotNull(field(source(), "resolve"))
    }
    @Test fun failedPreparationCanRecoverOnExplicitUseAndClosedManagerDropsItsSource() {
        val apk = folder.newFile("broken.apk"); var resolves = 0
        HukoriFileWorkers.configure { resolves++; apk.path to folder.root }
        val state = source(); assertNotNull(field(state, "failure")); assertNull(field(state, "prepared"))
        apk(apk)
        state.javaClass.getDeclaredMethod("capture").apply { isAccessible = true }.invoke(state)
        assertEquals(2, resolves); assertNull(field(state, "failure")); assertNull(field(state, "resolve"))
        val manager = requireNotNull(HukoriFileWorkers.create { error("Unused manager must not launch Root") })
        val launcher = FileManager::class.java.getDeclaredField("launcher").run { isAccessible = true; get(manager) }
        HukoriFileWorkers.releasePrepared()
        assertSame(state, field(launcher, "ownedSource"))
        manager.close(); assertTrue(manager.awaitClosed(1000))
        assertNull(field(launcher, "ownedSource")); assertNull(field(launcher, "rootCommand"))
    }

    /** Exercises the actual launcher: the old /system/bin/sh prefix fails on this host. */
    @Test fun systemIdentityLaunchesConfiguredRootDirectlyWithLiteralArguments() {
        ShadowProcess.setUid(1000)
        val workerDirectory = folder.newFolder("worker files 'quoted'")
        val image = apk()
        val fakeSu = File(folder.newFolder("root tools"), "fake su")
        fakeSu.writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\"\n")
        assertTrue(fakeSu.setExecutable(true))
        HukoriFileWorkers.configure { image.path to workerDirectory }
        val manager = requireNotNull(HukoriFileWorkers.create {
            "'${fakeSu.path}' --mount-master --marker 'literal \$HOME; not-a-command'"
        })
        val launcher = field(manager, "launcher") as FileManager.Launcher
        try {
            assertTrue(launcher.description().contains("callerUid=1000"))
            val process = launcher.start()
            try {
                process.outputStream.close()
                assertTrue("fake Root must exit", process.waitFor(5, TimeUnit.SECONDS))
                assertEquals(0, process.exitValue())
                val args = process.inputStream.bufferedReader().use { it.readLines() }
                assertEquals("", process.errorStream.bufferedReader().use { it.readText() })
                val bootstrap = workerDirectory.listFiles()!!.single()
                assertEquals(listOf("--mount-master", "--marker", "literal \$HOME; not-a-command", "-c",
                    "exec '" + bootstrap.path.replace("'", "'\\''") + "'"), args)
                launcher.releaseBootstrap(process)
                assertFalse(bootstrap.exists())
            } finally {
                if (process.isAlive) process.destroyForcibly()
                assertTrue(process.waitFor(5, TimeUnit.SECONDS))
                process.inputStream.close(); process.errorStream.close(); process.outputStream.close()
                launcher.releaseBootstrap(process)
            }
        } finally {
            manager.close(); assertTrue(manager.awaitClosed(1000))
        }
        assertNull(field(launcher, "ownedSource")); assertNull(field(launcher, "rootCommand"))
    }

    @Test fun invalidRootArgumentsAndLaunchFailureCleanPreparedBootstrap() {
        val workerDirectory = folder.newFolder("failed-workers")
        val image = apk()
        HukoriFileWorkers.configure { image.path to workerDirectory }
        for (command in listOf("su 'unclosed", "''", "'/hukori-test-missing/root executable' --mount-master")) {
            val manager = requireNotNull(HukoriFileWorkers.create { command })
            val launcher = field(manager, "launcher") as FileManager.Launcher
            try {
                val error = assertThrows(FileStartupException::class.java) { launcher.start() }
                assertEquals(FileStartupException.Stage.ROOT_LAUNCH, error.stage)
                assertNotNull(error.cause)
                assertTrue(workerDirectory.listFiles()!!.isEmpty())
            } finally {
                manager.close(); assertTrue(manager.awaitClosed(1000))
            }
        }
    }
}
