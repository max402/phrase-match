package app.phrasematch

import com.fasterxml.jackson.core.json.PackageVersion as JacksonCorePackageVersion
import com.fasterxml.jackson.databind.cfg.PackageVersion as JacksonDatabindPackageVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.apache.catalina.util.ServerInfo
import org.springframework.web.servlet.DispatcherServlet

/**
 * Pins the dependency floors #247 raised the backend to (part of #3, ahead of #174).
 *
 * The dependency scan of PR #222 reported 7 CRITICAL and 7 HIGH findings in the
 * Boot JAR's `tomcat-embed-core` 10.1.55, `spring-webmvc` 6.2.19, `jackson-core`
 * and `jackson-databind` 2.21.4, and `postgresql` 42.7.11 releases. The
 * `FixedVersion` column of that report is what each floor below records, read
 * from the finding's GitHub security advisory.
 *
 * Each test asks the library itself which release it is — Tomcat's
 * [ServerInfo], the `Implementation-Version` of the package that owns
 * [DispatcherServlet], the two Jackson `PackageVersion.VERSION` constants, and
 * the PostgreSQL driver's `DRIVER_VERSION` field (read by reflection because the
 * driver is `runtimeOnly`: it is on the test runtime classpath but not on the
 * test compile classpath) — and compares that version to the floor segment by
 * segment, numerically. `10.1.100` is newer than `10.1.55`, although
 * lexicographic `String` ordering says the opposite, and [versionComparisonIsNumericNotLexical]
 * keeps that the rule rather than an accident.
 *
 * `jackson-core` and `jackson-databind` here are the Jackson 2 artifacts that
 * `com.networknt:json-schema-validator` 1.5.9 and
 * `com.fasterxml.jackson.module:jackson-module-kotlin` keep on the classpath for
 * the domain JSON code; Spring Boot 4 manages that Jackson 2 bill of materials
 * beside the Jackson 3 one it uses for HTTP message conversion (Jackson 3's own
 * classes live under `tools.jackson`, so nothing here is ambiguous). The two
 * Jackson tests also assert which Jackson 2 line is loaded, because advisories
 * reopen on a new minor line: `2.22.0` through `2.22.2` are vulnerable to the
 * same findings again even though they sort above the `2.21.7` fix.
 */
class DependencyVersionsTest {

    private companion object {
        /** The release the scan reported, which every floor test must also leave behind. */
        private const val SCANNED_TOMCAT = "10.1.55"
        private const val SCANNED_SPRING_WEBMVC = "6.2.19"
        private const val SCANNED_JACKSON = "2.21.4"
        private const val SCANNED_POSTGRESQL = "42.7.11"

        /**
         * The lowest release that fixes every finding the scan reported for the
         * library named in the accompanying test.
         *
         * Tomcat: CVE-2026-53404 and CVE-2026-55276 are fixed in 11.0.23
         * (10.1.56), CVE-2026-65182, CVE-2026-65905 and CVE-2026-68525 in 11.0.25
         * (10.1.58), and CVE-2026-65637 in 11.0.25 (10.1.59), so 11.0.25 is the
         * first 11.0.x release free of all six.
         *
         * Spring MVC: CVE-2026-47884 and CVE-2026-47890 are fixed in 7.0.9.
         * Neither has a 6.2.x fix — 6.2.19 is the advisory's last listed 6.2
         * release and is still vulnerable — which is why the backend moved to the
         * Spring Boot 4 line instead of overriding `spring-framework.version` on
         * 3.5.
         *
         * Jackson 2: CVE-2026-89407 and CVE-2026-89425 (jackson-core) and
         * CVE-2026-91776 and CVE-2026-91777 (jackson-databind) are fixed in
         * 2.21.7; CVE-2026-68497 (jackson-databind) in 2.21.6, which 2.21.7
         * covers. The same findings are fixed on the 2.18 line at 2.18.11 and on
         * the 2.22 line at 2.22.3.
         *
         * PostgreSQL JDBC: CVE-2026-54291 is fixed in 42.7.12.
         */
        private const val FLOOR_TOMCAT = "11.0.25"
        private const val FLOOR_SPRING_WEBMVC = "7.0.9"
        private const val FLOOR_JACKSON = "2.21.7"
        private const val FLOOR_POSTGRESQL = "42.7.12"

        /** The Jackson 2 line whose fixed releases the constants above describe. */
        private const val JACKSON_2_LINE = "2.21"
    }

