package com.hewei.hukori.ipc

import android.os.Bundle
import com.hewei.hukori.model.ApplicationSetCapabilities
import com.hewei.hukori.model.ApplicationProfileKey
import com.hewei.hukori.model.InstalledApplication

/** Only public list fields cross Binder. Each page fits in a small fraction of a transaction. */
object ApplicationDirectoryWire {
    const val PAGE_SIZE = 64
    const val MAX_QUERY = 256
    const val FIRST = -1L
    const val SCOPE_CHANGED = -1L
    const val MAX_PROFILES = 16
    enum class ComponentKind(val code: Int) { ACTIVITY(1), SERVICE(2), PROCESS(3) }
    const val ICON_SIZE = 96
    const val MAX_ICON_BYTES = 48 * 1024
    const val MAX_COMPONENT_ROWS = 8192
    const val MAX_COMPONENT_LENGTH = 512
    const val MAX_COMPONENT_CHARS = 256 * 1024

    private const val SYSTEM = 1
    private const val MODULE = 2

    data class Profile(val userId: Int, val key: ApplicationProfileKey) {
        val serial: Long get() = key.serial
    }
    data class Scope(val owner: Profile, val profiles: List<Profile>)
    data class Page(val profile: Profile, val revision: Long, val offset: Int, val total: Int,
        val modulesReady: Boolean, val applications: List<InstalledApplication>)

    fun profiles(owner: Profile, profiles: List<Profile>) = Bundle().apply {
        putLong("owner", owner.serial)
        putString("directory", owner.key.directory)
        putIntArray("users", profiles.map { it.userId }.toIntArray())
        putLongArray("serials", profiles.map { it.serial }.toLongArray())
    }

    fun decodeProfiles(bundle: Bundle): Scope {
        val users = requireNotNull(bundle.getIntArray("users"))
        val serials = requireNotNull(bundle.getLongArray("serials"))
        require(users.size in 1..MAX_PROFILES && serials.size == users.size)
        require(users.all { it >= 0 } && users.distinct().size == users.size)
        require(serials.all { it >= 0 } && serials.distinct().size == serials.size)
        val profiles = users.indices.map { Profile(users[it], ApplicationProfileKey(requireNotNull(bundle.getString("directory")), serials[it])) }
        return Scope(profiles.single { it.serial == bundle.getLong("owner", FIRST) }, profiles)
    }

    fun page(profile: Profile, revision: Long, offset: Int, rows: List<InstalledApplication>, modulesReady: Boolean): Bundle =
        page(profile, revision, offset, rows.size, modulesReady, rows::get)

    fun page(profile: Profile, revision: Long, offset: Int, total: Int, modulesReady: Boolean, row: (Int) -> InstalledApplication): Bundle {
        require(revision >= 0 && total in 0..ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS && offset in 0..total)
        val slice = (offset until minOf(total, offset + PAGE_SIZE)).map(row)
        require(slice.all { it.userId == profile.userId && it.label.length <= 512 &&
            it.packageName.length in 1..ApplicationSetCapabilities.MAX_PACKAGE_NAME_LENGTH })
        return Bundle().apply {
            putInt("user", profile.userId)
            putLong("serial", profile.serial)
            putString("directory", profile.key.directory)
            putLong("revision", revision)
            putInt("offset", offset)
            putInt("total", total)
            putBoolean("modules", modulesReady)
            putStringArray("packages", slice.map { it.packageName }.toTypedArray())
            putStringArray("labels", slice.map { it.label }.toTypedArray())
            putIntArray("flags", slice.map { (if (it.isSystem) SYSTEM else 0) or (if (it.isXposedModule) MODULE else 0) }.toIntArray())
        }
    }

    fun componentPage(revision: Long, offset: Int, names: List<String>) = Bundle().apply {
        require(offset in 0..names.size && names.size <= MAX_COMPONENT_ROWS)
        putLong("revision", revision)
        putInt("offset", offset)
        putInt("total", names.size)
        putStringArray("names", names.subList(offset, minOf(names.size, offset + PAGE_SIZE)).toTypedArray())
    }

    fun appendComponents(bundle: Bundle, revision: Long, target: MutableList<String>): Int {
        val total = bundle.getInt("total", -1)
        require(total in 0..MAX_COMPONENT_ROWS && target.size <= total && bundle.getInt("offset", -1) == target.size)
        require(bundle.getLong("revision", FIRST) == revision)
        val page = requireNotNull(bundle.getStringArray("names"))
        require(page.size == minOf(PAGE_SIZE, total - target.size) && page.all { it.length in 1..MAX_COMPONENT_LENGTH })
        target.addAll(page)
        return total
    }

    fun decodePage(bundle: Bundle, expected: Profile, revision: Long, offset: Int): Page {
        require(bundle.getInt("user", -1) == expected.userId && bundle.getLong("serial", FIRST) == expected.serial)
        require(bundle.getString("directory") == expected.key.directory)
        val actualRevision = bundle.getLong("revision", FIRST)
        require(actualRevision >= 0 && (revision == FIRST || revision == actualRevision))
        val total = bundle.getInt("total", -1)
        require(total in 0..ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS && offset in 0..total && bundle.getInt("offset", -1) == offset)
        val packages = requireNotNull(bundle.getStringArray("packages"))
        val labels = requireNotNull(bundle.getStringArray("labels"))
        val flags = requireNotNull(bundle.getIntArray("flags"))
        require(packages.size == minOf(PAGE_SIZE, total - offset) && labels.size == packages.size && flags.size == packages.size)
        val rows = packages.indices.map { index ->
            val pkg = packages[index]
            require(pkg.isNotBlank() && pkg.length <= ApplicationSetCapabilities.MAX_PACKAGE_NAME_LENGTH && labels[index].length <= 512)
            require(flags[index] and (SYSTEM or MODULE).inv() == 0)
            InstalledApplication(pkg, labels[index], flags[index] and SYSTEM != 0, flags[index] and MODULE != 0, expected.userId, profile = expected.key)
        }
        return Page(expected, actualRevision, offset, total, bundle.getBoolean("modules"), rows)
    }
}
