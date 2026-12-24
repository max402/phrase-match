package app.phrasematch.storage

import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.server.context.WebServerInitializedEvent
import org.springframework.context.ApplicationListener
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * #304's startup-order claim on a fresh database: when the web server is
 * initialized — the moment `poll_health`'s `GET /health` wait releases against
 * — `card_documents` already holds the two seed fixtures, so the first lookup
 * can never race the seed transaction the way an ApplicationRunner's did.
 *
 * The context under test is the production one on a dedicated Testcontainers
 * PostgreSQL ([POSTGRES_TEST_IMAGE], database/user/password `phrasematch`,
 * exactly [ReadinessIntegrationTest]'s setup): real Flyway migration at
 * startup, real [SeedCards] seeding via its `SmartInitializingSingleton`
 * hook, and the real embedded web server on a random port. Nothing in this
 * test calls [SeedCards.seedAll] or truncates anything — the only observation
 * is [StartupOrderProbe]'s `SELECT COUNT(*) FROM card_documents` taken from
 * inside the [WebServerInitializedEvent] listener, at the instant the server
 * starts.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class SeedCardsStartupOrderIntegrationTest {

    @Autowired private lateinit var startupOrderProbe: StartupOrderProbe

    companion object {
        /** The port the postgres image listens on inside the container. */
        private const val POSTGRES_SERVICE_PORT = 5432

        /** Sentinel: the web-server event never fired during context startup. */
        private const val NO_EVENT = -1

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

    @Test
    fun seedCardsAreStoredWhenTheWebServerStarts() {
        // The sentinel reads as a failure too: no event means the web server
        // never came up under this context at all.
        assertEquals(
            2,
            startupOrderProbe.cardCountAtWebServerStartup,
            "the web server must start only after startup stored both seed fixtures",
        )
    }

    /**
     * The observation: an [ApplicationListener] for
     * [WebServerInitializedEvent] that counts `card_documents` when the
     * embedded server is initialized. The count is stored when the event
     * fires; the test reads it afterwards. A context that never fires the
     * event leaves the [NO_EVENT] sentinel, which the assertion fails on.
     */
    class StartupOrderProbe(dataSource: DataSource) : ApplicationListener<WebServerInitializedEvent> {

        private val jdbc = JdbcTemplate(dataSource)

        private val countAtStartup = AtomicInteger(NO_EVENT)

        val cardCountAtWebServerStartup: Int
            get() = countAtStartup.get()

        override fun onApplicationEvent(event: WebServerInitializedEvent) {
            countAtStartup.set(
                checkNotNull(jdbc.queryForObject("SELECT COUNT(*) FROM card_documents", Int::class.java)),
            )
        }
    }

    /**
     * A static nested `@TestConfiguration`, which Spring Boot picks up
     * automatically for `@SpringBootTest`: it registers the probe — and with
     * it the event listener — in the production context, where the context's
     * own startup sequence delivers the event to it.
     */
    @TestConfiguration
    class StartupOrderConfiguration {

        @Bean
        fun startupOrderProbe(dataSource: DataSource): StartupOrderProbe = StartupOrderProbe(dataSource)
    }
}