    /**
     * AC1: `tomcat-embed-core` is past the 10.1.55 release the scan reported and
     * past 11.0.25, the first 11.0.x release that fixes CVE-2026-53404,
     * CVE-2026-55276, CVE-2026-65182, CVE-2026-65637, CVE-2026-65905 and
     * CVE-2026-68525.
     */
    @Test
    fun tomcatHasTheFixedRelease() {
        val loaded = ServerInfo.getServerNumber()
        assertNewerThan("tomcat-embed-core", loaded, SCANNED_TOMCAT)
        assertAtLeast(
            loaded = loaded,
            floor = FLOOR_TOMCAT,
            label = "tomcat-embed-core against 11.0.25, the release that fixes CVE-2026-53404, " +
                "CVE-2026-55276, CVE-2026-65182, CVE-2026-65637, CVE-2026-65905 and CVE-2026-68525",
        )
    }

    /**
     * AC2: `spring-webmvc` is past the 6.2.19 release the scan reported and past
     * 7.0.9, the release that fixes CVE-2026-47884 and CVE-2026-47890. No 6.2.x
     * release fixes them.
     */
    @Test
    fun springWebMvcHasTheFixedRelease() {
        val loaded = implementationVersionOf(DispatcherServlet::class.java)
        assertNewerThan("spring-webmvc", loaded, SCANNED_SPRING_WEBMVC)
        assertAtLeast(
            loaded = loaded,
            floor = FLOOR_SPRING_WEBMVC,
            label = "spring-webmvc against 7.0.9, the release that fixes CVE-2026-47884 and CVE-2026-47890",
        )
    }

    /**
     * AC3: the Jackson 2 `jackson-core` on the test classpath is past the 2.21.4
     * release the scan reported and past 2.21.7, the 2.21-line release that fixes
     * CVE-2026-89407 and CVE-2026-89425.
     */
    @Test
    fun jacksonCoreHasTheFixedRelease() {
        val loaded = JacksonCorePackageVersion.VERSION.toString()
        assertJackson2Line("jackson-core", loaded)
        assertNewerThan("jackson-core", loaded, SCANNED_JACKSON)
        assertAtLeast(
            loaded = loaded,
            floor = FLOOR_JACKSON,
            label = "jackson-core against 2.21.7, the release that fixes CVE-2026-89407 and CVE-2026-89425",
        )
    }

    /**
     * AC4: the Jackson 2 `jackson-databind` on the test classpath is past the
     * 2.21.4 release the scan reported and past 2.21.7, the 2.21-line release
     * that fixes CVE-2026-68497, CVE-2026-91776 and CVE-2026-91777.
     */
    @Test
    fun jacksonDatabindHasTheFixedRelease() {
        val loaded = JacksonDatabindPackageVersion.VERSION.toString()
        assertJackson2Line("jackson-databind", loaded)
        assertNewerThan("jackson-databind", loaded, SCANNED_JACKSON)
        assertAtLeast(
            loaded = loaded,
            floor = FLOOR_JACKSON,
            label = "jackson-databind against 2.21.7, the release that fixes CVE-2026-68497, " +
                "CVE-2026-91776 and CVE-2026-91777",
        )
    }

    /**
     * AC5: the PostgreSQL JDBC driver is past the 42.7.11 release the scan
     * reported and past 42.7.12, the release that fixes CVE-2026-54291.
     */
    @Test
    fun postgresqlDriverHasTheFixedRelease() {
        val loaded = postgresqlDriverVersion()
        assertNewerThan("postgresql", loaded, SCANNED_POSTGRESQL)
        assertAtLeast(
            loaded = loaded,
            floor = FLOOR_POSTGRESQL,
            label = "the PostgreSQL JDBC driver against 42.7.12, the release that fixes CVE-2026-54291",
        )
    }

