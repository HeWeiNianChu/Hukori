package com.hewei.hukori.network

import com.hewei.hukori.model.*
import org.junit.*
import org.junit.Assert.*
import java.nio.file.*
import java.util.UUID
import java.util.concurrent.CancellationException

class HukoriDirectoryPublisherTest {
    private lateinit var directory: Path
    private fun publisher(
        save: (HukoriStorageLease) -> Unit,
        link: (Path, Path) -> Unit = { target, source -> Files.createLink(target, source); Unit },
    ) = HukoriDirectoryPublisher(save, hukoriHostFileChannels, link)
    @Before fun setup() { directory = Files.createTempDirectory("hukori-publication") }
    @After fun cleanup() { directory.toFile().deleteRecursively() }
    private fun lease(collision: HukoriDownloadCollision = HukoriDownloadCollision.RENAME): HukoriStorageLease {
        val stage = directory.resolve(".hukori-${UUID.randomUUID()}.part").toFile().apply { writeText("verified-data") }
        return HukoriStorageLease(UUID.randomUUID().toString(), "token", "digest", HukoriDownloadDestination(fileName = "result.txt", collision = collision),
            stage.path, HukoriDirectoryPublisher.key(stage)!!, size = stage.length(), phase = HukoriPublicationPhase.READY)
    }
    @Test fun missingStageBeforePublicationCanRetireWithoutTouchingOtherFiles() {
        val original = lease()
        val unrelated = directory.resolve("result.txt").toFile().apply { writeText("other owner") }
        Files.delete(Path.of(original.stage))
        for (phase in listOf(HukoriPublicationPhase.STAGING, HukoriPublicationPhase.READY)) {
            val abandoned = original.copy(phase = phase)
            assertNull(HukoriDirectoryPublisher.stageForAbort(abandoned))
            assertNull(HukoriDirectoryPublisher.stageForAbort(abandoned))
        }
        assertEquals("other owner", unrelated.readText())
    }
    @Test fun missingStageDirectoryCanRetireWithoutSearchingForAMovedInode() {
        val original = lease()
        val cache = Files.createDirectory(directory.resolve("cache"))
        val stage = cache.resolve("owned.part")
        Files.move(Path.of(original.stage), stage)
        val lost = original.copy(stage = stage.toString())
        val retained = directory.resolve("moved-cache")
        Files.move(cache, retained)
        assertNull(HukoriDirectoryPublisher.stageForAbort(lost))
        assertEquals(original.fileKey, HukoriDirectoryPublisher.key(retained.resolve("owned.part").toFile()))
        assertEquals("verified-data", Files.readString(retained.resolve("owned.part")))
    }
    @Test fun unreadableStageParentIsNotTreatedAsMissing() {
        val original = lease()
        val parent = Files.createDirectory(directory.resolve("private"))
        val stage = parent.resolve("owned.part")
        Files.move(Path.of(original.stage), stage)
        val guarded = original.copy(stage = stage.toString())
        val permissions = Files.getPosixFilePermissions(parent)
        try {
            Files.setPosixFilePermissions(parent, emptySet())
            assertThrows(AccessDeniedException::class.java) { HukoriDirectoryPublisher.stageForAbort(guarded) }
        } finally { Files.setPosixFilePermissions(parent, permissions) }
        assertEquals(original.fileKey, HukoriDirectoryPublisher.key(stage.toFile()))
        assertEquals("verified-data", Files.readString(stage))
    }
    @Test fun missingStageAfterPublicationIntentStillRetainsItsOwnershipEvidence() {
        val original = lease()
        Files.delete(Path.of(original.stage))
        val candidates = HukoriPublicationPhase.entries.filter { it !in setOf(HukoriPublicationPhase.STAGING, HukoriPublicationPhase.READY) }
            .map { original.copy(phase = it) } + listOf(
                original.copy(published = true), original.copy(fileKey = ""),
                original.copy(proposedPath = directory.resolve("result.txt").toString()),
                original.copy(proposedName = "result.txt"), original.copy(path = "result.txt"),
                original.copy(uri = "content://hukori-owned/published"),
                original.copy(documentUri = "content://hukori-owned/staged"),
                original.copy(publishedFileKey = "hukori-unix:1:2"),
            )
        for (candidate in candidates) {
            val error = assertThrows(HukoriNetworkException::class.java) { HukoriDirectoryPublisher.stageForAbort(candidate) }
            assertEquals("STORAGE_IDENTITY", error.code)
        }
    }
    @Test fun abortPathDoesNotMistakeReplacementsOrDanglingLinksForAbsence() {
        val original = lease()
        val stage = Path.of(original.stage)
        Files.move(stage, directory.resolve("retained-original"))
        Files.writeString(stage, "foreign", StandardOpenOption.CREATE_NEW)
        assertThrows(HukoriNetworkException::class.java) { HukoriDirectoryPublisher.stageForAbort(original) }
        assertEquals("foreign", Files.readString(stage))
        Files.delete(stage)
        Files.createSymbolicLink(stage, directory.resolve("absent-target"))
        assertThrows(HukoriNetworkException::class.java) { HukoriDirectoryPublisher.stageForAbort(original) }
        assertTrue(Files.isSymbolicLink(stage))
        Files.delete(stage)
        Files.createDirectory(stage)
        assertThrows(HukoriNetworkException::class.java) { HukoriDirectoryPublisher.stageForAbort(original) }
        assertTrue(Files.isDirectory(stage))
    }
    @Test fun abortPathKeepsExistingStageAndDoesNotSwallowInvalidPathErrors() {
        val original = lease()
        assertEquals(Path.of(original.stage).toFile(), HukoriDirectoryPublisher.stageForAbort(original))
        assertEquals("verified-data", Path.of(original.stage).toFile().readText())
        val wrongParent = original.copy(stage = original.stage + "/not-a-directory")
        assertThrows(FileSystemException::class.java) { HukoriDirectoryPublisher.stageForAbort(wrongParent) }
    }
    @Test fun hardLinkAndStageSurvivingCrashIsRecognizedAsAlreadyPublished() {
        val original = lease()
        val final = directory.resolve("result.txt")
        Files.createLink(final, Path.of(original.stage))
        var saved = original.copy(phase = HukoriPublicationPhase.DIRECTORY_LINK, proposedPath = final.toString())
        val result = publisher({ saved = it }).recover(saved)
        assertTrue(result.published); assertEquals(result, saved)
        assertEquals("verified-data", final.toFile().readText()); assertFalse(Path.of(original.stage).toFile().exists())
    }
    @Test fun publicationAcknowledgementFailureIsReconciledWithoutRewritingPublicInode() {
        var saved = lease()
        val publisher = publisher({ next -> if (next.published) throw java.io.IOException("injected db failure"); saved = next })
        assertThrows(java.io.IOException::class.java) { publisher.commit(saved) { false } }
        assertTrue(Path.of(saved.stage).toFile().exists())
        val final = Path.of(saved.proposedPath!!).toFile()
        val originalKey = HukoriDirectoryPublisher.key(final)
        val recovered = publisher({ saved = it }).recover(saved)
        assertTrue(recovered.published); assertEquals(originalKey, HukoriDirectoryPublisher.key(final))
    }
    @Test fun noReplaceRaceNeverOverwritesTheCompetingFile() {
        var saved = lease()
        var raced = false
        val publisher = publisher({ saved = it }) { target, source ->
            if (!raced) { raced = true; Files.writeString(target, "other-owner", StandardOpenOption.CREATE_NEW) }
            Files.createLink(target, source); Unit
        }
        val result = publisher.commit(saved) { false }
        assertEquals("other-owner", directory.resolve("result.txt").toFile().readText())
        assertEquals("verified-data", Path.of(result.path!!).toFile().readText())
        assertTrue(result.path!!.endsWith("result (1).txt"))
    }
    @Test fun unsupportedLinksUseExclusiveCreationAndExplicitNonAtomicPublication() {
        var saved = lease()
        val result = publisher({ saved = it }) { _, _ -> throw UnsupportedOperationException("FUSE fixture") }.commit(saved) { false }
        assertTrue(result.published); assertFalse(result.atomicPublication)
        assertEquals("verified-data", Path.of(result.path!!).toFile().readText())
        assertFalse(Path.of(result.stage).toFile().exists())
    }
    @Test fun unknownCreationDoesNotAdoptAnUnprovenFile() {
        val original = lease()
        val target = directory.resolve("result.txt").toFile().apply { writeText("other owner") }
        val error = assertThrows(HukoriNetworkException::class.java) {
            publisher({}).recover(original.copy(phase = HukoriPublicationPhase.DIRECTORY_CREATE, proposedPath = target.path))
        }
        assertEquals("PUBLICATION_UNKNOWN", error.code); assertEquals("other owner", target.readText())
    }
    @Test fun interruptedCopyIsResumedOnlyThroughItsRecordedIdentity() {
        val original = lease()
        val target = directory.resolve("result.txt").toFile().apply { writeText("half") }
        val partial = original.copy(phase = HukoriPublicationPhase.DIRECTORY_COPY, proposedPath = target.path,
            publishedFileKey = HukoriDirectoryPublisher.key(target), atomicPublication = false)
        var saved = partial
        val result = publisher({ saved = it }).commit(partial) { false }
        assertTrue(result.published); assertEquals("verified-data", target.readText()); assertEquals(result, saved)
    }
    @Test fun cancellationLeavesOnlyOwnedPartialAndAbortNeverDeletesPublishedFile() {
        var saved = lease()
        val publisher = publisher({ saved = it }) { _, _ -> throw UnsupportedOperationException() }
        assertThrows(CancellationException::class.java) { publisher.commit(saved) { saved.phase == HukoriPublicationPhase.DIRECTORY_COPY } }
        publisher.abort(saved)
        assertFalse(Path.of(saved.proposedPath!!).toFile().exists())
        val completed = publisher({ saved = it }).commit(lease()) { false }
        publisher({}).abort(completed)
        assertTrue(Path.of(completed.path!!).toFile().exists())
    }
    @Test fun explicitOverwriteReplacesOnlyTheSelectedNameAfterVerification() {
        directory.resolve("result.txt").toFile().writeText("old")
        val result = publisher({}).commit(lease(HukoriDownloadCollision.OVERWRITE)) { false }
        assertTrue(result.published); assertEquals("verified-data", Path.of(result.path!!).toFile().readText())
    }
    @Test fun restoredTargetNameCannotAuthorizeAnOpenedForeignInodeForResume() {
        val original = lease()
        val target = directory.resolve("result.txt").toFile().apply { writeText("owned-partial") }
        val foreign = directory.resolve("foreign.txt").toFile().apply { writeText("do-not-truncate") }
        val backup = directory.resolve("saved-owned")
        var saved = original.copy(phase = HukoriPublicationPhase.DIRECTORY_COPY, proposedPath = target.path,
            publishedFileKey = HukoriDirectoryPublisher.key(target), atomicPublication = false)
        var opened: HukoriOwnedChannel? = null
        val channels = HukoriFileChannelOpener { file, writable, create ->
            if (file == target) {
                // Deterministic double replacement: path precheck and postcheck both see A,
                // but the descriptor acquired during the intervening open belongs to B.
                Files.move(target.toPath(), backup)
                Files.move(foreign.toPath(), target.toPath())
                val handle = hukoriHostFileChannels.open(file, writable, create)
                Files.move(target.toPath(), foreign.toPath())
                Files.move(backup, target.toPath())
                handle.also { opened = it }
            } else hukoriHostFileChannels.open(file, writable, create)
        }
        val error = assertThrows(HukoriNetworkException::class.java) {
            HukoriDirectoryPublisher({ saved = it }, channels).commit(saved) { false }
        }
        assertEquals("PUBLICATION_UNKNOWN", error.code)
        assertEquals("do-not-truncate", foreign.readText())
        assertEquals("owned-partial", target.readText())
        assertFalse(requireNotNull(opened).channel.isOpen)
        assertFalse(saved.published)
    }

