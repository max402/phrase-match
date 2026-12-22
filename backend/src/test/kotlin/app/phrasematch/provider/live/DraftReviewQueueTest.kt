package app.phrasematch.provider.live

import app.phrasematch.domain.CanonicalUtc
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.UUID

/**
 * The pinned suite for the private review queue (#118). Everything runs on
 * the throwaway directory under [tempDir]: no network, no database, and a
 * synthetic [DraftResult.Success] in place of any model answer.
 *
 * The suite proves the five acceptance criteria: a failed enqueue leaves no
 * new review artifact and cleans its temporary file (AC1), pending and
 * approved files carry the specified object shape (AC2), approval preserves
 * the artifact bytes (AC3), a repeat or racing approval creates no duplicate
 * (AC4), and unsafe or unusable queue paths — relative, inside the checkout,
 * symlinked, foreign-owned, non-private, or file-shaped — fail validation
 * before anything else can happen (AC5).
 *
 * The ownership rule "under the invoking account's control" is exercised
 * through the account's own directories: re-owning a fixture directory to a
 * second principal needs root, which the supported hosts do not grant a test
 * run, so the foreign-owner rejection itself carries no dedicated fixture.
 */
class DraftReviewQueueTest {

    @TempDir
    lateinit var tempDir: Path

    // ── fixtures ────────────────────────────────────────────────────────────

