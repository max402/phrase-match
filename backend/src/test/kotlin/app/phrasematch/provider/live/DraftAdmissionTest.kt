package app.phrasematch.provider.live

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

/**
 * T-018's suite: one local draft attempt per OS account, enforced with an
 * exclusive nonblocking file lock instead of a JVM-only guard.
 *
 * Nothing here reaches the network or a database — no Spring context, no
 * Testcontainers, only a temporary private directory and child JVMs launched
 * from this JVM's own [java.home] with [DraftAdmissionProcessProbe] on the
 * classpath. Cross-process synchronization is signal-based: the parent never
 * probes contention until the child has printed `acquired`.
 */
class DraftAdmissionTest {

    @TempDir
    lateinit var temp: Path

    private val containerName = "owner-lock"
    private val lockFileName = "draft.lock"

    // ── acceptance: two JVMs, one lock (AC1, AC3, AC4) ──────────────────────

    @Test
    @Timeout(120)
    fun `a second JVM cannot hold the lease another JVM already holds, and gets in after it exits`() {
        val container = privateDirectory(containerName)
        val lockFile = container.resolve(lockFileName)

        val holder = startProbe(lockFile)
        try {
            // Contention is only tested once the holder has announced its lease.
            assertEquals(
                "acquired",
                signalLine(holder),
                "the holder probe must announce its lease before anything probes contention",
            )

            // The challenger starts only now: its answer is about the held
            // lock, not about a fresh lock file mid-creation in some other
            // process.
            val challenger = startProbe(lockFile)
            try {
                assertEquals(
                    "busy",
                    signalLine(challenger),
                    "a third JVM probing the same held lock must report contention the same way",
                )
            } finally {
                endProcess(challenger)
            }

            val start = System.nanoTime()
            val fromTestJvm = DraftAdmission(lockFile).tryAcquire()
            val elapsedNanos = System.nanoTime() - start
            assertEquals(
                DraftAdmission.Acquisition.Busy,
                fromTestJvm,
                "this JVM must be refused while the holder JVM keeps the lease on the same path (AC1)",
            )
            assertTrue(
                elapsedNanos < TimeUnit.SECONDS.toNanos(5),
                "contention must answer immediately, took ${elapsedNanos / 1_000_000} ms (AC3)",
            )

            // EOF on its stdin ends the holder probe; process exit drops the OS lock.
            holder.outputStream.close()
            assertTrue(holder.waitFor(30, TimeUnit.SECONDS), "the holder probe must exit on stdin EOF")
            assertEquals(0, holder.exitValue(), "the holder must exit cleanly after closing its lease")

            // AC4 after holder-process exit, and recovery after this JVM's own
            // failed attempts: the Busy answer above left no channel open and
            // no reservation behind.
            val reacquired = checkNotNull(pollUntilAcquired(lockFile)) {
                "the next invocation must get in after the holder process exited"
            }
            assertEquals("rwx------", permissions(container), "the lock ran through the persistent private directory")
            assertEquals("rw-------", permissions(lockFile), "the same persistent lock file served every process")
            assertEquals(0L, Files.size(lockFile), "the lock file is only a lock handle: it stays empty")
            reacquired.lease.close()
        } finally {
            endProcess(holder)
        }
    }

    // ── acceptance: same-JVM attempts (AC2, AC3) ────────────────────────────

