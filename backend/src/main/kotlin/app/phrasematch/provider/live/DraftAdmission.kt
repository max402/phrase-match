package app.phrasematch.provider.live

import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * T-018: the single local draft attempt, enforced outside this JVM.
 *
 * Each explicit command invocation starts its own Boot JAR process (#90), so a
 * JVM-only guard cannot keep two separately launched attempts from overlapping
 * on the owner's runtime. Admission is therefore an exclusive, nonblocking
 * [FileChannel.tryLock] on one persistent lock file per OS account,
 * `<user.home>/.phrasematch-draft/draft.lock` — independent of the review
 * queue, the endpoint, and the model, and deliberately not server-wide
 * coordination.
 *
 * The lock file is never written and never deleted: it exists only to hang an
 * advisory lock on. A crashed holder costs nothing, because the OS drops the
 * lock when the holder's last file descriptor closes.
 *
 * Outcomes are fixed [Acquisition] values. No path, exception, or message ever
 * crosses [tryAcquire], so a refused or failed attempt cannot leak filesystem
 * layout into logs or user-visible errors.
 */
internal class DraftAdmission(private val lockPath: Path) {

    /** The typed outcome of one nonblocking admission attempt. */
    sealed interface Acquisition {
        /** The lease is held; closing it releases the lock, the channel, and the in-process reservation. */
        data class Acquired(val lease: AutoCloseable) : Acquisition

        /** Something else holds the attempt lock right now; retry later. */
        data object Busy : Acquisition

        /** The caller's thread was (or became) interrupted; its interrupt flag stays set. */
        data object Interrupted : Acquisition

        /** The lock path is unsafe or unusable; admission is refused outright. */
        data object Unavailable : Acquisition
    }

    /**
     * Tries to hold the owner's draft-attempt lock without waiting. Contention
     * answers immediately: an overlapping lock and a null tryLock result are
     * both [Acquisition.Busy].
     *
     * Once the container has been validated it is resolved with
     * [toRealPath] and the lock basename appended; that one managed path
     * keys the in-process reservation and is the only path any channel is
     * opened on. Aliased spellings of the same file therefore collide on the
     * same reservation and never open — above all never close — a second
     * channel whose death would drop the held lock.
     *
     * A [lockPath] whose container or lock file exists but is not private to
     * this OS account — a symlink at either managed path, a container another
     * uid owns or that group or other may access, anything other than a
     * 0700-directory holding a plain 0600 file — is
     * [Acquisition.Unavailable], and so is any path the filesystem refuses.
     * Ownership is decided by comparing the filesystem owner uid with the uid
     * the operating system reports for this process, never by the mutable
     * `user.name` property. The check runs before the file is opened, so a
     * foreign world-writable lock file is never locked through, nor its mode
     * rewritten.
     *
     * Filesystem access starts here: [forCurrentUser] resolves nothing beyond
     * the `user.home` property, so constructing an admission never touches the
     * disk.
     *
     * @return [Acquisition.Acquired] holding the lease, [Acquisition.Busy] on
     * contention, [Acquisition.Interrupted] with the interrupt flag set, or
     * [Acquisition.Unavailable].
     */
    fun tryAcquire(): Acquisition {
        if (Thread.currentThread().isInterrupted()) {
            Thread.currentThread().interrupt()
            return Acquisition.Interrupted
        }
        val container = lockPath.parent ?: return Acquisition.Unavailable
        try {
            if (!containerIsSafe(container)) return Acquisition.Unavailable
            if (Files.isSymbolicLink(lockPath)) return Acquisition.Unavailable

            // One canonical spelling for both the reservation and every
            // channel operation: lexical normalization alone can name two
            // different keys for paths the OS resolves to the same file, and
            // a second channel opened under a second key would take the
            // holder's OS lock down with its own close.
            val managed = try {
                container.toRealPath().resolve(lockPath.fileName.toString())
            } catch (_: IOException) {
                return Acquisition.Unavailable
            } catch (_: InvalidPathException) {
                return Acquisition.Unavailable
            }

            // The process-wide reservation is taken before any channel opens on
            // this file, so a second attempt inside this JVM never opens, and
            // above all never closes, a channel whose death would drop the
            // first holder's lock.
            val key = managed.toString()
            val token = Any()
            if (reservations.putIfAbsent(key, token) != null) return Acquisition.Busy

            var channel: FileChannel? = null
            var leased = false
            try {
                val opened = openLockChannel(managed) ?: return Acquisition.Unavailable
                channel = opened
                // tryLock does not consult the interrupt flag itself, so it is
                // checked on both sides of it: an interrupt that arrived
                // during the filesystem work must not be published as a lease.
                if (Thread.currentThread().isInterrupted()) return Acquisition.Interrupted
                // Both faces of "someone else holds it" answer Busy: the null
                // tryLock result and an overlapping-lock refusal.
                val lock = try {
                    opened.tryLock(0, Long.MAX_VALUE, false)
                } catch (_: OverlappingFileLockException) {
                    null
                } ?: return Acquisition.Busy
                if (Thread.currentThread().isInterrupted()) {
                    // Hand the lock straight back; the failed-acquisition
                    // cleanup below drops the channel and the reservation, and
                    // the interrupt flag stays set for the caller.
                    try {
                        lock.release()
                    } catch (_: OverlappingFileLockException) {
                    } catch (_: IOException) {
                    }
                    return Acquisition.Interrupted
                }
                leased = true
                return Acquisition.Acquired(Lease(lock, opened, key, token))
            } catch (_: ClosedByInterruptException) {
                Thread.currentThread().interrupt()
                return Acquisition.Interrupted
            } catch (_: IOException) {
                return Acquisition.Unavailable
            } catch (_: RuntimeException) {
                return Acquisition.Unavailable
            } finally {
                if (!leased) {
                    channel?.let { closeQuietly(it) }
                    reservations.remove(key, token)
                }
            }
        } catch (_: IOException) {
            return Acquisition.Unavailable
        } catch (_: RuntimeException) {
            return Acquisition.Unavailable
        }
    }

    /**
     * The lock file's container, created 0700 if missing. Only this account's
     * own directory is accepted: a symlink, a foreign uid, or any access bit
     * for group or other is a refusal, never a repair — an unsafe path is
     * someone else's file until its owner says otherwise.
     */
    private fun containerIsSafe(container: Path): Boolean {
        if (Files.isSymbolicLink(container)) return false
        if (!Files.isDirectory(container, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.exists(container, LinkOption.NOFOLLOW_LINKS)) return false
            val created = try {
                Files.createDirectory(container, PosixFilePermissions.asFileAttribute(DIR_MODE))
                true
            } catch (_: FileAlreadyExistsException) {
                false
            } catch (_: IOException) {
                return false
            } catch (_: RuntimeException) {
                return false
            }
            if (created) {
                // mkdir(2) is umask-filtered; set the mode outright so a
                // permissive umask cannot leave the managed directory open.
                try {
                    Files.setPosixFilePermissions(container, DIR_MODE)
                } catch (_: IOException) {
                    return false
                } catch (_: RuntimeException) {
                    return false
                }
            }
        }
        val attrs = posixAttributes(container) ?: return false
        return isOwnedByCaller(container) && attrs.permissions() == DIR_MODE
    }

    /**
     * Opens the channel the lock hangs on. A missing file is created with the
     * 0600 mode asked for at the open itself — never world-readable in a gap
     * before a later chmod — and both a created and an existing file are
     * accepted only as this account's own plain private file.
     */
    private fun openLockChannel(managed: Path): FileChannel? {
        if (Files.notExists(managed, LinkOption.NOFOLLOW_LINKS)) {
            val created = try {
                FileChannel.open(
                    managed,
                    setOf(
                        StandardOpenOption.READ,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.CREATE_NEW,
                        LinkOption.NOFOLLOW_LINKS,
                    ),
                    PosixFilePermissions.asFileAttribute(LOCK_MODE),
                )
            } catch (_: FileAlreadyExistsException) {
                null
            } catch (_: IOException) {
                return null
            } catch (_: RuntimeException) {
                return null
            }
            if (created != null) {
                // Right of creation is not proof: the file must read back as
                // this account's own plain 0600 file before it may carry a
                // lease, and it is never chmodded into shape behind that check.
                if (!lockFileIsSafe(managed)) {
                    closeQuietly(created)
                    return null
                }
                return created
            }
        }
        return if (lockFileIsSafe(managed)) {
            try {
                FileChannel.open(managed, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                null
            }
        } else {
            null
        }
    }

    private fun lockFileIsSafe(managed: Path): Boolean {
        if (Files.isSymbolicLink(managed)) return false
        if (!Files.isRegularFile(managed, LinkOption.NOFOLLOW_LINKS)) return false
        val attrs = posixAttributes(managed) ?: return false
        return isOwnedByCaller(managed) && attrs.permissions() == LOCK_MODE
    }

    private fun posixAttributes(path: Path): java.nio.file.attribute.PosixFileAttributes? =
        try {
            Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)?.readAttributes()
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }

    /**
     * POSIX uid equality. `user.name` is a mutable JVM property and case
     * folding conflates distinct account names, so ownership is verified
     * against the uid the operating system reports for this process; a path
     * whose uid cannot be read, or a runtime that cannot report this
     * process's uid, is not verifiable and fails closed.
     */
    private fun isOwnedByCaller(path: Path): Boolean {
        val callerUid = PROCESS_UID ?: return false
        val ownerUid = try {
            (Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS) as? Number)?.toLong()
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: RuntimeException) {
            null
        }
        return ownerUid != null && ownerUid == callerUid
    }

    private fun closeQuietly(channel: FileChannel?) {
        if (channel == null) return
        try {
            channel.close()
        } catch (_: IOException) {
        } catch (_: RuntimeException) {
        }
    }

    /**
     * One held attempt. Close releases the file lock, closes the channel, and
     * drops this lease's in-process reservation, in that order; it is
     * idempotent, and a failure at any step never keeps the reservation off
     * the map, so a later invocation can still get in.
     */
    private class Lease(
        private val lock: FileLock,
        private val channel: FileChannel,
        private val key: String,
        private val token: Any,
    ) : AutoCloseable {
        private val closed = AtomicBoolean()

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                try {
                    lock.release()
                } catch (_: OverlappingFileLockException) {
                } catch (_: ClosedByInterruptException) {
                    Thread.currentThread().interrupt()
                } catch (_: IOException) {
                }
            } finally {
                try {
                    channel.close()
                } catch (_: IOException) {
                } catch (_: RuntimeException) {
                }
                reservations.remove(key, token)
            }
        }
    }

    companion object {
        private const val DIR_NAME = ".phrasematch-draft"
        private const val FILE_NAME = "draft.lock"
        private val DIR_MODE: Set<PosixFilePermission> = PosixFilePermissions.fromString("rwx------")
        private val LOCK_MODE: Set<PosixFilePermission> = PosixFilePermissions.fromString("rw-------")

        /** Canonical lock path -> the token of the attempt holding it in this JVM. */
        private val reservations = ConcurrentHashMap<String, Any>()

        /**
         * The POSIX uid of the account running this process, asked of the
         * operating system through `com.sun.security.auth.module.UnixSystem`
         * rather than trusted to the mutable `user.name` property. Null when
         * the uid cannot be verified, which makes every ownership check
         * unverifiable and admission fail closed.
         */
        private val PROCESS_UID: Long? = try {
            val systemClass = Class.forName("com.sun.security.auth.module.UnixSystem")
            val system = systemClass.getDeclaredConstructor().newInstance()
            (systemClass.getMethod("getUid").invoke(system) as Long).takeIf { it >= 0L }
        } catch (_: ReflectiveOperationException) {
            null
        }

        /**
         * The admission for the OS account running this process, at
         * `<user.home>/.phrasematch-draft/draft.lock`. Only a nonblank,
         * spellable, absolute `user.home` is accepted: an unusable one maps
         * to a parentless stand-in path that [tryAcquire] rejects before any
         * filesystem access, never to a lock under the working directory or a
         * temporary one. Touches no filesystem path until the returned
         * instance's [tryAcquire].
         */
        fun forCurrentUser(): DraftAdmission = try {
            val home = Paths.get(System.getProperty("user.home", ""))
            if (home.isAbsolute) {
                DraftAdmission(home.resolve(DIR_NAME).resolve(FILE_NAME))
            } else {
                DraftAdmission(UNUSABLE_PATH)
            }
        } catch (_: InvalidPathException) {
            DraftAdmission(UNUSABLE_PATH)
        }

        /** Parentless stand-in for an unusable `user.home`; [tryAcquire] refuses it untouched. */
        private val UNUSABLE_PATH: Path = Paths.get("phrasematch-draft-unusable")
    }
}
