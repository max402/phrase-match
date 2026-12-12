package app.phrasematch.domain

import com.fasterxml.jackson.databind.JsonNode
import com.networknt.schema.JsonNodePath
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.PathType
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import com.networknt.schema.resource.DisallowSchemaLoader
import java.util.Locale

/**
 * Structural validation of `CardContent` against the shared contract schema
 * [contract/card-content.schema.json], pinned as Draft 2020-12 through
 * `com.networknt:json-schema-validator`.
 *
 * The schema document is the packaged classpath copy under `contract/` (see
 * `backend/build.gradle.kts`), so the JVM and the Node contract tests read
 * one document. Remote schema resolution is prevented by construction, in two
 * layers. Every `$ref` the validator compiles is an internal pointer
 * (`CardValidationTest` asserts this of the packaged document), so nothing in
 * it can ask for a remote reference; and the loader chain answers the known
 * document IRI from the in-memory copy and then *denies* every other IRI.
 * Denial must be a loader of its own: in `1.5.9` a `null` from a custom
 * loader falls through to the factory's default URI loader, which opens a
 * connection (verified — an external `$ref` without the denying loader fails
 * with an `UnknownHostException`, not a load refusal). `DisallowSchemaLoader`
 * never answers `null`, so it seals the chain behind the allowlist.
 * The draft-2020-12 dialect and its meta-schema vocabulary ship inside the
 * library jar and are pre-registered by [JsonSchemaFactory.getInstance] —
 * compiling the packaged document with the denying loader proves the
 * meta-schema never consults the loader chain either.
 * `CardValidationTest` compiles an external-`$ref` variant of the document
 * under this exact configuration and pins that it is refused with the denial
 * message while a dead HTTPS proxy is configured.
 *
 * Length keywords here count Unicode code points, matching §4's
 * "above 160 Unicode characters" (pinned in `CardValidationTest`); code-point
 * semantics are the contract's, not an accident of this library.
 *
 * [validatePreviewFields] reaches into this *same* compiled document for the
 * two definitions a preview is made of — `/$defs/note` for the meaning and
 * `/$defs/variant` for the whole variant — so a limit change in the contract
 * moves the preview rule and the card rule together, and a preview can never be
 * accepted by one rule and refused by the other. The subschemas are taken from
 * the compiled root with `getSubSchema`, which keeps the root as their
 * resolution context: `#/$defs/phrase` inside the variant definition still
 * resolves, and nothing here compiles the document twice or resolves anything
 * remotely.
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

    private val contentSchema: JsonSchema by lazy {
        compiledSchema(DomainJson.mapper.readTree(contractText(CONTENT_CLASSPATH)))
    }

    /**
     * Compiles [document] with the production loader configuration: the known
     * document IRI answers from the packaged copy, every other IRI is denied
     * without a connection. Internal `#/` pointers need no loader at all.
     * Internal so `CardValidationTest` can compile an external-`$ref` variant
     * of the packaged document and pin the denial.
     */
    internal fun compiledSchema(document: JsonNode): JsonSchema {
        val documentText = contractText(CONTENT_CLASSPATH)
        val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012) { builder ->
            builder.schemaLoaders { loaders ->
                // Only the document's own $id resolves, and only to this copy.
                loaders.schemas { iri -> if (iri == CONTENT_IRI) documentText else null }
                // A null from that loader is *not* a load failure: in 1.5.9 it
                // falls through to the factory's default URI loader, which
                // fetches. This loader never answers null, so it seals the
                // chain — anything not in the allowlist is refused here.
                loaders.add(DisallowSchemaLoader.getInstance())
            }
        }
        val config = SchemaValidatorsConfig.builder()
            .locale(Locale.ENGLISH) // stable English violation text on any host locale
            .build()
        return factory.getSchema(document, config)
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

    /** The path rooted at the compiled document that names [segments] within it. */
    private fun documentPath(vararg segments: String): JsonNodePath {
        var path = JsonNodePath(PathType.JSON_POINTER)
        for (segment in segments) {
            path = path.append(segment)
        }
        return path
    }

    /**
     * The `/$defs/note` definition — the schema's single note field — taken
     * from the already compiled [contentSchema] rather than compiled again, so
     * a preview's meaning is measured by the same node the card's `meaning`,
     * `usageNotes[]`, and `origin.note` are measured by.
     */
    private val noteSubSchema: JsonSchema by lazy { contentSchema.getSubSchema(documentPath("\$defs", "note")) }

    /** The `/$defs/variant` definition, in the root's resolution context for its own `#/$defs/phrase` reference. */
    private val variantSubSchema: JsonSchema by lazy { contentSchema.getSubSchema(documentPath("\$defs", "variant")) }

    /**
     * The §3 structural rules [preview]'s meaning and variant share with the
     * card they preview, run through the card schema's own `note` and `variant`
     * definitions: one code-point length window per text field, the variant's
     * four required properties, and no extras. Locations are qualified with the
     * field of the preview they describe — `/meaning`, or `/variant` and its
     * children — so they read like [validateContent]'s pointers and say which
     * half of the preview the complaint is about. An empty list means the
     * shared structural rules pass.
     */
    internal fun validatePreviewFields(preview: LookupPreview): List<String> {
        val violations = mutableListOf<String>()
        violations += subschemaViolations("/meaning", noteSubSchema, DomainJson.mapper.valueToTree<JsonNode>(preview.meaning))
        violations += subschemaViolations("/variant", variantSubSchema, DomainJson.mapper.valueToTree<JsonNode>(preview.variant))
        return violations.sorted()
    }

    /** [schema]'s complaints about [instance], each re-pointed at [prefix] plus the library's own location. */
    private fun subschemaViolations(prefix: String, schema: JsonSchema, instance: JsonNode): List<String> =
        schema.validate(instance).map { message ->
            // The instance location is relative to the value handed to the
            // subschema — the note string itself, or the variant object — and
            // the prefix is what puts it back where the preview carries it.
            val location = message.instanceLocation.toString()
            "$prefix$location: ${message.message.removePrefix("$location: ")}"
        }
}