    @Test
    @Timeout(30)
    fun `a second instance in the same JVM is refused without releasing the first lease`() {
        val lockFile = privateDirectory(containerName).resolve(lockFileName)

        val first = DraftAdmission(lockFile).tryAcquire() as DraftAdmission.Acquisition.Acquired

        val start = System.nanoTime()
        val contention = DraftAdmission(lockFile).tryAcquire()
        val elapsedNanos = System.nanoTime() - start
        assertEquals(
            DraftAdmission.Acquisition.Busy,
            contention,
            "a second instance on the same path in this JVM must be refused, not nested (AC2)",
        )
        assertTrue(
            elapsedNanos < TimeUnit.SECONDS.toNanos(5),
            "the in-process refusal must answer immediately, took ${elapsedNanos / 1_000_000} ms (AC3)",
        )
        assertEquals(
            DraftAdmission.Acquisition.Busy,
            DraftAdmission(lockFile).tryAcquire(),
            "the refused attempt must not have taken the reservation: only the first lease holds the path",
        )

        first.lease.close()
        val afterRelease = DraftAdmission(lockFile).tryAcquire()
        assertTrue(afterRelease is DraftAdmission.Acquisition.Acquired, "the next attempt must get in once the first lease is closed")
        (afterRelease as DraftAdmission.Acquisition.Acquired).lease.close()
    }

    @Test
    @Timeout(30)
    fun `the same instance reacquires its own lock after close, and close is idempotent`() {
        val lockFile = privateDirectory(containerName).resolve(lockFileName)
        val admission = DraftAdmission(lockFile)

        val first = admission.tryAcquire() as DraftAdmission.Acquisition.Acquired
        assertEquals(
            DraftAdmission.Acquisition.Busy,
            admission.tryAcquire(),
            "re-entering on the same instance is contention too, never a second lease",
        )

        first.lease.close()
        first.lease.close() // idempotent: a second close changes nothing and throws nothing

        val second = admission.tryAcquire()
        assertTrue(second is DraftAdmission.Acquisition.Acquired, "closing a lease must free the path for the next attempt (AC4)")
        (second as DraftAdmission.Acquisition.Acquired).lease.close()

        assertTrue(Files.exists(lockFile), "release drops the lock, never the persistent file")
        assertEquals(0L, Files.size(lockFile), "the lock file stays empty across acquire and release")
    }

    // ── acceptance: interruption and unsafe paths (AC5) ──────────────────────

    @Test
    @Timeout(30)
    fun `an interrupted caller gets Interrupted with its flag still set`() {
        val lockFile = temp.resolve("untouched").resolve(lockFileName)

        Thread.currentThread().interrupt()
        try {
            val result = DraftAdmission(lockFile).tryAcquire()
            assertEquals(
                DraftAdmission.Acquisition.Interrupted,
                result,
                "an already-interrupted caller must get the typed interruption outcome",
            )
            assertTrue(Thread.interrupted(), "the interrupt flag must survive the call, not be swallowed")
            assertFalse(Files.exists(lockFile.parent), "an interrupted attempt must not touch the filesystem")
            assertNoPathLeakage(result)
        } finally {
            Thread.interrupted() // leave the test thread clean either way
        }
    }

    @Test
    @Timeout(30)
    fun `a symlink at either managed path is refused, not followed`() {
        val elsewhere = privateDirectory("symlink-target")
        val realFile = Files.createFile(elsewhere.resolve("real.lock"))

        val symlinkedFile = privateDirectory("symlinked-file").resolve(lockFileName)
        Files.createSymbolicLink(symlinkedFile, realFile)
        val atFile = DraftAdmission(symlinkedFile).tryAcquire()
        assertEquals(DraftAdmission.Acquisition.Unavailable, atFile, "a symlink at the lock path must be refused (AC5)")
        assertEquals(0L, Files.size(realFile), "refusal must not have written anything through the link to the target")
        assertNoPathLeakage(atFile)

        val dangling = privateDirectory("dangling-link").resolve(lockFileName)
        Files.createSymbolicLink(dangling, temp.resolve("nowhere"))
        assertEquals(
            DraftAdmission.Acquisition.Unavailable,
            DraftAdmission(dangling).tryAcquire(),
            "a dangling symlink is not a fresh lock file waiting to be created",
        )

        val realContainer = privateDirectory("real-container")
        val linkedContainer = temp.resolve("symlinked-container")
        Files.createSymbolicLink(linkedContainer, realContainer)
        val atContainer = DraftAdmission(linkedContainer.resolve(lockFileName)).tryAcquire()
        assertEquals(
            DraftAdmission.Acquisition.Unavailable,
            atContainer,
            "a symlink at the managed container path must be refused too",
        )
        assertFalse(Files.exists(realContainer.resolve(lockFileName)), "refusal must not create anything through the linked container")
        assertNoPathLeakage(atContainer)
    }