    /**
     * The comparison itself, which every criterion above depends on: a segment is
     * read as a number, so `10.1.100` is newer than `10.1.55` although
     * `String.compareTo` orders them the other way round.
     */
    @Test
    fun versionComparisonIsNumericNotLexical() {
        assertTrue(compareVersions("10.1.100", "10.1.55") > 0, "10.1.100 must outrank 10.1.55")
        assertTrue("10.1.100".compareTo("10.1.55") < 0, "the lexical order must stay the trap this test avoids")
        assertEquals(0, compareVersions("42.7.12", "42.7.12"), "a floor is met by the fixed release itself")
        assertTrue(compareVersions("11.0.24", "11.0.25") < 0, "11.0.24 is inside Tomcat's vulnerable range")
        assertTrue(compareVersions("7.0.12", "7.0.9") > 0, "7.0.12 is newer than 7.0.9")
        assertTrue(compareVersions("42.7.9", "42.7.11") < 0, "42.7.9 is older than 42.7.11")
        assertTrue(compareVersions("2.21.10", "2.22.0") < 0, "a newer minor line outranks a higher patch")
        assertTrue(compareVersions("11.0.30.0", "11.0.25") > 0, "Tomcat's fourth segment is a zero micro version")
        assertTrue(compareVersions("11.0.0-M20", "11.0.25") < 0, "a prerelease marker ranks below a patch number")
    }

    /** Fails with the offending version when [loaded] is older than [floor]. */
    private fun assertAtLeast(loaded: String, floor: String, label: String) {
        assertTrue(
            compareVersions(loaded, floor) >= 0,
            "$label: the test classpath loads $loaded, which is older.",
        )
    }

    /** Fails when [loaded] has not moved past the release the scan reported. */
    private fun assertNewerThan(library: String, loaded: String, scanned: String) {
        assertTrue(
            compareVersions(loaded, scanned) > 0,
            "$library must be newer than the scanned release $scanned, but loads $loaded.",
        )
    }

    /**
     * Requires the loaded Jackson 2 release to be on the 2.21 line, whose fixed
     * releases the floor constants name. Advisories reopen on a new minor line —
     * 2.22.0 through 2.22.2 are vulnerable to the same findings again — so a
     * Jackson 2 line change means re-reading the advisories before this test is
     * relaxed, not a pass on the strength of a higher number alone.
     */
    private fun assertJackson2Line(library: String, loaded: String) {
        val line = loaded.split('.').take(2).joinToString(".")
        assertEquals(
            JACKSON_2_LINE,
            line,
            "$library moved off the 2.21 line whose fixed releases this test names ($library loads $loaded): " +
                "re-read the advisories for the new line and record its fixed releases here first.",
        )
    }

    /**
     * Compares two versions segment by segment. A segment that is a plain number
     * is compared as a number and outranks a prerelease marker such as `M20`, so
     * `11.0.25` is newer than both `10.1.59` and `11.0.0-M20`; a missing trailing
     * segment counts as `0`, which is how Tomcat's four-segment `11.0.30.0` answers
     * a three-segment floor.
     */
    private fun compareVersions(loaded: String, other: String): Int {
        val left = loaded.trim().split('.')
        val right = other.trim().split('.')
        for (index in 0 until maxOf(left.size, right.size)) {
            val comparison = compareSegment(left.getOrNull(index) ?: "0", right.getOrNull(index) ?: "0")
            if (comparison != 0) {
                return comparison
            }
        }
        return 0
    }

    private fun compareSegment(left: String, right: String): Int {
        val leftNumber = left.toIntOrNull()
        val rightNumber = right.toIntOrNull()
        return when {
            leftNumber != null && rightNumber != null -> leftNumber.compareTo(rightNumber)
            leftNumber != null -> 1
            rightNumber != null -> -1
            else -> left.compareTo(right)
        }
    }

    /** The `Implementation-Version` a Spring artifact's own package reports. */
    private fun implementationVersionOf(type: Class<*>): String =
        type.`package`.implementationVersion
            ?: fail("${type.name} was loaded without an Implementation-Version manifest attribute.")

    /** `DRIVER_VERSION` of `org.postgresql.util.DriverInfo`, read reflectively: the driver is `runtimeOnly`. */
    private fun postgresqlDriverVersion(): String {
        val driverInfo = Class.forName("org.postgresql.util.DriverInfo")
        return driverInfo.getField("DRIVER_VERSION").get(null) as String
    }
}
