package app.phrasematch.provider

import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.TargetLanguage
import org.springframework.stereotype.Component

/**
 * GH-166's deterministic, network-free knowledge-generation adapter — the
 * fixture that satisfies local and integration acceptance under the owner's
 * Default A ("deterministic fixture generation is enough for local and
 * integration acceptance"), registered by default so the durable pipeline
 * serves misses without a model, key, or network.
 *
 * It knows exactly one phrase: the canonical key of the classpath fixture
 * `contract/fixtures/fake/make-mountain.json`, which it loads once, validates
 * as generated content against that key, and then replays — one preview built
 * from its first German variant, then the fixture card with generated
 * provenance. Every other key is [KnowledgeGenerationFailure.UnsupportedPhrase]
 * with nothing fabricated: the fixture's verdict on unknown input is the same
 * non-retryable "cannot help" the contract defines, never an invented card.
 *
 * The answer is deterministic by construction: no gap, no wait, no clock
 * reading — the same request always gets the same result, which is what makes
 * the pipeline's acceptance decidable. It is the [KnowledgeGenerationProvider]
 * counterpart of [FixtureLookupProvider], the synchronous lookup path's fake.
 */
@Component
class FixtureKnowledgeGenerationProvider : KnowledgeGenerationProvider {

    override fun generate(
        request: KnowledgeGenerationRequest,
        onPreview: (LookupPreview) -> Unit,
    ): KnowledgeGenerationResult {
        val fixture = fixture
        if (request.key != fixture.key) {
            return KnowledgeGenerationResult.Failed(KnowledgeGenerationFailure.UnsupportedPhrase)
        }
        onPreview(fixture.preview)
        return KnowledgeGenerationResult.Generated(fixture.content, PROVENANCE)
    }

    /** One loaded fixture: its canonical key, its validated content, its preview. */
    private class Fixture(val key: LookupKey, val content: CardContent, val preview: LookupPreview)

    companion object {

        /** The only classpath document this adapter reads, the same one the synchronous fake replays. */
        const val FIXTURE_RESOURCE: String = "contract/fixtures/fake/make-mountain.json"

        /**
         * Provenance of every card this adapter generates, matching the
         * synchronous fixture's: provider `fake`, model `fake-deterministic`,
         * prompt version `poc-1`.
         */
        private val PROVENANCE = GeneratedProvenance(
            provider = "fake",
            model = "fake-deterministic",
            promptVersion = "poc-1",
        )

        private val fixture: Fixture by lazy { load() }

        private fun load(): Fixture {
            val text = checkNotNull(FixtureKnowledgeGenerationProvider::class.java.classLoader.getResourceAsStream(FIXTURE_RESOURCE)) {
                "missing classpath resource $FIXTURE_RESOURCE — backend/build.gradle.kts packages contract/ from the repository root"
            }.use { it.readBytes().toString(Charsets.UTF_8) }
            val content = DomainJson.mapper.readValue(text, CardContent::class.java)
            val key = LookupKey.of(content.source.language, content.source.phrase)
            val violations = CardContentValidator.validateGeneratedContent(content, key)
            check(violations.isEmpty()) { "$FIXTURE_RESOURCE is not valid generated content: $violations" }
            val german = content.targets.firstOrNull { it.language == TargetLanguage.DE }
            val variant = checkNotNull(german?.variants?.firstOrNull()) {
                "$FIXTURE_RESOURCE must carry a German target with at least one ranked variant"
            }
            return Fixture(
                key = key,
                content = content,
                preview = LookupPreview(meaning = content.meaning, language = TargetLanguage.DE, variant = variant),
            )
        }
    }
}