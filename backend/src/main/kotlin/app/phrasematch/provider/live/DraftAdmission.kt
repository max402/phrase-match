package app.phrasematch.provider.live

import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.InvalidPathException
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
     * A [lockPath] whose container or lock file exists but is not private to
     * this OS account — a symlink at either managed path, a container another
     * user owns or that group or other may access, anything other than a
     * 0700-directory holding a plain 0600 file — is
     * [Acquisition.Unavailable], and so is any path the filesystem refuses.
     * The check runs before the file is opened, so a foreign world-writable
     * lock file is never locked through, nor its mode rewritten.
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

            // Canonicalize before reserving so same-JVM attempts collide on one
            // key however differently their paths were spelled.
            val key = try {
                lockPath.toAbsolutePath().normalize().toFile().canonicalPath
            } catch (_: IOException) {
                return Acquisition.Unavailable
            } catch (_: InvalidPathException) {
                return Acquisition.Unavailable
            }

            // The process-wide reservation is taken before any channel opens on
            // this file, so a second attempt inside this JVM never opens, and
            // above all never closes, a channel whose death would drop the
            // first holder's lock.
            val token = Any()
            if (reservations.putIfAbsent(key, token) != null) return Acquisition.Busy

            var channel: FileChannel? = null
            var leased = false
            try {
                val opened = openLockChannel() ?: return Acquisition.Unavailable
                channel = opened
                // Both faces of "someone else holds it" answer Busy: the null
                // tryLock result and an overlapping-lock refusal.
                val lock = try {
                    opened.tryLock(0, Long.MAX_VALUE, false)
                } catch (_: OverlappingFileLockException) {
                    null
                } ?: return Acquisition.Busy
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
     * own directory is accepted: a symlink, a foreign owner, or any access bit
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
        return isOwnedByCaller(attrs.owner().name) && attrs.permissions() == DIR_MODE
    }

    /**
     * Opens the channel the lock hangs on. A missing file is created 0600; an
     * existing one is accepted only as this account's own plain private file,
     * checked before the open rather than fixed after it.
     */
    private fun openLockChannel(): FileChannel? {
        if (Files.notExists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
            val created = try {
                FileChannel.open(
                    lockPath,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE_NEW,
                    LinkOption.NOFOLLOW_LINKS,
                )
            } catch (_: FileAlreadyExistsException) {
                null
            } catch (_: IOException) {
                return null
            } catch (_: RuntimeException) {
                return null
            }
            if (created != null) {
                // The file is ours by right of creation; force 0600 past the
                // umask before anyone else can see it.
                try {
                    Files.setPosixFilePermissions(lockPath, LOCK_MODE)
                } catch (e: IOException) {
                    closeQuietly(created)
                    throw e
                } catch (_: RuntimeException) {
                    closeQuietly(created)
                    throw UnusableLockPath()
                }
                return created
            }
        }
        return if (lockFileIsSafe()) {
            try {
                FileChannel.open(lockPath, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                null
            }
        } else {
            null
        }
    }

    private fun lockFileIsSafe(): Boolean {
        if (Files.isSymbolicLink(lockPath)) return false
        if (!Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS)) return false
        val attrs = posixAttributes(lockPath) ?: return false
        return isOwnedByCaller(attrs.owner().name) && attrs.permissions() == LOCK_MODE
    }

    private fun posixAttributes(path: Path): java.nio.file.attribute.PosixFileAttributes? =
        try {
            Files.getFileAttributeView(path, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)?.readAttributes()
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }

    private fun isOwnedByCaller(ownerName: String): Boolean =
        ownerName.equals(System.getProperty("user.name"), ignoreCase = true)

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

    /** Marker for "the path exists but this JVM cannot use it"; never surfaces as an outcome. */
    private class UnusableLockPath : IOException()

    companion object {
        private const val DIR_NAME = ".phrasematch-draft"
        private const val FILE_NAME = "draft.lock"
        private val DIR_MODE: Set<PosixFilePermission> = PosixFilePermissions.fromString("rwx------")
        private val LOCK_MODE: Set<PosixFilePermission> = PosixFilePermissions.fromString("rw-------")

        /** Canonical lock path -> the token of the attempt holding it in this JVM. */
        private val reservations = ConcurrentHashMap<String, Any>()

        /**
         * The admission for the OS account running this process, at
         * `<user.home>/.phrasematch-draft/draft.lock`. Touches no filesystem
         * path until the returned instance's [tryAcquire].
         */
        fun forCurrentUser(): DraftAdmission = DraftAdmission(
            try {
                Paths.get(System.getProperty("user.home", ""), DIR_NAME, FILE_NAME)
            } catch (_: InvalidPathException) {
                DraftAdmission.UNUSABLE_PATH
            },
        )

        private val UNUSABLE_PATH: Path = Paths.get(System.getProperty("java.io.tmpdir", "."), "phrasematch-draft-unusable")
    }
}