    @Test
    @Timeout(30)
    fun `a container or lock file that is not private to the owner is refused`() {
        // A container with group/other access is not owner-controlled: refused
        // outright, and left exactly as its mode asked — never locked through,
        // never chmodded behind its owner's back.
        val openDir = privateDirectory("open-dir").also { setPermissions(it, "rwxr-xr-x") }
        val refused = DraftAdmission(openDir.resolve(lockFileName)).tryAcquire()
        assertEquals(DraftAdmission.Acquisition.Unavailable, refused, "a group- or world-accessible container fails closed (AC5)")
        assertEquals("rwxr-xr-x", permissions(openDir), "a refused unsafe path must be left as found, not silently repaired")
        assertNoPathLeakage(refused)

        // A failed admission leaves nothing behind: once the mode is safe, the
        // very next attempt on the same path gets in.
        setPermissions(openDir, "rwx------")
        val rescued = DraftAdmission(openDir.resolve(lockFileName)).tryAcquire()
        assertTrue(rescued is DraftAdmission.Acquisition.Acquired, "a failed admission must leave no reservation or channel behind")
        (rescued as DraftAdmission.Acquisition.Acquired).lease.close()

        val modeDir = privateDirectory("mode-dir")
        val groupReadable = Files.createFile(modeDir.resolve(lockFileName))
        setPermissions(groupReadable, "rw-r--r--")
        val fileRefused = DraftAdmission(groupReadable).tryAcquire()
        assertEquals(DraftAdmission.Acquisition.Unavailable, fileRefused, "a non-private lock file fails closed (AC5)")
        assertEquals("rw-r--r--", permissions(groupReadable), "the foreign-mode lock file must be left as found")
        assertNoPathLeakage(fileRefused)

        val dirAsLock = privateDirectory("dir-lock").resolve(lockFileName)
        Files.createDirectory(dirAsLock)
        assertEquals(
            DraftAdmission.Acquisition.Unavailable,
            DraftAdmission(dirAsLock).tryAcquire(),
            "anything other than a regular file at the lock path fails closed",
        )
    }

    @Test
    @Timeout(30)
    fun `an unusable parent path is refused`() {
        val parentFile = Files.createFile(temp.resolve("parent-is-a-file"))
        val underFile = DraftAdmission(parentFile.resolve(lockFileName)).tryAcquire()
        assertEquals(DraftAdmission.Acquisition.Unavailable, underFile, "a regular file where the container should be fails closed (AC5)")
        assertNoPathLeakage(underFile)

        assertEquals(
            DraftAdmission.Acquisition.Unavailable,
            DraftAdmission(Paths.get(lockFileName)).tryAcquire(),
            "a parentless lock path has no managed container and fails closed",
        )
    }

    // ── acceptance: the production factory (AC5, AC6 support) ───────────────

