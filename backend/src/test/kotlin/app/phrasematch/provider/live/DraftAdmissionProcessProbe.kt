package app.phrasematch.provider.live

import java.nio.file.Paths

/**
 * Test-only JVM probe for T-018's separate-process cases.
 *
 * Started by [DraftAdmissionTest] in a second JVM on the same lock path, it
 * prints exactly one outcome line on stdout: `acquired` once it holds the
 * lease — the signal the parent test waits for before probing contention — and
 * `busy` (or `interrupted`/`unavailable`) instead when admission fails. An
 * acquired probe then holds the lease until it sees one stdin line or EOF,
 * closes the lease, and exits; process death alone releases the OS lock.
 *
 * Its single argument is the absolute lock path under test.
 */
internal object DraftAdmissionProcessProbe {

    @JvmStatic
    fun main(args: Array<String>) {
        val lockPath = Paths.get(args.first())
        when (val acquisition = DraftAdmission(lockPath).tryAcquire()) {
            is DraftAdmission.Acquisition.Acquired -> {
                announce("acquired")
                System.`in`.bufferedReader().readLine()
                acquisition.lease.close()
            }
            DraftAdmission.Acquisition.Busy -> {
                announce("busy")
                kotlin.system.exitProcess(1)
            }
            DraftAdmission.Acquisition.Interrupted -> {
                announce("interrupted")
                kotlin.system.exitProcess(1)
            }
            DraftAdmission.Acquisition.Unavailable -> {
                announce("unavailable")
                kotlin.system.exitProcess(1)
            }
        }
    }

    private fun announce(line: String) {
        println(line)
        System.out.flush()
    }
}
