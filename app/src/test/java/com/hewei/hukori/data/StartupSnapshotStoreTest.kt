package com.hewei.hukori.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import com.hewei.hukori.model.AppearanceOverride
import com.hewei.hukori.model.AppearancePreferences
import com.hewei.hukori.model.BottomBarLabels
import com.hewei.hukori.model.BottomBarPreferences
import com.hewei.hukori.model.BottomBarStyle
import com.hewei.hukori.model.BottomBarWidth
import com.hewei.hukori.model.ColorSpecification
import com.hewei.hukori.model.CommandCollection
import com.hewei.hukori.model.GlassPreferences
import com.hewei.hukori.model.HookSpec
import com.hewei.hukori.model.IosGlassPreferences
import com.hewei.hukori.model.ListPreferences
import com.hewei.hukori.model.MainPagerGesture
import com.hewei.hukori.model.PaletteStyle
import com.hewei.hukori.model.RuleDefinition
import com.hewei.hukori.model.TopBarBlurStyle
import com.hewei.hukori.model.UiAppearance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class StartupSnapshotStoreTest {
    private class DeviceProtectedOnlyContext(private val deRoot: File) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val credentialReads = AtomicInteger()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File {
            credentialReads.incrementAndGet()
            error("CE filesDir must not be accessed by StartupSnapshotStore")
        }
        override fun getCacheDir(): File {
            credentialReads.incrementAndGet()
            error("CE cacheDir must not be accessed by StartupSnapshotStore")
        }
        override fun createDeviceProtectedStorageContext(): Context = object : ContextWrapper(baseContext) {
            override fun getFilesDir(): File = File(deRoot, "files").apply { mkdirs() }
        }
    }

    @Test
    fun roundTripPreservesPreferencesCollectionsAndHomeCardsUsingDeStorageOnly() {
        val root = Files.createTempDirectory("hukori-snap-test-").toFile()
        val ctx = DeviceProtectedOnlyContext(root)
        val appearance = AppearancePreferences(
            uiAppearance = UiAppearance.GLASS,
            glassEffectsEnabled = false,
            menuAppearance = AppearanceOverride.ORDINARY,
            bottomBarAppearance = AppearanceOverride.GLASS,
            pagerGesture = MainPagerGesture.NATIVE,
            themeMode = "DARK",
            pureBlack = true,
            accentColorHex = "#3366FF",
            paletteStyle = PaletteStyle.EXPRESSIVE,
            colorSpec = ColorSpecification.SPEC_2025,
            blurEnabled = false,
            topBarBlurStyle = TopBarBlurStyle.PROGRESSIVE,
            predictiveBack = false,
            swipeBack = false,
            scalePercent = 105,
            bottomBar = BottomBarPreferences(
                style = BottomBarStyle.IOS_LIQUID,
                labels = BottomBarLabels.SELECTED,
                blurRadius = 18,
                lensRadius = 24,
                opacity = 82,
                refractionAmount = 14,
                glass = GlassPreferences(blurRadiusDp = 12, edgeWidthPercent = 40, refractionPercent = 55, tintPercent = 20),
                iosGlass = IosGlassPreferences(blurRadiusDp = 10, lensRadiusDp = 22, refractionDp = 16, opacityPercent = 78),
                width = BottomBarWidth.CUSTOM,
                widthPercent = 88,
            ),
            lastFloatingStyle = BottomBarStyle.IOS_LIQUID,
            navigationRailExpanded = false,
        ).normalized()
        val directLayout = ListPreferences(columns = 2, sort = "UPDATED", group = "常用", reverse = true)
        val autoLayout = ListPreferences(columns = 1, sort = "ENABLED", group = "全部", enabledOnly = true)
        val collections = listOf(
            CommandCollection(id = "c1", name = "常用", command = true, description = "快捷操作", icon = "folder", color = "teal", order = 1L),
            CommandCollection(id = "c2", name = "夜间", command = false, description = "", icon = "moon", color = "purple", order = 2L),
        )
        val home = CachedHomePage(
            signature = StartupSnapshotStore.homeSignature(directLayout, true),
            total = 2L,
            rules = listOf(
                RuleDefinition(
                    id = "r1",
                    name = "一键清理",
                    description = "清理后台",
                    icon = "material:Bolt",
                    color = "blue",
                    group = "常用",
                    pinned = true,
                    order = 10L,
                    createdAt = 1000L,
                    updatedAt = 2000L,
                    enabled = true,
                    hook = null,
                    actions = emptyList(),
                ),
                RuleDefinition(
                    id = "r2",
                    name = "锁屏静音",
                    description = "自动静音",
                    icon = "tabler:volume-off",
                    color = "orange",
                    group = "",
                    pinned = false,
                    order = 20L,
                    createdAt = 3000L,
                    updatedAt = 4000L,
                    enabled = false,
                    hook = HookSpec(methodName = "screenOff"),
                    actions = emptyList(),
                ),
            ),
            counts = mapOf("常用" to 5L),
        )
        val original = StartupSnapshot(appearance, directLayout, autoLayout, collections, home)

        StartupSnapshotStore.write(ctx, original)
        val restored = StartupSnapshotStore.read(ctx)
        assertNotNull(restored)
        assertEquals(original, restored)
        assertEquals(0, ctx.credentialReads.get())

        StartupSnapshotStore.clear(ctx)
        assertNull(StartupSnapshotStore.read(ctx))
        assertEquals(0, ctx.credentialReads.get())
    }

    @Test
    fun corruptSnapshotReturnsNullSafely() {
        val root = Files.createTempDirectory("hukori-snap-corrupt-").toFile()
        val ctx = DeviceProtectedOnlyContext(root)
        val file = File(File(root, "files").apply { mkdirs() }, "hukori-startup-snapshot.bin")
        file.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05))
        assertNull(StartupSnapshotStore.read(ctx))
        assertEquals(0, ctx.credentialReads.get())
    }
}
