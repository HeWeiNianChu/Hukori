package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class ApplicationProfileDirectoryTest {
    private val primary = ApplicationProfileKey("a".repeat(32), 0)
    private val work = ApplicationProfileKey(primary.directory, 110)
    private val users = mapOf(primary to 0, work to 10)
    private val pkg = "example.shared"
    private val settings = ApplicationSetsSettings(listOf(ApplicationSet("work", "Mixed", listOf(pkg, work.qualify(pkg), work.qualify("gone.app")))))
    private fun rows(user: Int) = InstalledApplicationCatalog.Snapshot(listOf(InstalledApplicationCatalog.Entry(
        InstalledApplication(pkg, "App $user", false, userId = user), "app $user")), ready = true, modulesReady = true)

    @Test fun mixedMembersKeepOrderAndUninstalledRowsAndDoNotAliasOtherDevices() {
        val reads = mutableListOf<Int>()
        val view = ApplicationSetReadView(settings.validate(), primary, users, { id, _ -> reads.add(id); rows(id) }, {})
        val roundTrip = Wire.json.decodeFromString<ApplicationSetsSettings>(Wire.json.encodeToString(settings))
        assertEquals(settings, roundTrip.validate())
        val result = view.members("work")
        assertEquals(listOf(0, 10, 10), result.map { it.userId })
        assertEquals(listOf(true, true, false), result.map { it.isInstalled })
        assertEquals(listOf(0, 10), reads)
        assertTrue(view.contains(work.qualify("all"), work.qualify(pkg)))
        assertFalse(view.contains("all", work.qualify(pkg)))
        assertEquals(2, view.expand(listOf(primary.qualify(pkg),work.qualify(pkg),pkg), emptyList(), 2).size)
        for (unavailable in listOf(work.copy(serial = 111), work.copy(directory = "b".repeat(32)))) {
            assertThrows(CapabilityUnavailable::class.java) { view.expand(listOf(pkg, unavailable.qualify(pkg)), emptyList(), 2) }
        }
        assertThrows(IllegalArgumentException::class.java) { view.expand(emptyList(),listOf("work"),2) }
    }

    @Test fun localAliasesMutateOnlyTheChosenInstance() {
        val added = ApplicationSetCapabilities.add(settings, "work", listOf(primary.qualify(pkg)), primary)
        assertEquals(settings, added)
        val removed = ApplicationSetCapabilities.remove(added, "work", setOf(primary.qualify(pkg)), primary)
        assertEquals(listOf(work.qualify(pkg), work.qualify("gone.app")), removed.find("work")?.packages)
        val explicit = ApplicationSetCapabilities.add(removed, "work", listOf(primary.qualify(pkg)), primary)
        val viaLegacy = ApplicationSetCapabilities.remove(explicit, "work", setOf(pkg), primary)
        assertEquals(removed.find("work")?.packages, viaLegacy.find("work")?.packages)
    }

    @Test fun qualifiedAndIndirectTargetsBothRequireTheDirectoryProtocol() {
        fun required(packages: String, set: String): Int {
            val node = ScriptNode(provider = ApplicationActions.FORCE_STOP, configuration = mapOf(
                "packages" to kotlinx.serialization.json.JsonPrimitive(packages),
                "applicationSetIds" to kotlinx.serialization.json.JsonPrimitive(set),
            ))
            return TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook = null, actions = listOf(node))), settings.scopedIds) {
                error("Unexpected component")
            }
        }
        val version = ApplicationSetCapabilities.PROFILE_RUNTIME_VERSION
        assertEquals(version, required(work.qualify(pkg), ""))
        assertEquals(version, required("", "work"))
        assertEquals(version, required("", work.qualify(ApplicationSetCapabilities.ALL)))
        assertTrue(required(pkg, "") < version)
    }

    @Test fun pickerRemovesBothLocalSpellingsAndPreservesOtherProfilesAndOrder() {
        val original = listOf("other.app", pkg, work.qualify(pkg), primary.qualify(pkg))
        assertEquals(listOf("other.app", work.qualify(pkg)), primary.toggleMember(pkg, primary, original, false).toList())
        assertEquals(listOf("other.app", pkg, work.qualify(pkg)), primary.toggleMember(pkg, primary, original, true).toList())
        assertEquals(listOf("other.app", pkg, primary.qualify(pkg)), work.toggleMember(pkg, primary, original, false).toList())
        assertEquals(listOf("all"), work.toggleMember("all", primary, listOf("all",work.qualify("all")), false).toList())
    }

    @Test fun scopedAndLegacyEventsMatchOnlyTheChosenUser() {
        val foreignSet = work.qualify("all")
        val index = ApplicationSetTargetIndex(0,settings).withProfiles(users.entries.associate { it.value to it.key },
            mapOf(foreignSet to setOf(pkg)), mapOf(foreignSet to { true }))
        fun matches(target: String, eventUser: Int, set: Boolean = false) = index.matches(if (set) ApplicationTargetSelection(emptySet(), setOf(target))
            else ApplicationTargetSelection(setOf(target), emptySet()), eventUser, listOf(pkg))
        assertTrue(matches(work.qualify(pkg), 10)); assertFalse(matches(work.qualify(pkg), 0))
        assertTrue(matches(pkg, 0)); assertFalse(matches(pkg, 10))
        assertTrue(matches(foreignSet, 10, true)); assertFalse(matches(foreignSet, 0, true))
        assertTrue(matches("work", 0, true)); assertTrue(matches("work", 10, true))
        assertFalse(index.matches(ApplicationTargetSelection(emptySet(), emptySet()), 10, listOf(pkg)))
    }
    @Test fun knownProfileTokensKeepCanonicalParserValidation() {
        val view = ApplicationSetReadView(settings, primary, users, { user, _ -> rows(user) }, {})
        val valid = listOf(pkg, primary.qualify(pkg), work.qualify(pkg), primary.qualify("android"))
        for (value in valid) {
            val original = requireNotNull(ApplicationReference.application(value))
            assertEquals(listOf(original.copy(profile = original.profile ?: primary)),
                view.expand(listOf(value), emptyList(), 1))
        }
        val invalid = listOf("", "not-a.package", ".bad", "bad.", "a..b", "android@",
            "$pkg@${primary.directory}:00", "$pkg@${primary.directory}:-1",
            "$pkg@${primary.directory.uppercase()}:0", "$pkg@${primary.encoded}@extra",
            "a".repeat(ApplicationSetCapabilities.MAX_PACKAGE_NAME_LENGTH) + ".b@${primary.encoded}")
        for (value in invalid) {
            assertNull(value, ApplicationReference.application(value))
            assertThrows(value, IllegalArgumentException::class.java) {
                view.expand(listOf(value), emptyList(), 1)
            }
        }
        val otherDevice = primary.copy(directory = "d".repeat(32))
        assertThrows(CapabilityUnavailable::class.java) {
            view.expand(listOf(otherDevice.qualify(pkg)), emptyList(), 1)
        }
    }

    @Test fun reusedProfileTokenStillChecksCancellationAndCurrentViewScope() {
        var cancelled = false
        val view = ApplicationSetReadView(settings, primary, users, { user, _ -> rows(user) }, {
            check(!cancelled) { "cancelled fixture" }
        })
        view.expand(listOf(work.qualify(pkg)), emptyList(), 1)
        cancelled = true
        assertThrows(IllegalStateException::class.java) { view.expand(listOf(work.qualify(pkg)), emptyList(), 1) }
        val next = ApplicationSetReadView(settings, primary, mapOf(primary to 0), { user, _ -> rows(user) }, {})
        assertThrows(CapabilityUnavailable::class.java) { next.expand(listOf(work.qualify(pkg)), emptyList(), 1) }
    }

    @Test fun repeatedSetExpansionKeepsFirstOrderAndChecksCancellationWithoutRescanningMembers() {
        val members = listOf(pkg, work.qualify(pkg), work.qualify("gone.app"))
        var reads = 0
        val recordedMembers = object : AbstractList<String>() {
            override val size: Int get() = members.size
            override fun get(index: Int): String = members[index].also { reads++ }
        }
        val captured = ApplicationSetsSettings(listOf(ApplicationSet("work", "Mixed", recordedMembers)))
        val view = ApplicationSetReadView(captured, primary, users, { user, _ -> rows(user) }, {})
        val expected = listOf(ApplicationReference(pkg, primary), ApplicationReference(pkg, work),
            ApplicationReference("gone.app", work))
        assertEquals(expected, view.expand(emptyList(), listOf("work", "work"), 3))
        assertEquals("Each captured member should be parsed only once per set", members.size, reads)
        assertEquals(setOf(primary, work), view.participating)
        assertThrows(IllegalArgumentException::class.java) {
            view.expand(emptyList(), List(ApplicationSetCapabilities.MAX_ACTION_SET_IDS + 1) { "work" }, 3)
        }
        assertThrows(IllegalArgumentException::class.java) {
            view.expand(emptyList(), listOf("work", "work"), 2)
        }
        var checks = 0
        val cancelAtDuplicate = ApplicationSetReadView(captured, primary, users, { user, _ -> rows(user) }, {
            check(++checks <= members.size) { "cancelled after first set" }
        })
        assertThrows(IllegalStateException::class.java) {
            cancelAtDuplicate.expand(emptyList(), listOf("work", "work"), 3)
        }
    }

    @Test fun fastPackageValidationMatchesCanonicalRules() {
        val valid = listOf("android", "a.b", "com.hewei.hukori", "_a._0.B_9", "a." + "b".repeat(253))
        for (value in valid) {
            assertTrue(value, ApplicationActions.validPackage(value))
        }
        val invalid = listOf("", "a", "android.", ".android", "a..b", "a.1b", "1a.b", "not-a.pkg",
            "com.中文.app", "a." + "b".repeat(254), "com.example.app@0")
        for (value in invalid) {
            assertFalse(value, ApplicationActions.validPackage(value))
        }
    }

}