    private val request = LookupRequest("привет", SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))

    private val provenance = DraftProvenance("test-runtime", "test-model", "test-prompt-v1")

    private fun syntheticSuccess(cardJson: String = SYNTHETIC_CARD_JSON) =
        DraftResult.Success(cardJson, provenance)

    /** A validated queue root under [tempDir], created private by [DraftReviewQueue.validate]. */
    private fun newValidatedQueue(): Path {
        val queue = tempDir.resolve("queue")
        DraftReviewQueue(queue).validate()
        return queue
    }

    private fun queueAt(queue: Path) = DraftReviewQueue(queue)

    private fun assumePosix() {
        assumeTrue(
            Files.getFileAttributeView(tempDir, PosixFileAttributeView::class.java) != null,
            "the queue's privacy rests on POSIX permission bits",
        )
    }

    private fun entryNames(directory: Path): List<String> =
        Files.list(directory).use { stream ->
            stream.map { it.fileName.toString() }.sorted().toList()
        }

    private fun pendingEntries(queue: Path): List<String> = entryNames(queue.resolve("pending"))

    private fun approvedEntries(queue: Path): List<String> = entryNames(queue.resolve("approved"))

    /** The checkout root above the test JVM's working directory, or null when there is none. */
    private fun checkoutAboveWorkingDir(): Path? {
        var candidate = try {
            Paths.get("").toRealPath()
        } catch (@Suppress("SwallowedException") gone: java.io.IOException) {
            return null
        }
        while (candidate != null) {
            if (Files.exists(candidate.resolve(".git"))) return candidate
            candidate = candidate.parent
        }
        return null
    }

    // ── AC5: validation ─────────────────────────────────────────────────────

    @Test
    fun aRelativeQueuePathIsRejected() {
        assertThrows(DraftQueueException::class.java) { queueAt(Path.of("relative-queue")).validate() }
        assertThrows(DraftQueueException::class.java) { queueAt(Path.of("./relative-queue")).validate() }
    }

    @Test
    fun aQueueInsideTheCheckoutIsRejected() {
        assumeTrue(checkoutAboveWorkingDir() != null, "the test needs to run inside a checkout")
        val checkout = checkNotNull(checkoutAboveWorkingDir())
        val buildDir = checkout.resolve("backend").resolve("build")
        Files.createDirectories(buildDir)
        val inside = Files.createTempDirectory(buildDir, "queue-inside-checkout")
        try {
            assertThrows(DraftQueueException::class.java) { queueAt(inside).validate() }
            // The checkout root itself is inside the checkout too.
            assertThrows(DraftQueueException::class.java) { queueAt(checkout).validate() }
        } finally {
            Files.deleteIfExists(inside)
        }
    }

    @Test
    fun aQueueInsideTheCheckoutIsRejectedWhenOnlyTheWorkingDirectoryLocatesIt() {
        assumePosix()
        assumeTrue(checkoutAboveWorkingDir() != null, "the test needs to run inside a checkout")
        val checkout = checkNotNull(checkoutAboveWorkingDir()).toRealPath()
        // An installed jar outside any checkout: a valid code-source path
        // whose ancestry holds no .git, as a packaged jar installed away
        // from the repository does. The working directory — the test JVM's,
        // inside the checkout — must carry the boundary on its own (AC5).
        val install = Files.createDirectories(tempDir.resolve("install"))
        Files.setPosixFilePermissions(install, PosixFilePermissions.fromString("rwx------"))
        val installedJar = install.resolve("phrase-match-draft.jar")
        Files.write(installedJar, byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()))

        val buildDir = checkout.resolve("backend").resolve("build")
        Files.createDirectories(buildDir)
        val inside = Files.createTempDirectory(buildDir, "queue-jar-inside")
        val missingQueue = inside.resolve("not-created-yet")
        try {
            // An existing queue root inside the checkout is rejected before
            // the layout is touched.
            val existing = Files.createDirectory(inside.resolve("queue"))
            Files.setPosixFilePermissions(existing, PosixFilePermissions.fromString("rwx------"))
            assertThrows(DraftQueueException::class.java) { DraftReviewQueue(existing, installedJar).validate() }
            assertEquals(emptyList<String>(), entryNames(existing))

            // A queue root that does not exist yet is rejected before it is
            // created.
            assertThrows(DraftQueueException::class.java) { DraftReviewQueue(missingQueue, installedJar).validate() }
            assertFalse(Files.exists(missingQueue, LinkOption.NOFOLLOW_LINKS))
        } finally {
            Files.deleteIfExists(inside.resolve("queue"))
            Files.deleteIfExists(inside)
        }
    }

    @Test
    fun aMissingQueueUnderAnAliasAboveItsParentIsRejectedBeforeCreation() {
        assumePosix()
        assumeTrue(checkoutAboveWorkingDir() != null, "the test needs to run inside a checkout")
        val checkout = checkNotNull(checkoutAboveWorkingDir())
        // A workspace directory inside the checkout, with a real subdirectory
        // under it, aliased by a symlink above the immediate parent: the
        // proposed queue path is lexically outside the checkout (under
        // tempDir) and its immediate parent is not itself a symlink, but the
        // nearest existing ancestor resolves inside the checkout.
        val workspace =
            Files.createDirectories(
                checkout.resolve("backend").resolve("build").resolve("queue-alias-workspace"),
            )
        val aliased = Files.createDirectory(workspace.resolve("sub"))
        val alias = tempDir.resolve("workspace-alias")
        Files.createSymbolicLink(alias, workspace)
        val proposed = alias.resolve("sub").resolve("queue")
        try {
            // The first validate must reject the real location, before it
            // creates anything there (AC5).
            assertThrows(DraftQueueException::class.java) { queueAt(proposed).validate() }
            assertFalse(Files.exists(proposed, LinkOption.NOFOLLOW_LINKS))
        } finally {
            Files.deleteIfExists(alias)
            Files.deleteIfExists(aliased)
            Files.deleteIfExists(workspace)
        }
    }

    @Test
    fun aSymlinkedQueueRootIsRejected() {
        assumePosix()
        val real = Files.createDirectory(tempDir.resolve("real-queue"))
        Files.setPosixFilePermissions(real, PosixFilePermissions.fromString("rwx------"))
        val link = Files.createSymbolicLink(tempDir.resolve("link-queue"), real)
        assertThrows(DraftQueueException::class.java) { queueAt(link).validate() }
        // The real directory itself is still a valid queue: only the link is refused.
        queueAt(real).validate()
        assertEquals(listOf("approved", "pending"), entryNames(real))
    }

    @Test
    fun aSymlinkedAncestorOfAMissingQueueIsRejected() {
        assumePosix()
        val real = Files.createDirectory(tempDir.resolve("ancestor"))
        Files.setPosixFilePermissions(real, PosixFilePermissions.fromString("rwx------"))
        val link = Files.createSymbolicLink(tempDir.resolve("ancestor-link"), real)
        val missing = link.resolve("queue")
        assertFalse(Files.exists(missing, LinkOption.NOFOLLOW_LINKS))
        assertThrows(DraftQueueException::class.java) { queueAt(missing).validate() }
    }

    @Test
    fun aQueueRootThatIsAFileIsRejected() {
        val rootFile = tempDir.resolve("queue-file")
        Files.writeString(rootFile, "not a directory")
        assertThrows(DraftQueueException::class.java) { queueAt(rootFile).validate() }
    }

    @Test
    fun aQueueRootThatIsNotPrivateIsRejected() {
        assumePosix()
        val queue = Files.createDirectory(tempDir.resolve("open-queue"))
        Files.setPosixFilePermissions(queue, PosixFilePermissions.fromString("rwxr-xr-x"))
        assertThrows(DraftQueueException::class.java) { queueAt(queue).validate() }
        // Group-only widening is refused too: privacy means owner bits only.
        Files.setPosixFilePermissions(queue, PosixFilePermissions.fromString("rwxrwx---"))
        assertThrows(DraftQueueException::class.java) { queueAt(queue).validate() }
    }

    @Test
    fun aQueueUnderAGroupWritableNonStickyParentIsRejected() {
        assumePosix()
        val shared = Files.createDirectory(tempDir.resolve("shared-parent"))
        // 0770 without the sticky bit: any peer with write access to the
        // parent can rename or remove the queue's directory entry, so the
        // queue is not under the invoking account's control (AC5) — even a
        // private, account-owned queue beneath it is not.
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxrwx---"))

        val existing = shared.resolve("queue")
        Files.createDirectory(existing)
        Files.setPosixFilePermissions(existing, PosixFilePermissions.fromString("rwx------"))
        assertThrows(DraftQueueException::class.java) { queueAt(existing).validate() }

        val missing = shared.resolve("missing-queue")
        assertThrows(DraftQueueException::class.java) { queueAt(missing).validate() }
        assertFalse(Files.exists(missing, LinkOption.NOFOLLOW_LINKS))

        // The setgid bit (0x400) alone does not restrict entry removal: a
        // group-writable parent carrying only 0x400 still leaves the queue's
        // directory entry replaceable by its peers, so both queue paths are
        // refused (AC5).
        val sharedMode = Files.getAttribute(shared, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Number
        val permissionBits = sharedMode.toInt() and 0xFFF
        Files.setAttribute(shared, "unix:mode", permissionBits or 0x400, LinkOption.NOFOLLOW_LINKS)
        assertThrows(DraftQueueException::class.java) { queueAt(existing).validate() }
        assertThrows(DraftQueueException::class.java) { queueAt(missing).validate() }
        assertFalse(Files.exists(missing, LinkOption.NOFOLLOW_LINKS))

        // The same parent with the sticky bit — the root-owned system
        // temporary-directory case — restricts entry removal to each entry's
        // owner, so a private queue the invoking account creates beneath it
        // stays under the invoking account's control and validates.
        // PosixFilePermissions cannot spell the sticky bit, so the raw mode
        // carries it: set the 0o1000 bit through the unix:mode attribute.
        Files.setAttribute(shared, "unix:mode", permissionBits or STICKY_MODE_BIT, LinkOption.NOFOLLOW_LINKS)
        val stickyQueue = shared.resolve("sticky-queue")
        DraftReviewQueue(stickyQueue).validate()
        assertEquals(listOf("approved", "pending"), entryNames(stickyQueue))
    }

    @Test
    fun aQueueUnderAnAliasInAGroupWritableParentIsRejected() {
        assumePosix()
        val shared = Files.createDirectory(tempDir.resolve("shared"))
        val targetParent = Files.createDirectories(tempDir.resolve("target").resolve("sub"))
        val existing = targetParent.resolve("existing")
        queueAt(existing).validate()
        val alias = Files.createSymbolicLink(shared.resolve("alias"), targetParent.parent)
        val chainedAlias = Files.createSymbolicLink(tempDir.resolve("chained-alias"), tempDir.relativize(alias))
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxrwx---"))
        val sharedMode = Files.getAttribute(shared, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Number
        val permissionBits = sharedMode.toInt() and 0xFFF

        for (mode in listOf(permissionBits, permissionBits or 0x400)) {
            Files.setAttribute(shared, "unix:mode", mode, LinkOption.NOFOLLOW_LINKS)
            for (route in listOf(alias, chainedAlias)) {
                val throughAlias = route.resolve("sub")
                assertThrows(DraftQueueException::class.java) { queueAt(throughAlias.resolve("existing")).validate() }
                assertThrows(DraftQueueException::class.java) { queueAt(throughAlias.resolve("missing")).validate() }
                assertFalse(Files.exists(targetParent.resolve("missing"), LinkOption.NOFOLLOW_LINKS))
            }
        }

        Files.setAttribute(shared, "unix:mode", permissionBits or STICKY_MODE_BIT, LinkOption.NOFOLLOW_LINKS)
        queueAt(chainedAlias.resolve("sub").resolve("existing")).validate()
        queueAt(chainedAlias.resolve("sub").resolve("missing")).validate()
        assertEquals(listOf("approved", "pending"), entryNames(targetParent.resolve("missing")))
    }

    @Test
    fun aSymlinkedOrFileShapedPendingDirectoryIsRejected() {
        assumePosix()
        val queue = newValidatedQueue()
        val elsewhere = Files.createDirectory(tempDir.resolve("elsewhere"))
        Files.setPosixFilePermissions(elsewhere, PosixFilePermissions.fromString("rwx------"))

        Files.delete(queue.resolve("pending"))
        Files.createSymbolicLink(queue.resolve("pending"), elsewhere)
        assertThrows(DraftQueueException::class.java) { queueAt(queue).validate() }

        Files.delete(queue.resolve("pending"))
        Files.writeString(queue.resolve("pending"), "not a directory")
        assertThrows(DraftQueueException::class.java) { queueAt(queue).validate() }
    }

    @Test
    fun validateCreatesAPrivateAccountOwnedLayoutAndIsIdempotent() {
        assumePosix()
        val queue = tempDir.resolve("queue")
        val store = queueAt(queue)

        store.validate()
        store.validate() // a second run over the layout it just created succeeds

        val ownerOnly = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )
        assertTrue(Files.isDirectory(queue))
        assertEquals(ownerOnly, Files.getPosixFilePermissions(queue))
        assertEquals(listOf("approved", "pending"), entryNames(queue))
        for (subdirectory in listOf("pending", "approved")) {
            val path = queue.resolve(subdirectory)
            assertTrue(Files.isDirectory(path))
            assertEquals(ownerOnly, Files.getPosixFilePermissions(path))
            assertEquals(System.getProperty("user.name"), Files.getOwner(path).name)
        }
        // The layout probe leaves no temporary file behind.
        assertEquals(listOf("approved", "pending"), entryNames(queue))
    }

    // ── AC1: a failed enqueue leaves no new review artifact ─────────────────

    @Test
    fun aFailedEnqueueLeavesNoNewReviewArtifact() {
        assumePosix()
        val queue = newValidatedQueue()
        val store = queueAt(queue)
        val id = store.enqueue(request, syntheticSuccess())

        // A card that is not JSON, is JSON but not an object, or is empty all
        // fail serialization — and serialization runs before any file exists.
        assertThrows(DraftQueueException::class.java) { store.enqueue(request, syntheticSuccess("not json")) }
        assertThrows(DraftQueueException::class.java) { store.enqueue(request, syntheticSuccess("[1, 2]")) }
        assertThrows(DraftQueueException::class.java) { store.enqueue(request, syntheticSuccess("\"text\"")) }
        assertThrows(DraftQueueException::class.java) { store.enqueue(request, syntheticSuccess("")) }

        // The one successful artifact is still the only review artifact, and
        // no temporary file leaked into the queue root.
        assertEquals(listOf("$id.json"), pendingEntries(queue))
        assertEquals(emptyList<String>(), approvedEntries(queue))
        assertEquals(listOf("approved", "pending"), entryNames(queue))
    }

    @Test
    fun aFailedAtomicMoveCleansUpTheTemporaryFile() {
        assumePosix()
        val queue = newValidatedQueue()
        val pending = queue.resolve("pending")
        // Probe-cleanup coverage: validation itself fails here — the queue
        // root stays writable, but the probe move target directory does not
        // accept new entries — and the failed probe leaves no temporary
        // behind. The publication failure of an enqueue is covered by
        // aFailedPublicationMoveCleansUpTheArtifactTemporaryFile below.
        Files.setPosixFilePermissions(pending, PosixFilePermissions.fromString("r-x------"))

        assertThrows(DraftQueueException::class.java) { queueAt(queue).enqueue(request, syntheticSuccess()) }

        assertEquals(emptyList<String>(), pendingEntries(queue))
        // The temporary file is gone: only the two queue directories remain.
        assertEquals(listOf("approved", "pending"), entryNames(queue))
    }

    @Test
    fun aFailedPublicationMoveCleansUpTheArtifactTemporaryFile() {
        assumePosix()
        val queue = newValidatedQueue()
        val store = queueAt(queue)
        // An existing pending artifact the failed enqueue must leave alone.
        val existingId = store.enqueue(request, syntheticSuccess())
        val existingArtifact = queue.resolve("pending").resolve("$existingId.json")
        val existingBytes = Files.readAllBytes(existingArtifact)

        var temporaryAtPublication: Path? = null
        var temporaryCarriedTheArtifact = false
        assertThrows(DraftQueueException::class.java) {
            store.enqueue(request, syntheticSuccess()) { temporary, _ ->
                // The complete artifact temporary exists at the final move.
                val document = DomainJson.readDocument(Files.readString(temporary))
                temporaryCarriedTheArtifact = document.get("schemaVersion").asInt() == 1
                temporaryAtPublication = temporary
                throw java.io.IOException("injected publication failure")
            }
        }

        // The injected failure ran at the final move, on the written artifact.
        val temporary = checkNotNull(temporaryAtPublication)
        assertTrue(temporaryCarriedTheArtifact, "the final move must see the serialized artifact temporary")
        // The temporary is gone, and the seeded artifact and queue entries
        // are unchanged: the failed enqueue left no new review artifact (AC1).
        assertFalse(Files.exists(temporary, LinkOption.NOFOLLOW_LINKS))
        assertArrayEquals(existingBytes, Files.readAllBytes(existingArtifact))
        assertEquals(listOf("$existingId.json"), pendingEntries(queue))
        assertEquals(emptyList<String>(), approvedEntries(queue))
        assertEquals(listOf("approved", "pending"), entryNames(queue))
    }

    // ── AC2: the artifact shape ─────────────────────────────────────────────

    @Test
    fun enqueueWritesOneCompleteArtifact() {
        assumePosix()
        val queue = newValidatedQueue()
        val store = queueAt(queue)

        val before = Instant.now()
        val id = store.enqueue(request, syntheticSuccess())
        val after = Instant.now()

        assertEquals(listOf("$id.json"), pendingEntries(queue))
        assertEquals(emptyList<String>(), approvedEntries(queue))
        assertEquals(listOf("approved", "pending"), entryNames(queue))

        val artifact = queue.resolve("pending").resolve("$id.json")
        val document = DomainJson.readDocument(Files.readString(artifact))

        // The specified object shape, exactly: six fields, no more, no less.
        val fields = document.fieldNames().asSequence().toList()
        assertEquals(6, fields.size)
        assertEquals(
            setOf("schemaVersion", "draftId", "createdAt", "request", "card", "provenance"),
            fields.toSet(),
        )

        assertEquals(1, document.get("schemaVersion").asInt())
        assertEquals(id.toString(), document.get("draftId").asText())

        // createdAt is canonical UTC and the instant this enqueue ran at.
        val createdAtText = document.get("createdAt").asText()
        assertTrue(CANONICAL_UTC.matches(createdAtText), "createdAt $createdAtText is not canonical UTC")
        val createdAt = CanonicalUtc.parse(createdAtText)
        assertFalse(createdAt.isBefore(before))
        assertFalse(createdAt.isAfter(after))

        // The request as submitted, in the contract's wire spellings.
        val requestNode = document.get("request")
        assertTrue(requestNode.isObject)
        assertEquals("привет", requestNode.get("phrase").asText())
        assertEquals("ru", requestNode.get("sourceLanguage").asText())
        assertEquals(
            listOf("de", "en"),
            requestNode.get("targetLanguages").map { it.asText() },
        )

        // The card is the validated card *object*, exactly as cardJson spells it.
        val card = document.get("card")
        assertTrue(card.isObject)
        assertEquals(DomainJson.readDocument(SYNTHETIC_CARD_JSON), card)

        // The provenance of the run that produced the draft.
        val provenanceNode = document.get("provenance")
        assertTrue(provenanceNode.isObject)
        assertEquals("test-runtime", provenanceNode.get("runtime").asText())
        assertEquals("test-model", provenanceNode.get("model").asText())
        assertEquals("test-prompt-v1", provenanceNode.get("promptVersion").asText())

        // The artifact file is private from creation.
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(artifact),
        )
    }

    @Test
    fun twoEnqueuesProduceTwoDistinctCompleteArtifacts() {
        assumePosix()
        val queue = newValidatedQueue()
        val store = queueAt(queue)

        val first = store.enqueue(request, syntheticSuccess())
        val second = store.enqueue(request, syntheticSuccess())
        assertNotEquals(first, second)

        assertEquals(listOf("$first.json", "$second.json").sorted(), pendingEntries(queue))
        for (id in listOf(first, second)) {
            val artifact = queue.resolve("pending").resolve("$id.json")
            val document = DomainJson.readDocument(Files.readString(artifact))
            assertEquals(id.toString(), document.get("draftId").asText())
            assertTrue(document.get("card").isObject)
        }
    }

    // ── AC3: approval preserves the bytes ───────────────────────────────────

    @Test
    fun approvalPreservesTheArtifactBytes() {
        assumePosix()
        val queue = newValidatedQueue()
        val store = queueAt(queue)
        val id = store.enqueue(request, syntheticSuccess())

        val pendingArtifact = queue.resolve("pending").resolve("$id.json")
        val bytes = Files.readAllBytes(pendingArtifact)

        store.approve(id)

        val approvedArtifact = queue.resolve("approved").resolve("$id.json")
        assertTrue(Files.isRegularFile(approvedArtifact, LinkOption.NOFOLLOW_LINKS))
        assertArrayEquals(bytes, Files.readAllBytes(approvedArtifact))
        assertEquals(emptyList<String>(), pendingEntries(queue))
        assertEquals(listOf("$id.json"), approvedEntries(queue))
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(approvedArtifact),
        )
    }

    // ── AC4: repeat and racing approval create no duplicate ─────────────────

    @Test
    fun repeatApprovalSucceedsWithoutADuplicate() {
        assumePosix()
        val queue = newValidatedQueue()
        val store = queueAt(queue)
        val id = store.enqueue(request, syntheticSuccess())

        store.approve(id)
        val approvedArtifact = queue.resolve("approved").resolve("$id.json")
        val bytes = Files.readAllBytes(approvedArtifact)

        // The pending file is now absent and the final file present: every
        // further approval finds exactly that and returns success (AC4).
        store.approve(id)
        store.approve(id)

        assertEquals(listOf("$id.json"), approvedEntries(queue))
        assertEquals(emptyList<String>(), pendingEntries(queue))
        assertArrayEquals(bytes, Files.readAllBytes(approvedArtifact))
    }

    @Test
    fun aRacingApprovalThatFoundTheFinalFilePresentAndPendingAbsentSucceeds() {
        assumePosix()
        val queue = newValidatedQueue()
        val store = queueAt(queue)
        val id = store.enqueue(request, syntheticSuccess())

        // Simulate the racing winner: the artifact is in approved/ and the
        // pending file is gone before this approval runs.
        val pendingArtifact = queue.resolve("pending").resolve("$id.json")
        val approvedArtifact = queue.resolve("approved").resolve("$id.json")
        Files.move(pendingArtifact, approvedArtifact, StandardCopyOption.ATOMIC_MOVE)

        store.approve(id) // must return success, not fail

        assertEquals(listOf("$id.json"), approvedEntries(queue))
        assertEquals(emptyList<String>(), pendingEntries(queue))
    }

    @Test
    fun anApprovalWhoseArtifactIsMovedByTheWinnerAfterThePendingObservationSucceeds() {
        assumePosix()
        val queue = newValidatedQueue()
        val store = queueAt(queue)
        val id = store.enqueue(request, syntheticSuccess())

        val pendingArtifact = queue.resolve("pending").resolve("$id.json")
        val approvedArtifact = queue.resolve("approved").resolve("$id.json")
        val bytes = Files.readAllBytes(pendingArtifact)

        // The racing winner moves the artifact between this approval's
        // observation of the pending file as a regular managed file and
        // its check of the destination — the stale-observation race (AC4).
        var winnerMovedTheArtifact = false
        store.approve(id) {
            Files.move(pendingArtifact, approvedArtifact, StandardCopyOption.ATOMIC_MOVE)
            winnerMovedTheArtifact = true
        }

        // The injected race ran at the boundary, and the losing invocation
        // found the approved file at the destination check with pending
        // absent: it returned success instead of throwing.
        assertTrue(winnerMovedTheArtifact, "the injected winner move must run before the destination check")
        assertEquals(emptyList<String>(), pendingEntries(queue))
        assertEquals(listOf("$id.json"), approvedEntries(queue))
        assertArrayEquals(bytes, Files.readAllBytes(approvedArtifact))
    }

    @Test
    fun aConflictingDestinationIsRejectedAndLeavesBothArtifactsUnchanged() {
        assumePosix()
        val queue = newValidatedQueue()
        val store = queueAt(queue)
        val id = store.enqueue(request, syntheticSuccess())

        // The conflicting state: the same id in both directories. The
        // approved side carries different bytes, so a move that silently
        // replaced it — POSIX rename would — would be visible.
        val pendingArtifact = queue.resolve("pending").resolve("$id.json")
        val approvedArtifact = queue.resolve("approved").resolve("$id.json")
        val pendingBytes = Files.readAllBytes(pendingArtifact)
        val approvedBytes = """{"schemaVersion":1,"draftId":"conflicting"}""".toByteArray()
        Files.write(approvedArtifact, approvedBytes)

        assertThrows(DraftQueueException::class.java) { store.approve(id) }

        // Both originals remain exactly as they were: the queue's two-state
        // model refused the conflict instead of picking a winner by rename.
        assertArrayEquals(pendingBytes, Files.readAllBytes(pendingArtifact))
        assertArrayEquals(approvedBytes, Files.readAllBytes(approvedArtifact))
        assertEquals(listOf("$id.json"), pendingEntries(queue))
        assertEquals(listOf("$id.json"), approvedEntries(queue))
    }

    @Test
    fun aConflictingSymlinkDestinationIsRejected() {
        assumePosix()
        val queue = newValidatedQueue()
        val store = queueAt(queue)
        val id = store.enqueue(request, syntheticSuccess())

        // A symlink standing in for the approved destination is not the
        // winner's artifact: with the pending file still present, it is a
        // conflicting destination, not a repeat approval.
        val pendingArtifact = queue.resolve("pending").resolve("$id.json")
        val approvedArtifact = queue.resolve("approved").resolve("$id.json")
        val elsewhere = Files.createFile(tempDir.resolve("outside.json"))
        Files.createSymbolicLink(approvedArtifact, elsewhere)
        val pendingBytes = Files.readAllBytes(pendingArtifact)

        assertThrows(DraftQueueException::class.java) { store.approve(id) }

        assertArrayEquals(pendingBytes, Files.readAllBytes(pendingArtifact))
        assertTrue(Files.isSymbolicLink(approvedArtifact))
        assertEquals(elsewhere, Files.readSymbolicLink(approvedArtifact))
        assertEquals(listOf("$id.json"), pendingEntries(queue))
    }

    // ── unknown and unmanaged ids ───────────────────────────────────────────

    @Test
    fun approvalOfAnUnknownIdFails() {
        assumePosix()
        val queue = newValidatedQueue()
        assertThrows(DraftQueueException::class.java) { queueAt(queue).approve(UUID.randomUUID()) }
    }

    @Test
    fun approvalAfterThePendingArtifactVanishesFails() {
        assumePosix()
        val queue = newValidatedQueue()
        val store = queueAt(queue)
        val id = store.enqueue(request, syntheticSuccess())

        // Gone from pending and never placed in approved: an unknown id.
        Files.delete(queue.resolve("pending").resolve("$id.json"))
        assertThrows(DraftQueueException::class.java) { store.approve(id) }
    }

    @Test
    fun approvalOfASymlinkedPendingArtifactFails() {
        assumePosix()
        val queue = newValidatedQueue()
        val store = queueAt(queue)
        val id = store.enqueue(request, syntheticSuccess())

        val elsewhere = Files.createFile(tempDir.resolve("outside.json"))
        Files.delete(queue.resolve("pending").resolve("$id.json"))
        Files.createSymbolicLink(queue.resolve("pending").resolve("$id.json"), elsewhere)

        // A symlink is not a managed artifact: refuse instead of approving it.
        assertThrows(DraftQueueException::class.java) { store.approve(id) }
        assertEquals(emptyList<String>(), approvedEntries(queue))
    }

    private companion object {
        /** The POSIX sticky bit (`0o1000`) inside the raw file mode `unix:mode` reports. */
        const val STICKY_MODE_BIT = 0x200

        /**
         * The contract's canonical UTC form, pinned here independently of
         * [CanonicalUtc]: uppercase `T` and `Z`, seconds always present,
         * and at most nine fraction digits.
         */
        val CANONICAL_UTC = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z$")

        /** A synthetic draft card: the store persists the object, it never judges it. */
        const val SYNTHETIC_CARD_JSON =
            """{"язык":"русский","смысл":"Это выражение означает полное согласие.","аналоги":[["да","конечно"]],"культурный_код":"разговорная речь"}"""
    }
}
