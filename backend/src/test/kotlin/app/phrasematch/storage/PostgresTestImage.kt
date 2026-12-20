package app.phrasematch.storage

import org.testcontainers.utility.DockerImageName

/**
 * The one pinned PostgreSQL 18 + pgvector image every database-backed test
 * suite runs (#146), so development, test, and CI databases all provide the
 * same vector extension and V2__enable_vector.sql is reproducible. The
 * compose.yaml image tag is kept equal to this value —
 * CardStoreIntegrationTest's parity test compares the exact compose image
 * reference against [POSTGRES_TEST_IMAGE_TAG] — the string
 * [POSTGRES_TEST_IMAGE] is parsed from — rather than trusting the two to be
 * edited in step.
 *
 * The tag is the official pgvector image on PostgreSQL 18, published for both
 * arm64 (the owner's Mac) and amd64 (Linux CI).
 */
internal const val POSTGRES_TEST_IMAGE_TAG = "pgvector/pgvector:1.0.0-pg18"

internal val POSTGRES_TEST_IMAGE: DockerImageName = DockerImageName.parse(POSTGRES_TEST_IMAGE_TAG)