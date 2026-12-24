package app.phrasematch.http

import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * #145's database-aware readiness, over a real loopback socket against the
 * production application on a dedicated PostgreSQL 18 + pgvector
 * Testcontainer ([POSTGRES_TEST_IMAGE], the image compose.yaml also runs).
 *
 * The whole production context starts before the test method runs: the real
 * Flyway configuration migrates the container's database at startup, and the
 * real [app.phrasematch.storage.SeedCards] — a SmartInitializingSingleton —
 * seeds it against that migrated schema, before the web server starts. So the
 * first HTTP assertion below
 * arrives at an application that is up, migrated, and seeded, and the
 * readiness endpoint's `UP` is an observation about that running service, not
 * a claim the test setup made.
 *
 * The outage is real, not simulated: the container is stopped under the still-
 * running application, so the database health indicator's pooled connections
 * die and its attempt to open a new one meets a stopped server. The test-only
 * connection timeout keeps that failure fast and the per-request timeout keeps
 * every exchange below bounded — a probe that hangs fails here rather than
 * waiting forever for a verdict.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ReadinessIntegrationTest {

    @LocalServerPort private var port: Int = 0

    private val client: HttpClient by lazy {
        HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build()
    }

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432

        /**
         * The test-only datasource connection timeout: with the database
         * stopped, the readiness probe's connection attempt must fail fast
         * instead of riding Hikari's 30-second default, so the probe answers
         * DOWN while the test's own request budget is still wide open.
         */
        private const val CONNECTION_TIMEOUT_MILLIS = 1_000L

        /** Every HTTP exchange below is bounded, on connect and per request. */
        private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
        private val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(10)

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
            registry.add("spring.datasource.hikari.connection-timeout") { CONNECTION_TIMEOUT_MILLIS }
        }
    }

    @Test
    fun readinessTracksDatabaseAvailability() {
        // The application is fully up here: @SpringBootTest started the real
        // context, its Flyway migration created this container's schema, and
        // the SeedCards SmartInitializingSingleton seeded it — all before this
        // first HTTP request.

        // A running PostgreSQL: readiness is UP, and the body is the status
        // and nothing else — show-details and show-components are never.
        val up = get("/actuator/health/readiness")
        assertEquals(200, up.statusCode(), "readiness over a running database")
        assertEquals("""{"status":"UP"}""", up.body())

        // Health is the only exposed Actuator endpoint: even while everything
        // is healthy, metrics is not served over HTTP.
        val metrics = get("/actuator/metrics")
        assertEquals(404, metrics.statusCode(), "only the health endpoint is exposed over HTTP")

        // The outage: the database stops under the still-running application.
        postgres.stop()

        // Readiness follows the database down: DOWN, with HTTP 503 the health
        // endpoint's status mapping, and again a status-only body.
        val down = get("/actuator/health/readiness")
        assertEquals(503, down.statusCode(), "readiness with the database stopped")
        assertEquals("""{"status":"DOWN"}""", down.body())

        // Liveness is independent of the database: the original /health
        // endpoint still answers 200 with its own body through the outage.
        val liveness = get("/health")
        assertEquals(200, liveness.statusCode(), "liveness is independent of the database")
        assertEquals("""{"status":"ok"}""", liveness.body())
    }

    private fun get(path: String): HttpResponse<String> =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(REQUEST_TIMEOUT).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
}