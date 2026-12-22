package app.phrasematch.provider.live

import app.phrasematch.domain.CanonicalUtc
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupRequest
import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.databind.JsonNode
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.UUID

/**
 * The one failure of the private review queue (#118): an unsafe or unusable
 * queue path, a failed write, or an unknown draft id all surface as this
 * exception, so the `draft` command can map every queue failure to
 * `queue_error` without learning *which* check failed or *why*. The message
 * is fixed and the cause is deliberately absent, exactly as
 * [DraftConfigurationException] does for configuration: wrapping the
 * underlying [IOException] or Jackson exception would carry the offending
 * path or content back out through the exception chain.
 */
internal class DraftQueueException : Exception("Invalid draft review queue.")

/**
 * The private local review queue of the draft path (#118): one directory the
 * invoking account controls, holding every draft as one complete JSON
 * artifact under `pending/` and every approved draft under `approved/`.
 *
 * The queue is the filesystem half of the review-only draft path: the
 * `draft` command validates it with [validate] *before* the model is
 * invoked, so an unsafe or unusable queue fails before any generation can
 * start (AC5), then persists each [DraftResult.Success] with [enqueue] and
 * promotes an artifact with [approve].
 *
 * ## What [validate] requires
 *
 * - The configured [root] is an **absolute** path (AC5).
 * - The queue sits **outside the checkout**: the checkouts are located by
 *   walking up from this class's own code source *and* from the process
 *   working directory, each ancestry searched independently to the nearest
 *   directory containing a `.git` entry — an installed jar carries a valid
 *   code source with no enclosing checkout, so neither search alone keeps
 *   the boundary when the jar runs from inside a checkout — and the
 *   queue's real path may neither equal nor sit inside any of them (AC5).
 * - The queue is **under the invoking account's control**: an existing root
 *   must be owned by the invoking user, and every existing ancestor holding
 *   the queue's directory entries must be owned by the invoking user or by
 *   root and carry no group or other write bits unless sticky (the system
 *   temporary areas of the supported hosts are root-owned and sticky, so
 *   their account- or root-controlled children stay safe).
 * - The layout uses **private directories and files** on the supported POSIX
 *   hosts: every queue directory the queue owns or verifies is created and
 *   required to carry owner-only permission bits, and every artifact file is
 *   written `rw-------`. A filesystem without POSIX attribute views cannot
 *   provide this and is refused.
 * - **Managed symlink paths are refused**: the root, `pending/`,
 *   `approved/`, and each pending artifact are all checked with
 *   `NOFOLLOW_LINKS`, so a symlink standing in for any of them — including
 *   the nearest existing ancestor of a root that does not exist yet — is a
 *   failure, never a silently redirected queue.
 * - The layout can support **atomic moves**: a probe write creates a
 *   temporary file in the queue root and moves it atomically into each of
 *   `pending/` and `approved/`, which proves the three sit on one storage
 *   pool, that the pool performs atomic moves, and that the account can
 *   write the queue.
 *
 * Symlinks *above* the nearest existing ancestor can be used if the link
 * entries and the directories traversed through their targets are controlled
 * by the invoking user or root. This permits macOS system aliases such as
 * `/var` → `/private/var`.
 *
 * ## What [enqueue] and [approve] do
 *
 * [enqueue] serializes the complete artifact — `{schemaVersion:1,
 * draftId, createdAt, request, card, provenance}` with [createdAt] in
 * [CanonicalUtc] form and [card] the validated card object — writes it to a
 * temporary file *within the queue*, then moves it atomically to
 * `pending/<uuid>.json`. A failure at any point leaves the temporary file
 * cleaned up and no new review artifact behind (AC1). [approve] moves the
 * original bytes atomically to `approved/<uuid>.json`, byte for byte (AC3);
 * a repeat or racing approval that finds the final file already present and
 * the pending file absent returns success (AC4).
 *
 * Every failure — validation, serialization, the temporary write, the moves,
 * and an unknown id — surfaces as the fixed [DraftQueueException].
 */
