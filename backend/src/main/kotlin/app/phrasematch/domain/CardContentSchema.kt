package app.phrasematch.domain

import com.fasterxml.jackson.databind.JsonNode
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import java.util.Locale

/**
 * Structural validation of `CardContent` against the shared contract schema
 * [contract/card-content.schema.json], pinned as Draft 2020-12 through
 * `com.networknt:json-schema-validator`.
 *
 * The schema document is the packaged classpath copy under `contract/` (see
 * `backend/build.gradle.kts`), so the JVM and the Node contract tests read
 * one document. Remote schema resolution is prevented by construction: the
 * factory's schema loader answers known document IRIs from the in-memory copy
 * and nothing else, so a reference that is not an internal pointer or the
 * known document fails instead of reaching the network — and
 * `CardValidationTest` asserts every `$ref` the validator compiles is an
 * internal pointer, so nothing in the document can ask for one. The
 * draft-2020-12 dialect and its meta-schema vocabulary ship inside the
 * library jar and are pre-registered by [JsonSchemaFactory.getInstance], so
 * no meta-schema load touches the network either.
 *
 * Length keywords here count Unicode code points, matching §4's
 * "above 160 Unicode characters" (pinned in `CardValidationTest`); code-point
 * semantics are the contract's, not an accident of this library.
 */
object CardContentSchema {
    /** The `$id` of the content schema document. */
    const val CONTENT_IRI: String = "https://schema.phrasematch.local/contract/card-content.schema.json"

    /** Classpath location of the packaged document. */
    const val CONTENT_CLASSPATH: String = "contract/card-content.schema.json"

    private fun contractText(resource: String): String {
        val stream = CardContentSchema::class.java.getClassLoader().getResourceAsStream(resource)
            ?: throw IllegalStateException(
                "missing classpath resource $resource — backend/build.gradle.kts packages contract/ from the repository root",
            )
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private val contentSchema: JsonSchema by lazy { compileContentSchema() }

    private fun compileContentSchema(): JsonSchema {
        val document = contractText(CONTENT_CLASSPATH)
        val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012) { builder ->
            builder.schemaLoaders { loaders ->
                // Only the document's own $id resolves, and only to this copy.
                // Anything else yields null, and a null from every loader is a
                // load failure, not a fetch.
                loaders.schemas { iri -> if (iri == CONTENT_IRI) document else null }
            }
        }
        val config = SchemaValidatorsConfig.builder()
            .locale(Locale.ENGLISH) // stable English violation text on any host locale
            .build()
        val node = DomainJson.mapper.readTree(document)
        return factory.getSchema(node, config)
    }

    /**
     * Runs the Draft 2020-12 structural check over [content] and returns one
     * `"location: message"` string per violation (location is a JSON pointer;
     * the empty pointer is the document root), sorted so a caller can diff
     * results across runs and hosts.
     *
     * The library's message text already carries its own location prefix on
     * every keyword this schema uses; the prefix is stripped before it is
     * re-attached, so each violation reads exactly once as `pointer: reason`
     * and nothing is duplicated for a caller comparing runs.
     */
    fun validateContent(content: JsonNode): List<String> =
        contentSchema.validate(content)
            .map { message ->
                val location = message.instanceLocation.toString()
                "$location: ${message.message.removePrefix("$location: ")}"
            }
            .sorted()
}
