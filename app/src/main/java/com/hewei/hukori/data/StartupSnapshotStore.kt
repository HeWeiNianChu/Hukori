package com.hewei.hukori.data

import android.content.Context
import android.util.AtomicFile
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
import com.hewei.hukori.model.isCommand
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class CachedHomePage(
    val signature: String,
    val total: Long,
    val rules: List<RuleDefinition>,
    val counts: Map<String, Long>,
)

internal data class StartupSnapshot(
    val appearance: AppearancePreferences,
    val directLayout: ListPreferences,
    val autoLayout: ListPreferences,
    val collections: List<CommandCollection>,
    val directHome: CachedHomePage?,
)

/**
 * Compact binary snapshot in Device Protected Storage for instant Frame-1 rendering.
 * Avoids JSON/Protobuf classloading and SharedPreferences XML wait during cold start.
 */
internal object StartupSnapshotStore {
    private const val MAGIC = 0x484B5331 // "HKS1"
    private const val VERSION = 1
    private const val FILE_NAME = "hukori-startup-snapshot.bin"
    private const val MAX_COLLECTIONS = 256
    private const val MAX_HOME_CARDS = 64

    private val ioLock = Any()
    private val preloadStarted = AtomicBoolean(false)
    private val preloadDone = CountDownLatch(1)
    private val preloaded = AtomicReference<StartupSnapshot?>(null)

    private fun snapshotFile(context: Context): File =
        File(context.createDeviceProtectedStorageContext().filesDir, FILE_NAME)