internal class DraftReviewQueue internal constructor(
    private val root: Path,
    /**
     * The code source the checkout boundary is enforced against: this
     * class's own code-source location by default, or a caller-presented
     * location — a test presents the path of a jar installed outside the
     * repository, so the working-directory ancestry carries the boundary
     * on its own (AC5).
     */
    private val codeSource: Path? = null,
) {

    /**
     * Validates the configured queue and brings its layout into existence, so
     * a caller can run this before any generation and trust that a return
     * means the queue is absolute, outside the checkout, under the invoking
     * account's control, private, and able to support the
     * atomic moves [enqueue] and [approve] perform. Anything else throws
     * [DraftQueueException]; a validation that fails partway may have
     * created the queue directories above the failing check, but never an
     * artifact.
     */
    fun validate() {
        if (!root.isAbsolute) throw DraftQueueException()

        val invokingUser = System.getProperty("user.name")
        requireControlledAncestors(invokingUser)
        val resolvedRoot = resolvedLocation()

        if (isInsideCheckout(resolvedRoot)) throw DraftQueueException()

        if (existsNoFollow(root)) {
            rejectSymlink(root)
            requirePosixSupport(root)
            val real = realPath(root)
            if (!isDirectoryNoFollow(real)) throw DraftQueueException()
            if (ownerName(real) != invokingUser) throw DraftQueueException()
            requirePrivateDirectory(real)
        } else {
            val ancestor = nearestExistingAncestor(root) ?: throw DraftQueueException()
            rejectSymlink(ancestor)
            requirePosixSupport(ancestor)
            if (!isDirectoryNoFollow(ancestor)) throw DraftQueueException()
            val owner = ownerName(ancestor)
            if (owner != invokingUser && owner != SUPERUSER) throw DraftQueueException()
            createPrivateDirectory(root)
        }

        requirePrivateSubdirectory(root.resolve(PENDING_DIRECTORY), invokingUser)
        requirePrivateSubdirectory(root.resolve(APPROVED_DIRECTORY), invokingUser)

        probeAtomicMoveSupport()
    }

    /**
     * Persists one draft as a single complete artifact and returns its id:
     * the artifact is serialized first — a card that is not one JSON object
     * fails here, before any file exists — written to a temporary file
     * within the queue, and moved atomically to `pending/<uuid>.json`. A
     * failure anywhere after the temporary file exists removes it, so a
     * failed enqueue leaves no new review artifact behind (AC1).
     */
    fun enqueue(request: LookupRequest, draft: DraftResult.Success): UUID =
        enqueue(request, draft) { temporary, target ->
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, LinkOption.NOFOLLOW_LINKS)
        }

    /**
     * [enqueue] with the artifact publication move injectable: the production
     * entry point above passes the atomic [Files.move], and a test can make
     * the final publication fail after the complete artifact temporary has
     * been written. The validation probes inside [validate] still run real
     * moves; only the final rename is replaced.
     */
    internal fun enqueue(
        request: LookupRequest,
        draft: DraftResult.Success,
        publish: (Path, Path) -> Unit,
    ): UUID {
        validate()
        val id = UUID.randomUUID()
        val artifact = serializeArtifact(id, request, draft)
        val temporary = createTemporaryFile()
        storeArtifact(temporary, pendingDirectory().resolve(artifactName(id)), artifact, publish)
        return id
    }

    /**
     * Promotes the pending artifact `pending/<id>.json` to
     * `approved/<id>.json` with one atomic move of the original bytes (AC3).
     *
     * A repeat or racing approval — one that finds the final file already
     * present and the pending file absent — returns success (AC4): the
     * artifact the winner placed is the very artifact this call would have
     * moved. A destination that already holds the id while the pending file
     * is still present is a conflicting state, not a repeat approval, and
     * is rejected with both artifacts unchanged — a symlink standing in for
     * the destination conflicts too. A pending file that is neither absent
     * nor a regular file (a symlink, a directory) or an id whose artifact
     * exists nowhere throws [DraftQueueException].
     */
    fun approve(id: UUID) = approve(id) {}

    /**
     * [approve] with a test hook at the race boundary: the callback runs
     * after this invocation has observed the pending file as a regular
     * managed file and before [moveApproved] checks the destination, so a
     * test can move the artifact in between exactly as a racing approval
     * would. Production passes the no-op above.
     */
    internal fun approve(id: UUID, betweenPendingObservationAndMove: () -> Unit) {
        validate()
        val name = artifactName(id)
        val pendingArtifact = pendingDirectory().resolve(name)
        val approvedArtifact = approvedDirectory().resolve(name)
        when (stateOf(pendingArtifact)) {
            PendingArtifactState.ABSENT ->
                if (!Files.isRegularFile(approvedArtifact, LinkOption.NOFOLLOW_LINKS)) {
                    throw DraftQueueException()
                }
            PendingArtifactState.UNMANAGED -> throw DraftQueueException()
            PendingArtifactState.REGULAR -> {
                betweenPendingObservationAndMove()
                moveApproved(pendingArtifact, approvedArtifact)
            }
        }
    }

    // ── artifact serialization ──────────────────────────────────────────────

    /**
     * The complete artifact as one compact JSON document: schema version,
     * the draft id the file will carry, the canonical-UTC creation instant,
     * the [LookupRequest] as submitted, the validated card as the *object*
     * [DraftResult.Success.cardJson] spells — a card that is not one JSON
     * object fails here, before any file exists — and the [DraftProvenance]
     * of the run that produced it (AC2).
     */
    private fun serializeArtifact(id: UUID, request: LookupRequest, draft: DraftResult.Success): ByteArray {
        val card = try {
            DomainJson.readDocument(draft.cardJson)
        } catch (@Suppress("SwallowedException") malformed: JacksonException) {
            null
        }
        if (card == null || !card.isObject) throw DraftQueueException()
        val artifact = DomainJson.mapper.createObjectNode()
        artifact.put(FIELD_SCHEMA_VERSION, SCHEMA_VERSION)
        artifact.put(FIELD_DRAFT_ID, id.toString())
        artifact.put(FIELD_CREATED_AT, CanonicalUtc.format(Instant.now()))
        artifact.set<JsonNode>(FIELD_REQUEST, DomainJson.mapper.valueToTree(request))
        artifact.set<JsonNode>(FIELD_CARD, card)
        artifact.set<JsonNode>(FIELD_PROVENANCE, DomainJson.mapper.valueToTree(draft.provenance))
        return DomainJson.mapper.writeValueAsBytes(artifact)
    }

    // ── the atomic write ────────────────────────────────────────────────────

    /**
     * Writes [artifact] to [temporary], then publishes it onto [target] with
     * the given [publish] move. Every failure after the temporary file exists
     * removes it, so no failed write leaves a stray temporary behind in the
     * queue (AC1).
     */
    private fun storeArtifact(temporary: Path, target: Path, artifact: ByteArray, publish: (Path, Path) -> Unit) {
        try {
            Files.write(temporary, artifact)
            if (existsNoFollow(target)) {
                // A uuid collision, effectively impossible: refuse rather
                // than overwrite an artifact the queue already holds.
                deleteQuietly(temporary)
                throw DraftQueueException()
            }
            publish(temporary, target)
        } catch (@Suppress("SwallowedException") failed: IOException) {
            deleteQuietly(temporary)
            throw DraftQueueException()
        }
    }

    /**
     * A fresh temporary file within the queue root, private from creation:
     * creating it is also the probe that proves the invoking account can
     * write the queue at all.
     */
    private fun createTemporaryFile(): Path =
        try {
            Files.createTempFile(root, TEMPORARY_FILE_PREFIX, TEMPORARY_FILE_SUFFIX, PRIVATE_FILE_ATTRIBUTES)
        } catch (@Suppress("SwallowedException") unwritable: IOException) {
            throw DraftQueueException()
        }

    // ── approval moves ──────────────────────────────────────────────────────

    private fun moveApproved(pendingArtifact: Path, approvedArtifact: Path) {
        // The queue is a two-state model: an artifact is pending *or*
        // approved, never both. A destination that already holds the id
        // while the pending file is present is a conflicting state, not a
        // repeat approval — reject it rather than let the move decide whose
        // bytes survive. A destination that already holds the id while the
        // pending file has gone is the winning side of a race this
        // invocation observed a moment ago: success (AC4). A symlink
        // standing in for the destination is unmanaged, so it conflicts.
        if (existsNoFollow(approvedArtifact)) {
            if (repeatApprovalSucceeded(pendingArtifact, approvedArtifact)) return
            throw DraftQueueException()
        }
        try {
            Files.move(pendingArtifact, approvedArtifact, StandardCopyOption.ATOMIC_MOVE, LinkOption.NOFOLLOW_LINKS)
        } catch (@Suppress("SwallowedException") alreadyApproved: FileAlreadyExistsException) {
            // A racing approval won the rename between the check above and
            // this move: success only when the pending file has gone and
            // the final file is the managed artifact (AC4).
            if (!repeatApprovalSucceeded(pendingArtifact, approvedArtifact)) throw DraftQueueException()
        } catch (@Suppress("SwallowedException") alreadyMoved: NoSuchFileException) {
            // The pending file vanished under this call — the same race seen
            // from the other side. Success on the same two conditions.
            if (!repeatApprovalSucceeded(pendingArtifact, approvedArtifact)) throw DraftQueueException()
        } catch (@Suppress("SwallowedException") failed: IOException) {
            throw DraftQueueException()
        }
    }

    /**
     * The condition under which a lost approval race still counts as a
     * repeat approval (AC4): the pending file is absent and the final file
     * is present as a regular, non-symlink artifact.
     */
    private fun repeatApprovalSucceeded(pendingArtifact: Path, approvedArtifact: Path): Boolean =
        stateOf(pendingArtifact) == PendingArtifactState.ABSENT &&
            Files.isRegularFile(approvedArtifact, LinkOption.NOFOLLOW_LINKS)

    /** The state of a queue-managed file path, decided without following symlinks. */
    private enum class PendingArtifactState {
        /** Nothing at the path: an unknown id unless the approved file is there. */
        ABSENT,

        /** A regular file: the artifact this queue manages. */
        REGULAR,

        /** Anything else at the path — a symlink, a directory: unmanaged. */
        UNMANAGED,
    }

    private fun stateOf(path: Path): PendingArtifactState =
        try {
            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (attributes.isRegularFile) PendingArtifactState.REGULAR else PendingArtifactState.UNMANAGED
        } catch (@Suppress("SwallowedException") missing: NoSuchFileException) {
            PendingArtifactState.ABSENT
        } catch (@Suppress("SwallowedException") unusable: IOException) {
            throw DraftQueueException()
        }

    // ── validation helpers ──────────────────────────────────────────────────

    /**
     * Verifies or creates one of the two queue subdirectories: it must be a
     * real, account-owned, private directory — a symlink, a file, a foreign
     * owner, or group/other permission bits all fail (AC5) — and a queue
     * that does not have it yet gets it created private.
     */
    private fun requirePrivateSubdirectory(path: Path, invokingUser: String) {
        if (existsNoFollow(path)) {
            rejectSymlink(path)
            if (!isDirectoryNoFollow(path)) throw DraftQueueException()
            if (ownerName(path) != invokingUser) throw DraftQueueException()
            requirePrivateDirectory(path)
            return
        }
        try {
            Files.createDirectory(path, PRIVATE_DIRECTORY_ATTRIBUTES)
        } catch (@Suppress("SwallowedException") alreadyThere: FileAlreadyExistsException) {
            // A concurrent validate created it; the checks below verify it.
        } catch (@Suppress("SwallowedException") failed: IOException) {
            throw DraftQueueException()
        }
        rejectSymlink(path)
        if (!isDirectoryNoFollow(path)) throw DraftQueueException()
        if (ownerName(path) != invokingUser) throw DraftQueueException()
        requirePrivateDirectory(path)
    }

    private fun createPrivateDirectory(path: Path) {
        try {
            Files.createDirectory(path, PRIVATE_DIRECTORY_ATTRIBUTES)
        } catch (@Suppress("SwallowedException") failed: IOException) {
            throw DraftQueueException()
        }
    }

    /**
     * A directory carries the queue's privacy exactly when its POSIX
     * permissions hold owner bits only: a filesystem without POSIX attribute
     * views cannot provide that privacy and is refused, and so is any
     * directory whose group or other bits let anyone else in (AC5).
     */
    private fun requirePrivateDirectory(path: Path) {
        requirePosixSupport(path)
        val permissions =
            try {
                Files.getPosixFilePermissions(path)
            } catch (@Suppress("SwallowedException") unreadable: IOException) {
                throw DraftQueueException()
            }
        if (permissions.any { it != PosixFilePermission.OWNER_READ && it != PosixFilePermission.OWNER_WRITE && it != PosixFilePermission.OWNER_EXECUTE }) {
            throw DraftQueueException()
        }
    }

    /**
     * Proves the layout supports the atomic moves [enqueue] and [approve]
     * perform: an atomic move only ever crosses one storage pool, so each
     * probe creates a temporary file within the queue root — which also
     * proves the invoking account can write the queue — and moves it
     * atomically into the target directory. A split layout, a pool without
     * atomic moves, or an unwritable directory all fail here (AC5). Both
     * probe files are removed whatever the outcome, so the probe leaves no
     * artifact behind (AC1).
     */
    private fun probeAtomicMoveSupport() {
        probeMoveInto(pendingDirectory())
        probeMoveInto(approvedDirectory())
    }

    private fun probeMoveInto(directory: Path) {
        val temporary = createTemporaryFile()
        val probe = directory.resolve(temporary.fileName.toString())
        try {
            Files.move(temporary, probe, StandardCopyOption.ATOMIC_MOVE, LinkOption.NOFOLLOW_LINKS)
        } catch (@Suppress("SwallowedException") unsupported: IOException) {
            throw DraftQueueException()
        } finally {
            deleteQuietly(probe)
            deleteQuietly(temporary)
        }
    }

    /**
     * The queue's real location: its real path when the root exists, and
     * otherwise the real path of the nearest existing ancestor with the
     * unresolved missing suffix appended. An alias above the immediate
     * parent can hide the real location of a queue that does not exist yet
     * — a workspace symlink under an existing checkout subdirectory keeps
     * the lexical path outside the checkout while the real parent sits
     * inside it — so the containment check runs against this resolved
     * location before [validate] creates anything (AC5). A real
     * path that cannot be resolved fails closed, never falls back to the
     * lexical path.
     */
    private fun resolvedLocation(): Path {
        if (existsNoFollow(root)) return realPath(root)
        val ancestor = nearestExistingAncestor(root) ?: throw DraftQueueException()
        return realPath(ancestor).resolve(ancestor.relativize(root)).normalize()
    }

    /**
     * True when the queue's resolved location sits inside any checkout this
     * process could belong to: it is compared against each discovered
     * checkout's *real* root for equality or containment (AC5).
     */
    private fun isInsideCheckout(resolved: Path): Boolean =
        checkoutRoots().any { checkout ->
            val real = realPath(checkout)
            resolved == real || resolved.startsWith(real)
        }

    /**
     * Checks the configured parent path in traversal order (AC5). A peer
     * can replace an alias in a shared directory even when its target is
     * private. Inspect each link's own owner and expand its target one
     * component at a time so chained aliases receive the same checks.
     * A sticky directory is safe here because each entry it contains on
     * the path must also be owned by the invoking account or root.
     */
    private fun requireControlledAncestors(invokingUser: String) {
        val parent = root.parent ?: return
        val components = ArrayDeque(parent.toList())
        var directory = checkNotNull(parent.root)
        var entry = directory
        var followedLinks = 0
        try {
            while (true) {
                val attributes = Files.readAttributes(entry, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                val owner = attributes.owner().name
                if (owner != invokingUser && owner != SUPERUSER) throw DraftQueueException()

                if (attributes.isSymbolicLink) {
                    if (++followedLinks > MAX_ANCESTOR_LINKS) throw DraftQueueException()
                    val target = Files.readSymbolicLink(entry)
                    // Relative targets start in the directory that holds the link.
                    directory = target.root ?: directory
                    components.addAll(0, target.toList())
                } else {
                    if (!attributes.isDirectory) throw DraftQueueException()
                    requireStableDirectory(entry, attributes.permissions())
                    // Handle ".." only after checking the directory it traverses.
                    directory = entry.normalize()
                }

                if (components.isEmpty()) return
                entry = directory.resolve(components.removeFirst())
            }
        } catch (@Suppress("SwallowedException") unreadable: IOException) {
            throw DraftQueueException()
        } catch (@Suppress("SwallowedException") unsupported: UnsupportedOperationException) {
            throw DraftQueueException()
        }
    }

    /**
     * True when the invoking account keeps [path]'s directory entries in
     * place: no group or other write bits at all, or the sticky bit
     * restricting entry removal to each entry's owner (AC5).
     */
    private fun requireStableDirectory(path: Path, permissions: Set<PosixFilePermission>) {
        val sharedWritable =
            permissions.contains(PosixFilePermission.GROUP_WRITE) ||
                permissions.contains(PosixFilePermission.OTHERS_WRITE)
        if (!sharedWritable) return
        if (!isStickyDirectory(path)) throw DraftQueueException()
    }

    /**
     * True when [path] carries the POSIX sticky bit. The `unix:mode`
     * attribute reports the raw file mode, so the sticky bit is the `0o1000`
     * bit of [STICKY_BIT]; a provider that cannot report it fails closed.
     */
    private fun isStickyDirectory(path: Path): Boolean {
        val mode =
            try {
                Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS)
            } catch (@Suppress("SwallowedException") unreadable: IOException) {
                throw DraftQueueException()
            } catch (@Suppress("SwallowedException") unsupported: RuntimeException) {
                throw DraftQueueException()
            }
        val modeBits = (mode as? Number)?.toLong() ?: throw DraftQueueException()
        return (modeBits and STICKY_BIT.toLong()) != 0L
    }

    /**
     * Every checkout this process could place the queue inside: the
     * ancestries of this class's code-source directory and of the process
     * working directory, each searched independently for the nearest
     * directory containing a `.git` entry. An installed jar has a valid
     * code source with no enclosing checkout, so a single-ancestry search
     * would disable the containment check when that jar runs from inside a
     * checkout (AC5). When neither ancestry locates a checkout, the
     * containment check simply passes.
     */
    private fun checkoutRoots(): List<Path> =
        listOfNotNull(codeSourceDirectory(), workingDirectory())
            .distinct()
            .mapNotNull { checkoutRootAbove(it) }
            .distinct()

    /**
     * The code-source search start: this class's own code-source location —
     * or the caller-presented [codeSource] — whose directory is taken when
     * the location is a file, as in a packaged jar. A location that carries
     * none, or cannot be read as a path, contributes no start.
     */
    private fun codeSourceDirectory(): Path? {
        val start =
            codeSource
                ?: runCatching {
                    DraftReviewQueue::class.java.protectionDomain?.codeSource?.location?.let { Paths.get(it.toURI()) }
                }.getOrNull()
                ?: return null
        return runCatching {
            if (Files.isRegularFile(start)) start.parent else start
        }.getOrNull()
    }

    private fun workingDirectory(): Path? =
        runCatching { Paths.get("").toAbsolutePath().normalize() }.getOrNull()

    /**
     * The nearest ancestor — at most [MAX_CHECKOUT_HOPS] up — of [start]
     * that contains a `.git` entry, or null when the ancestry holds none.
     */
    private fun checkoutRootAbove(start: Path): Path? {
        var current: Path? = start
        var hops = 0
        while (current != null && hops < MAX_CHECKOUT_HOPS) {
            if (existsNoFollow(current.resolve(GIT_MARKER))) return current
            current = current.parent
            hops++
        }
        return null
    }

    // ── filesystem primitives ───────────────────────────────────────────────

    /**
     * The queue's privacy rests on POSIX permission bits, so a path whose
     * provider offers no POSIX attribute view cannot host the queue and is
     * refused before anything is created (AC5).
     */
    private fun requirePosixSupport(path: Path) {
        if (Files.getFileAttributeView(path, PosixFileAttributeView::class.java) == null) {
            throw DraftQueueException()
        }
    }

    private fun existsNoFollow(path: Path): Boolean = Files.exists(path, LinkOption.NOFOLLOW_LINKS)

    private fun rejectSymlink(path: Path) {
        if (Files.isSymbolicLink(path)) throw DraftQueueException()
    }

    private fun realPath(path: Path): Path =
        try {
            path.toRealPath()
        } catch (@Suppress("SwallowedException") gone: IOException) {
            throw DraftQueueException()
        }

    private fun isDirectoryNoFollow(path: Path): Boolean =
        try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isDirectory
        } catch (@Suppress("SwallowedException") gone: IOException) {
            false
        }

    private fun ownerName(path: Path): String? =
        try {
            Files.getOwner(path).name
        } catch (@Suppress("SwallowedException") unknown: IOException) {
            null
        } catch (@Suppress("SwallowedException") unsupported: UnsupportedOperationException) {
            null
        }

    private fun nearestExistingAncestor(path: Path): Path? {
        var candidate = path.parent
        while (candidate != null) {
            if (existsNoFollow(candidate)) return candidate
            candidate = candidate.parent
        }
        return null
    }

    private fun deleteQuietly(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (@Suppress("SwallowedException") stuck: IOException) {
            Unit
        }
    }

    private fun pendingDirectory(): Path = root.resolve(PENDING_DIRECTORY)

    private fun approvedDirectory(): Path = root.resolve(APPROVED_DIRECTORY)

    private fun artifactName(id: UUID): String = "$id.json"

    private companion object {
        private const val PENDING_DIRECTORY = "pending"
        private const val APPROVED_DIRECTORY = "approved"
        private const val TEMPORARY_FILE_PREFIX = ".draft-"
        private const val TEMPORARY_FILE_SUFFIX = ".tmp"
        private const val SCHEMA_VERSION = 1
        private const val SUPERUSER = "root"

        /** The POSIX sticky bit (`0o1000`) inside the raw file mode the `unix:mode` attribute reports. */
        private const val STICKY_BIT = 0x200
        private const val GIT_MARKER = ".git"
        private const val MAX_CHECKOUT_HOPS = 64
        private const val MAX_ANCESTOR_LINKS = 40

        private const val FIELD_SCHEMA_VERSION = "schemaVersion"
        private const val FIELD_DRAFT_ID = "draftId"
        private const val FIELD_CREATED_AT = "createdAt"
        private const val FIELD_REQUEST = "request"
        private const val FIELD_CARD = "card"
        private const val FIELD_PROVENANCE = "provenance"

        private val PRIVATE_DIRECTORY_PERMISSIONS: Set<PosixFilePermission> =
            PosixFilePermissions.fromString("rwx------")

        private val PRIVATE_FILE_PERMISSIONS: Set<PosixFilePermission> = PosixFilePermissions.fromString("rw-------")

        /**
         * The create attributes that make a new directory `rwx------` and a
         * new file `rw-------` at creation, so the umask never gets the
         * chance to widen them first.
         */
        private val PRIVATE_DIRECTORY_ATTRIBUTES: FileAttribute<Set<PosixFilePermission>> =
            PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY_PERMISSIONS)

        private val PRIVATE_FILE_ATTRIBUTES: FileAttribute<Set<PosixFilePermission>> =
            PosixFilePermissions.asFileAttribute(PRIVATE_FILE_PERMISSIONS)
    }
}