    @Test
    @Timeout(30)
    fun `the production factory defers filesystem access and creates a private empty lock file`() {
        val previousHome = System.getProperty("user.home")
        System.setProperty("user.home", temp.toString())
        try {
            val admission = DraftAdmission.forCurrentUser()
            val managed = temp.resolve(".phrasematch-draft")
            assertFalse(Files.exists(managed), "constructing the factory admission must not touch the filesystem")

            val acquired = admission.tryAcquire()
            assertTrue(acquired is DraftAdmission.Acquisition.Acquired, "the factory path must serve a real lease on first use")
            val lockFile = managed.resolve(lockFileName)
            assertEquals("rwx------", permissions(managed), "the managed directory is created 0700")
            assertEquals("rw-------", permissions(lockFile), "the lock file is created 0600")
            assertEquals(0L, Files.size(lockFile), "the lock file is created and kept empty")
            assertTrue(
                Files.getOwner(managed).name.equals(System.getProperty("user.name"), ignoreCase = true),
                "the managed directory belongs to the OS account running the process",
            )

            (acquired as DraftAdmission.Acquisition.Acquired).lease.close()
            assertTrue(Files.exists(lockFile), "release keeps the persistent lock file in place")

            val again = DraftAdmission.forCurrentUser().tryAcquire()
            assertTrue(again is DraftAdmission.Acquisition.Acquired, "the persistent path serves the next invocation too")
            (again as DraftAdmission.Acquisition.Acquired).lease.close()
        } finally {
            if (previousHome != null) {
                System.setProperty("user.home", previousHome)
            } else {
                System.clearProperty("user.home")
            }
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /**
     * Launches [DraftAdmissionProcessProbe] in a child JVM from this JVM's own
     * [java.home], on a classpath assembled from the code sources of the probe,
     * the production class, and the Kotlin runtime itself — no assumption about
     * how the test task arranged its own classpath.
     */
    private fun startProbe(lockPath: Path): Process {
        val javaExecutable = Paths.get(System.getProperty("java.home"), "bin", "java")
        val probeClasses = listOf(DraftAdmission::class.java, DraftAdmissionProcessProbe::class.java, Unit::class.java)
        val builder = ProcessBuilder(
            javaExecutable.toString(),
            "-cp",
            probeClasses.joinToString(File.pathSeparator) { codeSourcePath(it) },
            DraftAdmissionProcessProbe::class.java.name,
            lockPath.toAbsolutePath().toString(),
        )
        builder.redirectErrorStream(true) // the probe prints exactly one line, whatever happens; keep diagnostics on the same pipe
        return builder.start()
    }

    private fun codeSourcePath(clazz: Class<*>): String {
        val location = checkNotNull(clazz.protectionDomain?.codeSource?.location) {
            "${clazz.name} was loaded without a code source, so the probe classpath cannot be derived"
        }
        return Paths.get(location.toURI()).toString()
    }

    /** The probe's single outcome line, skipping any JVM chatter that precedes it; null once the pipe is at EOF. */
    private fun signalLine(process: Process): String? {
        val reader = process.inputStream.bufferedReader()
        while (true) {
            val line = reader.readLine() ?: return null
            if (line in setOf("acquired", "busy", "interrupted", "unavailable")) return line
        }
    }

    /** Retries admission until it succeeds or 30 s run out — the OS lock should already be gone once the holder process has exited. */
    private fun pollUntilAcquired(lockFile: Path): DraftAdmission.Acquisition.Acquired? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            val result = DraftAdmission(lockFile).tryAcquire()
            if (result is DraftAdmission.Acquisition.Acquired) return result
            Thread.sleep(50)
        }
        return null
    }

    private fun endProcess(process: Process) {
        process.destroyForcibly()
        process.inputStream.close()
        process.errorStream.close()
        process.outputStream.close()
    }

    private fun privateDirectory(name: String): Path {
        val dir = Files.createDirectory(
            temp.resolve(name),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
        )
        setPermissions(dir, "rwx------") // createDirectory is umask-filtered; pin the mode outright
        return dir
    }

    private fun permissions(path: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    private fun setPermissions(path: Path, mode: String) {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode))
    }

    /** Outcomes are fixed values: a string form carrying a path segment would already be a leak (AC5). */
    private fun assertNoPathLeakage(outcome: DraftAdmission.Acquisition) {
        val text = outcome.toString()
        assertFalse(text.contains(temp.fileName.toString()), "the outcome must carry no path detail, got '$text'")
        assertFalse(text.contains(temp.toString()), "the outcome must carry no path detail, got '$text'")
    }
}