    fun preloadAsync(context: Context) {
        if (!preloadStarted.compareAndSet(false, true)) return
        val appContext = context.applicationContext ?: context
        Thread({
            try {
                preloaded.set(read(appContext))
            } catch (_: Throwable) {
                preloaded.set(null)
            } finally {
                preloadDone.countDown()
            }
        }, "hukori-preload").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
        }.start()
    }

    /** Returns preloaded snapshot if already ready (or finishes within a tiny non-blocking window). */
    fun peekPreloaded(timeoutMs: Long = 8L): StartupSnapshot? {
        if (!preloadStarted.get()) return null
        if (preloadDone.count > 0L) {
            runCatching { preloadDone.await(timeoutMs, TimeUnit.MILLISECONDS) }
        }
        return if (preloadDone.count == 0L) preloaded.get() else null
    }

    fun read(context: Context): StartupSnapshot? = synchronized(ioLock) {
        val file = snapshotFile(context)
        if (!file.isFile) return null
        return runCatching {
            DataInputStream(BufferedInputStream(AtomicFile(file).openRead(), 8192)).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != VERSION) return null
                val appearance = readAppearance(input)
                val directLayout = readListPrefs(input)
                val autoLayout = readListPrefs(input)
                val collectionCount = input.readInt().coerceIn(0, MAX_COLLECTIONS)
                val collections = ArrayList<CommandCollection>(collectionCount)
                repeat(collectionCount) {
                    collections.add(
                        CommandCollection(
                            id = input.readUTF(),
                            name = input.readUTF(),
                            command = input.readBoolean(),
                            description = input.readUTF(),
                            icon = input.readUTF(),
                            color = input.readUTF(),
                            order = input.readLong(),
                        ),
                    )
                }
                val directHome = if (input.readBoolean()) {
                    val signature = input.readUTF()
                    val total = input.readLong()
                    val ruleCount = input.readInt().coerceIn(0, MAX_HOME_CARDS)
                    val rules = ArrayList<RuleDefinition>(ruleCount)
                    repeat(ruleCount) {
                        val id = input.readUTF()
                        val name = input.readUTF()
                        val description = input.readUTF()
                        val icon = input.readUTF()
                        val color = input.readUTF()
                        val group = input.readUTF()
                        val pinned = input.readBoolean()
                        val order = input.readLong()
                        val createdAt = input.readLong()
                        val updatedAt = input.readLong()
                        val enabled = input.readBoolean()
                        val command = input.readBoolean()
                        val method = input.readUTF()
                        rules.add(
                            RuleDefinition(
                                id = id,
                                name = name,
                                description = description,
                                icon = icon,
                                color = color,
                                group = group,
                                pinned = pinned,
                                order = order,
                                createdAt = createdAt,
                                updatedAt = updatedAt,
                                enabled = enabled,
                                hook = if (command) null else HookSpec(methodName = method),
                                actions = emptyList(),
                            ),
                        )
                    }
                    val countEntries = input.readInt().coerceIn(0, MAX_COLLECTIONS)
                    val counts = LinkedHashMap<String, Long>(countEntries)
                    repeat(countEntries) {
                        counts[input.readUTF()] = input.readLong()
                    }
                    CachedHomePage(signature, total, rules, counts)
                } else null
                StartupSnapshot(appearance, directLayout, autoLayout, collections, directHome)
            }
        }.getOrNull()
    }

    fun write(context: Context, snapshot: StartupSnapshot) = synchronized(ioLock) {
        val file = snapshotFile(context)
        file.parentFile?.mkdirs()
        val atomic = AtomicFile(file)
        val raw = atomic.startWrite()
        try {
            val out = DataOutputStream(BufferedOutputStream(raw, 8192))
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            writeAppearance(out, snapshot.appearance)
            writeListPrefs(out, snapshot.directLayout)
            writeListPrefs(out, snapshot.autoLayout)
            val cols = snapshot.collections.take(MAX_COLLECTIONS)
            out.writeInt(cols.size)
            for (c in cols) {
                out.writeUTF(c.id)
                out.writeUTF(c.name)
                out.writeBoolean(c.command)
                out.writeUTF(c.description)
                out.writeUTF(c.icon)
                out.writeUTF(c.color)
                out.writeLong(c.order)
            }
            val home = snapshot.directHome
            if (home == null) {
                out.writeBoolean(false)
            } else {
                out.writeBoolean(true)
                out.writeUTF(home.signature)
                out.writeLong(home.total)
                val cards = home.rules.take(MAX_HOME_CARDS)
                out.writeInt(cards.size)
                for (r in cards) {
                    out.writeUTF(r.id)
                    out.writeUTF(r.name)
                    out.writeUTF(r.description.take(512))
                    out.writeUTF(r.icon)
                    out.writeUTF(r.color)
                    out.writeUTF(r.group)
                    out.writeBoolean(r.pinned)
                    out.writeLong(r.order)
                    out.writeLong(r.createdAt)
                    out.writeLong(r.updatedAt)
                    out.writeBoolean(r.enabled)
                    out.writeBoolean(r.isCommand)
                    out.writeUTF(r.hook?.methodName.orEmpty())
                }
                val counts = home.counts.entries.take(MAX_COLLECTIONS)
                out.writeInt(counts.size)
                for ((k, v) in counts) {
                    out.writeUTF(k)
                    out.writeLong(v)
                }
            }
            out.flush()
            atomic.finishWrite(raw)
        } catch (_: Throwable) {
            atomic.failWrite(raw)
        }
    }

    fun clear(context: Context) = synchronized(ioLock) {
        preloaded.set(null)
        runCatching { AtomicFile(snapshotFile(context)).delete() }
    }

    private fun DataOutputStream.writeNullableInt(value: Int?) {
        if (value == null) writeBoolean(false) else { writeBoolean(true); writeInt(value) }
    }

    private fun DataInputStream.readNullableInt(): Int? = if (readBoolean()) readInt() else null

    private fun <T : Enum<T>> readEnum(values: Array<T>, ordinal: Int, fallback: T): T =
        values.getOrElse(ordinal) { fallback }

    private fun writeAppearance(out: DataOutputStream, a: AppearancePreferences) {
        out.writeInt(a.uiAppearance.ordinal)
        out.writeBoolean(a.glassEffectsEnabled)
        out.writeInt(a.menuAppearance.ordinal)
        out.writeInt(a.bottomBarAppearance.ordinal)
        out.writeInt(a.pagerGesture.ordinal)
        out.writeUTF(a.themeMode)
        out.writeBoolean(a.pureBlack)
        out.writeUTF(a.accentColorHex)
        out.writeInt(a.paletteStyle.ordinal)
        out.writeInt(a.colorSpec.ordinal)
        out.writeBoolean(a.blurEnabled)
        out.writeInt(a.topBarBlurStyle.ordinal)
        out.writeBoolean(a.predictiveBack)
        out.writeBoolean(a.swipeBack)
        out.writeInt(a.scalePercent)
        out.writeInt(a.lastFloatingStyle.ordinal)
        out.writeBoolean(a.navigationRailExpanded)
        val b = a.bottomBar
        out.writeInt(b.style.ordinal)
        out.writeInt(b.labels.ordinal)
        out.writeInt(b.blurRadius)
        out.writeInt(b.lensRadius)
        out.writeInt(b.opacity)
        out.writeNullableInt(b.refractionAmount)
        out.writeNullableInt(b.glass.blurRadiusDp)
        out.writeNullableInt(b.glass.edgeWidthPercent)
        out.writeNullableInt(b.glass.refractionPercent)
        out.writeNullableInt(b.glass.tintPercent)
        val ios = b.iosGlass
        if (ios == null) {
            out.writeBoolean(false)
        } else {
            out.writeBoolean(true)
            out.writeInt(ios.blurRadiusDp)
            out.writeInt(ios.lensRadiusDp)
            out.writeInt(ios.refractionDp)
            out.writeInt(ios.opacityPercent)
        }
        out.writeInt(b.width.ordinal)
        out.writeInt(b.widthPercent)
    }

    private fun readAppearance(input: DataInputStream): AppearancePreferences {
        val uiAppearance = readEnum(UiAppearance.entries.toTypedArray(), input.readInt(), UiAppearance.GLASS)
        val glassEffectsEnabled = input.readBoolean()
        val menuAppearance = readEnum(AppearanceOverride.entries.toTypedArray(), input.readInt(), AppearanceOverride.FOLLOW)
        val bottomBarAppearance = readEnum(AppearanceOverride.entries.toTypedArray(), input.readInt(), AppearanceOverride.FOLLOW)
        val pagerGesture = readEnum(MainPagerGesture.entries.toTypedArray(), input.readInt(), MainPagerGesture.CROSS_AXIS)
        val themeMode = input.readUTF()
        val pureBlack = input.readBoolean()
        val accentColorHex = input.readUTF()
        val paletteStyle = readEnum(PaletteStyle.entries.toTypedArray(), input.readInt(), PaletteStyle.TONAL_SPOT)
        val colorSpec = readEnum(ColorSpecification.entries.toTypedArray(), input.readInt(), ColorSpecification.SPEC_2025)
        val blurEnabled = input.readBoolean()
        val topBarBlurStyle = readEnum(TopBarBlurStyle.entries.toTypedArray(), input.readInt(), TopBarBlurStyle.GAUSSIAN)
        val predictiveBack = input.readBoolean()
        val swipeBack = input.readBoolean()
        val scalePercent = input.readInt()
        val lastFloatingStyle = readEnum(BottomBarStyle.entries.toTypedArray(), input.readInt(), BottomBarStyle.LIQUID)
        val navigationRailExpanded = input.readBoolean()
        val barStyle = readEnum(BottomBarStyle.entries.toTypedArray(), input.readInt(), BottomBarStyle.LIQUID)
        val barLabels = readEnum(BottomBarLabels.entries.toTypedArray(), input.readInt(), BottomBarLabels.ALL)
        val blurRadius = input.readInt()
        val lensRadius = input.readInt()
        val opacity = input.readInt()
        val refractionAmount = input.readNullableInt()
        val glass = GlassPreferences(
            blurRadiusDp = input.readNullableInt(),
            edgeWidthPercent = input.readNullableInt(),
            refractionPercent = input.readNullableInt(),
            tintPercent = input.readNullableInt(),
        )
        val iosGlass = if (input.readBoolean()) {
            IosGlassPreferences(
                blurRadiusDp = input.readInt(),
                lensRadiusDp = input.readInt(),
                refractionDp = input.readInt(),
                opacityPercent = input.readInt(),
            )
        } else null
        val width = readEnum(BottomBarWidth.entries.toTypedArray(), input.readInt(), BottomBarWidth.IOS)
        val widthPercent = input.readInt()
        return AppearancePreferences(
            uiAppearance = uiAppearance,
            glassEffectsEnabled = glassEffectsEnabled,
            menuAppearance = menuAppearance,
            bottomBarAppearance = bottomBarAppearance,
            pagerGesture = pagerGesture,
            themeMode = themeMode,
            pureBlack = pureBlack,
            accentColorHex = accentColorHex,
            paletteStyle = paletteStyle,
            colorSpec = colorSpec,
            blurEnabled = blurEnabled,
            topBarBlurStyle = topBarBlurStyle,
            predictiveBack = predictiveBack,
            swipeBack = swipeBack,
            scalePercent = scalePercent,
            bottomBar = BottomBarPreferences(
                style = barStyle,
                labels = barLabels,
                blurRadius = blurRadius,
                lensRadius = lensRadius,
                opacity = opacity,
                refractionAmount = refractionAmount,
                glass = glass,
                iosGlass = iosGlass,
                width = width,
                widthPercent = widthPercent,
            ),
            lastFloatingStyle = lastFloatingStyle,
            navigationRailExpanded = navigationRailExpanded,
        ).normalized()
    }

    private fun writeListPrefs(out: DataOutputStream, p: ListPreferences) {
        out.writeInt(p.columns)
        out.writeUTF(p.sort)
        out.writeUTF(p.group)
        out.writeBoolean(p.flattened)
        out.writeBoolean(p.reverse)
        out.writeBoolean(p.enabledOnly)
        out.writeInt(p.libraryVersion)
    }

    private fun readListPrefs(input: DataInputStream): ListPreferences = ListPreferences(
        columns = input.readInt(),
        sort = input.readUTF(),
        group = input.readUTF(),
        flattened = input.readBoolean(),
        reverse = input.readBoolean(),
        enabledOnly = input.readBoolean(),
        libraryVersion = input.readInt(),
    )

    fun homeSignature(prefs: ListPreferences, command: Boolean): String {
        val sort = when (prefs.sort.uppercase()) {
            "NAME" -> "NAME"
            "UPDATED" -> "UPDATED"
            "ENABLED" -> if (command) "CREATED" else "ENABLED"
            else -> "CREATED"
        }
        return "$sort|${prefs.reverse}|${!command && prefs.enabledOnly}|${prefs.group}"
    }
}
