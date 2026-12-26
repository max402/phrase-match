package app.phrasematch.storage

import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.lookup.GenerationQuota
import app.phrasematch.lookup.QuotaDecision
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * GH-154's storage suite on real PostgreSQL: the V9 `generation_quota_policies`
 * and `generation_quota_reservations` tables driven through
 * [JooqGenerationQuota], every decision taken at a fixed clock so the window
 * boundary is the boundary the ticket names.
 *
 * The suite runs against the production Spring context on the pinned
 * Testcontainers image of #146 ([POSTGRES_TEST_IMAGE]), the same shape as
 * [LookupJobStoreIntegrationTest]. The competing-jobs race builds its two
 * stores on their own `DriverManagerDataSource`s, so the two reservations
 * really are two PostgreSQL connections in flight at once, and no thread may
 * start its statement before every thread has arrived at the latch.
 *
 * Every case runs under the ticket's test policy: the seeded development
 * policy row is set to limits of one reservation per UTC day (Default A's
 * window, with both development limits set to one for speed), the window the
 * fixed clocks below sit inside or across.
 *
 * What it proves:
 *
 * - AC1 — two different jobs of one owner reserving simultaneously on two
 *   connections record exactly one reservation: one [QuotaDecision.Reserved]
 *   and one [QuotaDecision.Exhausted], one row, and the refusal names the
 *   policy's limit and its window's bounds; the same two jobs in sequence
 *   leave the same one reservation and one refusal;
 * - AC2 — a same-job retry returns the original reservation: the second call
 *   answers the first call's [QuotaDecision.Reserved] with the original
 *   charged instant, on the same connection and on another one, and the ledger
 *   holds one row; and GH-348's boundary race — one job's two attempts on two
 *   connections at the last microsecond of a UTC day and at the next midnight
 *   both answer equal [QuotaDecision.Reserved] values and store one row,
 *   because the advisory lock is keyed by owner and policy, not by the window;
 * - AC3 — the fixed-clock boundary test returns the approved next-window
 *   outcome under Default A's UTC day: at the last microsecond of a full UTC
 *   day the refusal still stands with that day's bounds, at the next UTC
 *   midnight a new job reserves in the fresh day, and a job that already
 *   reserved still returns its original reservation instead of charging a
 *   second time;
 * - AC4 — the timeout test asserts the approved charge behavior: a job whose
 *   provider call timed out keeps its reservation charged — the next job in the
 *   window is refused, the timed-out job's own retry still answers the original
 *   reservation, and nothing was released — while the refusal itself wrote no
 *   row, so a rejected call consumed no allowance;
 * - Default A's two development limits are distinct: an anonymous owner is
 *   held to the anonymous limit while a principal `google_accounts` carries
 *   still reserves under the signed-in limit;
 * - the allowance is scoped to one owner: an owner whose window is full does
 *   not spend another owner's, and each owner's reservation is its own row;
 * - the schema itself refuses a second reservation for one
 *   (owner, policy, job) key even across windows, a policy with a zero
 *   anonymous or signed-in limit, and a reservation under a policy that was
 *   never seeded.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class GenerationQuotaIntegrationTest {

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var jdbc: JdbcTemplate

    companion object {
        /** The port the postgres image listens on inside the container. */
        private const val POSTGRES_SERVICE_PORT = 5432

        /** A fixed instant inside the UTC day that started at [WINDOW_START]. */
        private val BASE: Instant = Instant.parse("2026-12-25T10:30:00Z")

        /** The start of the UTC day [BASE] falls in: 1440 minutes is midnight-anchored. */
        private val WINDOW_START: Instant = Instant.parse("2026-12-25T00:00:00Z")

        /** The first instant of the next UTC day: [BASE]'s day's exclusive end. */
        private val WINDOW_END: Instant = Instant.parse("2026-12-26T00:00:00Z")

        /** The last microsecond before [WINDOW_END], still inside [BASE]'s UTC day. */
        private val LAST_MICROSECOND: Instant = Instant.parse("2026-12-25T23:59:59.999999Z")

        @JvmField
        @Container
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)
            .withDatabaseName("phrasematch")
            .withUsername("phrasematch")
            .withPassword("phrasematch")

        @JvmStatic
        @DynamicPropertySource
        fun datasourceProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") {
                "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(POSTGRES_SERVICE_PORT)}/${postgres.databaseName}"
            }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }
        }
    }

    /**
     * The ticket's test policy: the seeded development policy carries limits of
     * one reservation per UTC day — Default A's window with both development
     * limits set to one for speed — for every case, and the ledger starts empty
     * so no case depends on another's reservations.
     */
    @BeforeEach
    fun setTestPolicyAndClearLedger() {
        jdbc.execute("TRUNCATE TABLE generation_quota_reservations")
        jdbc.update(
            "UPDATE generation_quota_policies SET anonymous_limit = 1, signed_in_limit = 1, window_minutes = 1440 WHERE id = ?",
            GenerationQuota.POLICY_ID,
        )
    }

    // ------------------------------------------------------------------ AC1

    /**
     * AC1: two different jobs of one owner, reserving at the same instant on
     * two real connections, record exactly one reservation. The advisory lock
     * on the owner's window serializes the two decisions, so the loser reads
     * the winner's row and is refused with the policy's own numbers — the race
     * leaves one row to charge, not two.
     */
    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    fun simultaneousDistinctJobsForOneOwnerRecordExactlyOneReservation() {
        val owner = newOwner()
        val left = quotaOnOwnConnection()
        val right = quotaOnOwnConnection()

        val decisions = racing(
            listOf(
                { left.reserve(owner, newJobId()) },
                { right.reserve(owner, newJobId()) },
            ),
        )

        val reserved = decisions.filterIsInstance<QuotaDecision.Reserved>()
        val exhausted = decisions.filterIsInstance<QuotaDecision.Exhausted>()
        assertEquals(1, reserved.size) { "AC1: one of the two competing jobs reserves, got $decisions" }
        assertEquals(1, exhausted.size) { "AC1: the other is refused, got $decisions" }
        assertEquals(BASE, reserved.single().reservedAt) { "the winning reservation is charged at the clock's instant" }
        assertEquals(1, exhausted.single().limit) { "AC1: the refusal names the test policy's limit of one" }
        assertEquals(WINDOW_START, exhausted.single().windowStartedAt)
        assertEquals(WINDOW_END, exhausted.single().windowEndsAt)
        assertEquals(1, countReservations()) { "AC1: the competing-jobs test records exactly one reservation" }
    }

    /**
     * The ticket's example in sequence: limit one, the same owner and two
     * distinct jobs in one window leave one reservation and one [Exhausted] —
     * the refusal writes nothing, so the ledger still holds one row.
     */
    @Test
    fun twoDistinctJobsForOneOwnerInOneWindowLeaveOneReservationAndOneExhausted() {
        val owner = newOwner()
        val quota = quotaAt(BASE)

        val first = quota.reserve(owner, newJobId())
        val second = quota.reserve(owner, newJobId())

        assertEquals(QuotaDecision.Reserved(BASE), first)
        assertEquals(QuotaDecision.Exhausted(1, WINDOW_START, WINDOW_END), second)
        assertEquals(1, countReservations()) { "the refusal wrote no row, so the window holds one reservation" }
    }

    // ------------------------------------------------------------------ AC2

    /**
     * AC2: a same-job retry returns the original reservation. The job's second
     * reservation attempt — after a reconnect, on another connection — answers
     * the first call's verdict with the first call's charged instant, and the
     * ledger never grows a second row for the job.
     */
    @Test
    fun sameJobRetryReturnsTheOriginalReservation() {
        val owner = newOwner()
        val jobId = newJobId()
        val first = quotaAt(BASE).reserve(owner, jobId)

        val retry = quotaAt(BASE).reserve(owner, jobId)
        val retryOnAnotherConnection = quotaOnOwnConnection().reserve(owner, jobId)

        assertEquals(QuotaDecision.Reserved(BASE), first)
        assertEquals(first, retry) { "AC2: the same-job retry returns the original reservation, got $retry" }
        assertEquals(first, retryOnAnotherConnection) { "AC2: the retry answers the same way on another connection, got $retryOnAnotherConnection" }
        assertEquals(1, countReservations()) { "the retry bought no second reservation" }
    }

    /**
     * GH-348's AC2 and example: one job's two attempts straddling the window
     * boundary — one at the last microsecond of the UTC day, one at the next
     * midnight, on two real connections in flight at once. The advisory lock
     * is keyed by owner and policy, not by the window (GH-348), so both
     * attempts serialize on the same lock: the loser reads the winner's row
     * and both answer equal [QuotaDecision.Reserved] values with the same
     * charged instant, and the ledger holds one reservation — the second
     * insert can never reach the primary key as a duplicate.
     */
    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    fun sameJobRacingAcrossTheWindowBoundaryReservesOnce() {
        val owner = newOwner()
        val jobId = newJobId()
        val beforeMidnight = quotaOnOwnConnection(LAST_MICROSECOND)
        val afterMidnight = quotaOnOwnConnection(WINDOW_END)

        val decisions = racing(
            listOf(
                { beforeMidnight.reserve(owner, jobId) },
                { afterMidnight.reserve(owner, jobId) },
            ),
        )

        val reserved = decisions.filterIsInstance<QuotaDecision.Reserved>()
        assertEquals(2, reserved.size) { "GH-348: both attempts of one job answer Reserved, got $decisions" }
        assertEquals(reserved[0], reserved[1]) { "GH-348: both answer the same original reservation, got $decisions" }
        assertEquals(1, countReservationsWhere("job_id = ?", jobId)) {
            "GH-348: one job reserves once, even across the window boundary"
        }
        assertEquals(1, countReservations()) { "and nothing else was charged" }
    }

    // ------------------------------------------------------------------ AC3

    /**
     * AC3: the fixed-clock boundary test returns the approved next-window
     * outcome under Default A's UTC day. The day is full and still full at its
     * last microsecond — the refusal there names that day's bounds — and at the
     * next UTC midnight the next day's allowance is fresh, so a new job
     * reserves there. The job that reserved inside the first day does not
     * reserve a second time: one job reserves once, even across midnight.
     */
    @Test
    fun fixedClockAtTheWindowBoundaryTakesTheApprovedNextWindowOutcome() {
        val owner = newOwner()
        val job = newJobId()

        val insideDay = quotaAt(BASE).reserve(owner, job)
        assertEquals(QuotaDecision.Reserved(BASE), insideDay)

        val atTheLastMicrosecond = quotaAt(LAST_MICROSECOND).reserve(owner, newJobId())
        assertEquals(
            QuotaDecision.Exhausted(1, WINDOW_START, WINDOW_END),
            atTheLastMicrosecond,
            "AC3: the last microsecond of a full UTC day is still that day",
        )

        val atTheNextDay = quotaAt(WINDOW_END).reserve(owner, newJobId())
        assertEquals(
            QuotaDecision.Reserved(WINDOW_END),
            atTheNextDay,
            "AC3: the approved next-window outcome is a fresh reservation in the next UTC day",
        )

        val retryOfTheFirstJob = quotaAt(WINDOW_END).reserve(owner, job)
        assertEquals(
            QuotaDecision.Reserved(BASE),
            retryOfTheFirstJob,
            "AC3: one job reserves once, even across the window boundary",
        )
        assertEquals(1, countReservationsWhere("job_id = ?", job)) { "the retry bought no second reservation for the first job" }
        assertEquals(2, countReservations()) { "one reservation per day, and nothing else" }
    }

    // ------------------------------------------------------------------ AC4

    /**
     * AC4: the approved settlement rule for a provider timeout is a charge.
     * The reservation is made at admission, before the provider call, and this
     * ticket releases nothing: after the timed-out job's call fails, the next
     * job in the window is still refused, the timed-out job's own retry still
     * answers the original reservation, and the ledger holds exactly the one
     * charged row. The refusal on the way there wrote nothing, which is the
     * other half of the rule: a rejected call consumes no allowance.
     */
    @Test
    fun aTimedOutCallKeepsItsReservationCharged() {
        val owner = newOwner()
        val timedOutJob = newJobId()
        val charged = quotaAt(BASE).reserve(owner, timedOutJob)
        assertEquals(QuotaDecision.Reserved(BASE), charged)

        // The provider call times out. There is no release path to call — the
        // approved rule is that the charge stands — so the assertions are on
        // what the ledger owes afterwards.
        val nextJob = quotaAt(BASE.plusSeconds(1)).reserve(owner, newJobId())
        assertEquals(
            QuotaDecision.Exhausted(1, WINDOW_START, WINDOW_END),
            nextJob,
            "AC4: the timed-out call consumed the allowance, so the next job is refused",
        )

        val retry = quotaAt(BASE.plusSeconds(1)).reserve(owner, timedOutJob)
        assertEquals(
            QuotaDecision.Reserved(BASE),
            retry,
            "AC4: the timed-out job's retry still answers the original reservation",
        )
        assertEquals(1, countReservations()) { "AC4: the timeout released nothing and the refusal wrote nothing" }
        assertEquals(
            1,
            countReservationsWhere("job_id = ?", timedOutJob),
            "AC4: the charge sits on the timed-out job's own row",
        )
    }

    // ------------------------------------------------------------- dimensions

    /**
     * Default A's two development limits are distinct: an anonymous owner is
     * held to the anonymous limit, while a principal `google_accounts` carries
     * — a signed-in development user — still reserves under the signed-in
     * limit. The limits here are 1 and 2 for speed; the store picks between
     * them from the policy row, exactly as it does with the seeded 20 and 100.
     */
    @Test
    fun theAnonymousAndSignedInDevelopmentLimitsAreDistinct() {
        jdbc.update(
            "UPDATE generation_quota_policies SET anonymous_limit = 1, signed_in_limit = 2 WHERE id = ?",
            GenerationQuota.POLICY_ID,
        )
        val anonymous = newOwner()
        val signedIn = newOwner()
        insertAccount(signedIn)

        assertEquals(QuotaDecision.Reserved(BASE), quotaAt(BASE).reserve(anonymous, newJobId()))
        assertEquals(
            QuotaDecision.Exhausted(1, WINDOW_START, WINDOW_END),
            quotaAt(BASE).reserve(anonymous, newJobId()),
            "the anonymous owner is held to the anonymous limit of one",
        )

        assertEquals(QuotaDecision.Reserved(BASE), quotaAt(BASE).reserve(signedIn, newJobId()))
        assertEquals(
            QuotaDecision.Reserved(BASE),
            quotaAt(BASE).reserve(signedIn, newJobId()),
            "the signed-in owner is not held to the anonymous limit; the signed-in limit is two",
        )
        assertEquals(
            QuotaDecision.Exhausted(2, WINDOW_START, WINDOW_END),
            quotaAt(BASE).reserve(signedIn, newJobId()),
            "the signed-in owner is held to the signed-in limit once it is spent",
        )
        assertEquals(3, countReservations()) { "one reservation per admitted job, and nothing else" }
    }

    /**
     * The owner is a quota dimension: an owner whose window is full does not
     * spend another owner's allowance, and each owner's reservation is its own
     * row under its own owner id.
     */
    @Test
    fun theAllowanceIsScopedToOneOwner() {
        val ownerA = newOwner()
        val ownerB = newOwner()

        assertEquals(QuotaDecision.Reserved(BASE), quotaAt(BASE).reserve(ownerA, newJobId()))
        assertEquals(
            QuotaDecision.Exhausted(1, WINDOW_START, WINDOW_END),
            quotaAt(BASE).reserve(ownerA, newJobId()),
        )
        assertEquals(
            QuotaDecision.Reserved(BASE),
            quotaAt(BASE).reserve(ownerB, newJobId()),
            "the other owner's window is untouched by this owner's full one",
        )
        assertEquals(2, countReservations())
    }

    // ---------------------------------------------------------------- schema

    /**
     * The schema refuses what the store would otherwise have to defend against:
     * a second reservation for one (owner, policy, job) key — even in another
     * window, because one job reserves once under Default A — a policy whose
     * anonymous or signed-in limit is not at least one, and a reservation under
     * a policy that was never seeded.
     */
    @Test
    fun theSchemaRefusesADuplicateReservationAnEmptyLimitAndAnUnknownPolicy() {
        val owner = newOwner()
        val jobId = newJobId()
        insertReservation(owner, jobId, WINDOW_START)
        assertThrows<DataIntegrityViolationException>({ "the primary key holds one reservation per (owner, policy, job), across windows" }) {
            insertReservation(owner, jobId, WINDOW_END)
        }
        assertThrows<DataIntegrityViolationException>({ "a zero anonymous limit is not a policy" }) {
            jdbc.update(
                "INSERT INTO generation_quota_policies (id, anonymous_limit, signed_in_limit, window_minutes) VALUES ('gh154-zero-anonymous', 0, 100, 1440)",
            )
        }
        assertThrows<DataIntegrityViolationException>({ "a zero signed-in limit is not a policy" }) {
            jdbc.update(
                "INSERT INTO generation_quota_policies (id, anonymous_limit, signed_in_limit, window_minutes) VALUES ('gh154-zero-signed-in', 20, 0, 1440)",
            )
        }
        assertThrows<DataIntegrityViolationException>({ "a reservation cannot be charged to a policy that was never seeded" }) {
            insertReservation(owner, newJobId(), WINDOW_START, policyId = "gh154-never-seeded")
        }
    }

    // --------------------------------------------------------------- helpers

    private fun newOwner() = LookupOwnerId(UUID.randomUUID())

    private fun newJobId() = UUID.randomUUID()

    /** A quota store whose every decision happens at [instant]. */
    private fun quotaAt(instant: Instant): JooqGenerationQuota =
        JooqGenerationQuota(dataSource, Clock.fixed(instant, ZoneOffset.UTC))

    /**
     * A quota store on its own JDBC connection source at [instant] (by default
     * [BASE]'s): every statement it runs opens its own connection, which is
     * what makes two of these stores two PostgreSQL connections in the races
     * above.
     */
    private fun quotaOnOwnConnection(instant: Instant = BASE): JooqGenerationQuota {
        val url = "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(POSTGRES_SERVICE_PORT)}/${postgres.databaseName}"
        return JooqGenerationQuota(DriverManagerDataSource(url, postgres.username, postgres.password), Clock.fixed(instant, ZoneOffset.UTC))
    }

    /**
     * Runs [operations] on one thread each, every thread waiting on one latch
     * until all of them have arrived, so no statement of either operation can
     * run before both operations are under way. Results come back in the order
     * the operations were given, and a failure in any thread is rethrown here
     * instead of dying on the thread that hit it.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <T> racing(operations: List<() -> T>): List<T> {
        val arrived = CountDownLatch(operations.size)
        val release = CountDownLatch(1)
        val results = MutableList<Any?>(operations.size) { null }
        val failure = AtomicReference<Throwable?>(null)

        val threads = operations.mapIndexed { index, operation ->
            Thread {
                arrived.countDown()
                check(release.await(30, TimeUnit.SECONDS)) { "the racing latch was never released" }
                try {
                    results[index] = operation()
                } catch (thrown: Throwable) {
                    failure.compareAndSet(null, thrown)
                }
            }.apply {
                isDaemon = true
                name = "gh154-race-$index"
                start()
            }
        }

        check(arrived.await(30, TimeUnit.SECONDS)) { "the racing threads never arrived" }
        release.countDown()
        threads.forEach { thread -> thread.join(30_000) }
        check(threads.all { !it.isAlive }) { "a racing thread did not finish within 30s" }
        failure.get()?.let { throw it }
        return results.map { it as T }
    }

    private fun countReservations(): Int =
        jdbc.queryForObject("SELECT count(*) FROM generation_quota_reservations", Int::class.java)!!

    private fun countReservationsWhere(predicate: String, vararg args: Any?): Int =
        jdbc.queryForObject("SELECT count(*) FROM generation_quota_reservations WHERE $predicate", Int::class.java, *args)!!

    /** Marks [owner] a signed-in development user with one `google_accounts` row. */
    private fun insertAccount(owner: LookupOwnerId): Int =
        jdbc.update(
            "INSERT INTO google_accounts (principal_id, provider_subject, email, created_at) VALUES (?, ?, ?, ?)",
            owner.value,
            "gh154-${UUID.randomUUID()}",
            "gh154@example.com",
            BASE.atOffset(ZoneOffset.UTC),
        )

    /** Writes one reservation row directly, for the schema-level refusals. */
    private fun insertReservation(owner: LookupOwnerId, jobId: UUID, windowStartedAt: Instant, policyId: String = GenerationQuota.POLICY_ID): Int =
        jdbc.update(
            "INSERT INTO generation_quota_reservations (owner_id, policy_id, window_started_at, job_id, reserved_at) " +
                "VALUES (?, ?, ?, ?, ?)",
            owner.value, policyId, windowStartedAt.atOffset(ZoneOffset.UTC), jobId, windowStartedAt.atOffset(ZoneOffset.UTC),
        )
}
