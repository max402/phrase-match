plugins {
    kotlin("jvm") version "2.2.21"
    // Architect note (T-001): Spring proxies configuration classes and other
    // annotated beans, which needs open subclasses — the allopen plugin at the
    // same pinned Kotlin version provides exactly that, nothing else.
    kotlin("plugin.spring") version "2.2.21"
    id("org.springframework.boot") version "3.5.16"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "app.phrasematch"
version = "0.1.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    // Actuator (#145): the health endpoint's named groups and probes give
    // database-aware readiness on the same server as GET /health. Only the
    // health endpoint is exposed over HTTP — application.yml's
    // `management.endpoints.web.exposure.include` decides that, not this
    // dependency.
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // Storage stack (T-005): Spring JDBC for the card store, Flyway for the
    // schema. flyway-database-postgresql is what makes Flyway 11 accept a
    // PostgreSQL server; versions come from the Boot bill of materials.
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    // Pinned Draft 2020-12 validator for the shared contract schema (domain/).
    // 1.5.x is the Jackson-2 line: 2.x/3.x pull Jackson 3, which Spring Boot 3.5
    // does not manage and this project must not dual-wield.
    implementation("com.networknt:json-schema-validator:1.5.9")

    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    // Package-boundary rule for the production packages (#144). Pinned
    // deliberately; upgrades go through their own change.
    testImplementation("com.tngtech.archunit:archunit:1.5.1")
    // Real PostgreSQL for the storage suite (poc-plan §8: "Run migrations,
    // atomic card/history writes ... against PostgreSQL Testcontainers").
    testImplementation("org.testcontainers:testcontainers")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// The shared contract lives at the repository root, one level above this
// Gradle root (backend/). Package the content schema and the fixtures under
// classpath `contract/` so the JVM validates against the same documents the
// Node contract tests use.
val contractDir: File = rootDir.parentFile.resolve("contract")

tasks.processResources {
    from(contractDir.resolve("card-content.schema.json")) {
        into("contract")
    }
    from(contractDir.resolve("fixtures")) {
        into("contract/fixtures")
    }
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
        javaParameters = true
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // Testcontainers keeps its own defaults everywhere except the one setup
    // that needs help: Docker on Maxim's Mac is Rancher Desktop, whose socket
    // is not the default /var/run/docker.sock, and ~/.testcontainers.properties
    // may not be written here. So DOCKER_HOST is pointed at the Rancher socket
    // only when nothing set it externally and that socket is actually present;
    // a default-socket Docker, a CI daemon, or an exported DOCKER_HOST keeps
    // the normal Testcontainers configuration, Ryuk the reaper included. The
    // Ryuk override rides along because it exists for this host: its image set
    // has no pinned ryuk for this Testcontainers version, and Testcontainers'
    // own JVM shutdown hook already stops the containers this suite starts.
    val rancherSocket = File("/Users/max/.rd/docker.sock")
    if (System.getenv("DOCKER_HOST") == null && rancherSocket.exists()) {
        environment("DOCKER_HOST", "unix://${rancherSocket.absolutePath}")
        environment("TESTCONTAINERS_RYUK_DISABLED", "true")
    }
}