    @Test fun exclusiveCreationCannotAdoptANameReplacedBeforeItsOwnershipIsSaved() {
        var saved = lease()
        var opened: HukoriOwnedChannel? = null
        val target = directory.resolve("result.txt").toFile()
        val channels = HukoriFileChannelOpener { file, writable, create ->
            val handle = hukoriHostFileChannels.open(file, writable, create)
            if (create) {
                Files.move(file.toPath(), directory.resolve("owned-empty"))
                file.writeText("other-owner")
                opened = handle
            }
            handle
        }
        val error = assertThrows(HukoriNetworkException::class.java) {
            HukoriDirectoryPublisher({ saved = it }, channels) { _, _ -> throw UnsupportedOperationException() }
                .commit(saved) { false }
        }
        assertEquals("PUBLICATION_UNKNOWN", error.code)
        assertEquals("other-owner", target.readText())
        assertEquals(0L, Files.size(directory.resolve("owned-empty")))
        assertEquals(HukoriPublicationPhase.DIRECTORY_CREATE, saved.phase)
        assertFalse(requireNotNull(opened).channel.isOpen)
    }

    @Test fun restoredStagePathCannotCauseForeignBytesToBeCopied() {
        var saved = lease()
        val stage = Path.of(saved.stage).toFile()
        val foreign = directory.resolve("foreign-stage").toFile().apply { writeText("foreign-source") }
        val backup = directory.resolve("saved-stage")
        var opened: HukoriOwnedChannel? = null
        val channels = HukoriFileChannelOpener { file, writable, create ->
            if (file == stage && !writable) {
                Files.move(stage.toPath(), backup)
                Files.move(foreign.toPath(), stage.toPath())
                val handle = hukoriHostFileChannels.open(file, writable, create)
                Files.move(stage.toPath(), foreign.toPath())
                Files.move(backup, stage.toPath())
                handle.also { opened = it }
            } else hukoriHostFileChannels.open(file, writable, create)
        }
        val error = assertThrows(HukoriNetworkException::class.java) {
            HukoriDirectoryPublisher({ saved = it }, channels) { _, _ -> throw UnsupportedOperationException() }
                .commit(saved) { false }
        }
        assertEquals("STORAGE_IDENTITY", error.code)
        assertEquals("verified-data", stage.readText())
        assertEquals("foreign-source", foreign.readText())
        assertEquals(0L, directory.resolve("result.txt").toFile().length())
        assertFalse(requireNotNull(opened).channel.isOpen)
        assertFalse(saved.published)
    }

    @Test fun aChangedPublicationNameIsNotReportedAsSuccessfulOrCleanedUp() {
        var saved = lease()
        val error = assertThrows(HukoriNetworkException::class.java) {
            publisher({ saved = it }) { target, _ -> Files.writeString(target, "other-owner"); Unit }
                .commit(saved) { false }
        }
        assertEquals("PUBLICATION_UNKNOWN", error.code)
        assertEquals("other-owner", directory.resolve("result.txt").toFile().readText())
        assertEquals("verified-data", Path.of(saved.stage).toFile().readText())
        assertFalse(saved.published)
    }

}
