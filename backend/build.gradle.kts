plugins {
    kotlin("jvm") version "2.2.21"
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
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    // Pinned Draft 2020-12 validator for the shared contract schema (domain/).
    // 1.5.x is the Jackson-2 line: 2.x/3.x pull Jackson 3, which Spring Boot 3.5
    // does not manage and this project must not dual-wield.
    implementation("com.networknt:json-schema-validator:1.5.9")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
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
}
